package ci.modprobe;

import java.util.Arrays;
import java.util.EnumSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;

final class HeightChecks {
    static void verify(ServerLevel level, BlockState modded) {
        var pos = new ChunkPos(-239, 322);
        verify(new LevelChunk(level, pos), modded);
        verify(new ProtoChunk(pos, UpgradeData.EMPTY, level, level.registryAccess().registryOrThrow(Registries.BIOME), null), modded);
    }

    private static void verify(ChunkAccess chunk, BlockState modded) {
        var choices = new BlockState[]{Blocks.AIR.defaultBlockState(), Blocks.WATER.defaultBlockState(),
                Blocks.OAK_LEAVES.defaultBlockState(), Blocks.STONE.defaultBlockState(), modded,
                Blocks.CAVE_AIR.defaultBlockState(), Blocks.TALL_GRASS.defaultBlockState(), Blocks.LAVA.defaultBlockState()};
        int min = chunk.getMinBuildHeight();
        int max = chunk.getMaxBuildHeight();
        var types = Heightmap.Types.values();
        int[][] expected = new int[types.length][256];
        for (int i = 0; i < 256; ++i) {
            int x = i & 15, z = i >>> 4;
            if ((i & 15) > 2) {
                for (int j = 0; j < 5; ++j) {
                    int y = j == 0 ? min : min + Math.floorMod(179 * i + 37 * j, max - min);
                    var state = choices[(i + 3 * j) % choices.length];
                    chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x, y & 15, z, state, false);
                }
            } else if (x != 0) {
                chunk.getSection(0).setBlockState(x, 0, z, choices[x], false);
            }
            // Independent bottom-up scan, with empty and water-only neighbours.
            for (var type : types) expected[type.ordinal()][i] = min;
            var at = new BlockPos.MutableBlockPos();
            for (int y = min; y < max; ++y) {
                BlockState state = chunk.getBlockState(at.set(x, y, z));
                if (!state.is(Blocks.AIR)) {
                    for (var type : types) if (type.isOpaque().test(state)) expected[type.ordinal()][i] = y + 1;
                }
            }
        }
        for (int mask = 0; mask < (1 << types.length); ++mask) {
            var selected = EnumSet.noneOf(Heightmap.Types.class);
            for (var type : types) {
                if ((mask & (1 << type.ordinal())) != 0) selected.add(type);
                Arrays.fill(chunk.getOrCreateHeightmapUnprimed(type).getRawData(), -1L);
            }
            Heightmap.primeHeightmaps(chunk, selected);
            for (var type : types) {
                var map = chunk.getOrCreateHeightmapUnprimed(type);
                if (!selected.contains(type)) {
                    for (long word : map.getRawData()) if (word != -1L) throw new AssertionError("Unexpected prime " + type);
                    continue;
                }
                for (int i = 0; i < 256; ++i) {
                    if (map.getFirstAvailable(i & 15, i >>> 4) != expected[type.ordinal()][i]) {
                        throw new AssertionError("Wrong height for " + type + " at " + i + " mask " + mask);
                    }
                }
            }
        }
    }
}
