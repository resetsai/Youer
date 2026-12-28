package ci.modprobe;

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
}
