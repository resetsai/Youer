package ci.modprobe;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;

final class SkyLightTest {
    static void sources(ServerLevel level, LevelChunk owner) {
        var sample = new LevelChunk(level, new ChunkPos(-930, 200));
        sample.getSection(sample.getSectionIndex(80)).setBlockState(3, 0, 5, Blocks.STONE.defaultBlockState(), false);
        sample.initializeLightSources();
        try {
            var field = ChunkAccess.class.getDeclaredField("skyLightSources");
            field.setAccessible(true);
            if (field.get(sample) != null) throw new AssertionError("Eager vanilla sky sources");
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError("Missing sky light field", ex);
        }
        var view = sample.getSkyLightSources();
        if (view == null || view.getLowestSourceY(3, 5) != 81) throw new AssertionError("Incomplete first sky view");
        sample.getSection(sample.getSectionIndex(80)).setBlockState(3, 0, 5, Blocks.AIR.defaultBlockState(), false);
        sample.initializeLightSources();
        if (view.getLowestSourceY(3, 5) != Integer.MIN_VALUE) throw new AssertionError("Sky view was not refilled");

        var pos = new BlockPos(owner.getPos().getMinBlockX() + 3, 208, owner.getPos().getMinBlockZ() + 5);
        var original = owner.getBlockState(pos);
        var live = owner.getSkyLightSources();
        var proxy = new ImposterProtoChunk(owner, false);
        int before = live.getLowestSourceY(3, 5);
        if (!original.isAir() || before > 208 || proxy.getSkyLightSources() != live) {
            throw new AssertionError("Wrong initial sky column");
        }
        try {
            owner.setBlockState(pos, Blocks.STONE.defaultBlockState(), false);
            if (live.getLowestSourceY(3, 5) != 209) throw new AssertionError("Sky view skipped a new roof");
        } finally {
            owner.setBlockState(pos, original, false);
        }
        if (live.getLowestSourceY(3, 5) != before || live != owner.getSkyLightSources()) {
            throw new AssertionError("Sky view retained a removed roof");
        }
    }

    static void snapshots(ServerLevel level) {
        var sample = new LevelChunk(level, new ChunkPos(-930, 200));
        var wrapper = new org.bukkit.craftbukkit.CraftChunk(sample) {
            @Override
            public ChunkAccess getHandle(net.minecraft.world.level.chunk.status.ChunkStatus status) {
                return sample;
            }
        };
        var engine = ((StarLightLightingProvider)(Object)level.getLightEngine()).starlight$getLightEngine();
        var view = (StarlightChunk)(Object)sample;
        var sky = view.starlight$getSkyNibbles();
        var block = view.starlight$getBlockNibbles();
        var empty = new boolean[sample.getSectionsCount()];
        java.util.Arrays.fill(empty, true);
        empty[empty.length - 2] = false;
        view.starlight$setSkyEmptinessMap(empty);
        sample.setLightCorrect(true);
        var random = new java.util.Random(417109L);
        for (int i = 0; i < sky.length; ++i) {
            if (i % 7 == 0 || i == sky.length - 1) {
                var bytes = new byte[2048];
                random.nextBytes(bytes);
                sky[i] = new SWMRNibbleArray(bytes, (i & 1) == 1 ? 3 : 2);
            } else if (i == 9) {
                sky[i] = new SWMRNibbleArray();
            }
            if (i % 3 == 0) {
                var bytes = new byte[2048];
                random.nextBytes(bytes);
                block[i] = new SWMRNibbleArray(bytes, (i & 1) == 1 ? 3 : 2);
            }
        }
        var snapshot = wrapper.getChunkSnapshot(false, false, false, true);
        var pos = new BlockPos.MutableBlockPos();
        for (int y = sample.getMinBuildHeight(); y < sample.getMaxBuildHeight(); ++y) {
            for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x) {
                pos.set(sample.getPos().getMinBlockX() + x, y, sample.getPos().getMinBlockZ() + z);
                if (snapshot.getBlockSkyLight(x, y, z) != engine.getSkyLightValue(pos, sample)
                        || snapshot.getBlockEmittedLight(x, y, z) != engine.getBlockLightValue(pos, sample)) {
                    throw new AssertionError("Wrong Bukkit snapshot light at " + pos);
                }
            }
        }
        int sourceY = sample.getMinBuildHeight() + 6 * 16;
        int previous = snapshot.getBlockSkyLight(0, sourceY, 0);
        int inherited = snapshot.getBlockSkyLight(0, sourceY - 1, 0);
        sky[7].set(0, (previous + 1) & 15);
        sky[7].updateVisible();
        if (previous != inherited || previous != snapshot.getBlockSkyLight(0, sourceY, 0)
                || inherited != snapshot.getBlockSkyLight(0, sourceY - 1, 0)) {
            throw new AssertionError("Snapshot retained live light data");
        }
        var unlit = wrapper.getChunkSnapshot(false, false, false, false);
        try {
            unlit.getBlockSkyLight(0, 0, 0);
            throw new AssertionError("Light was included despite opt-out");
        } catch (IllegalStateException expected) {}
    }
}
