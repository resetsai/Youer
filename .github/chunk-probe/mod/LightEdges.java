package ci.modprobe;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.patches.starlight.light.BlockStarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.SkyStarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import java.lang.reflect.Method;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.phys.shapes.Shapes;

/** Compares both real engines with a coordinate-based six-face reference on detached sections. */
final class LightEdges {
    private static final Direction[] DIRECTIONS = {
        Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH, Direction.UP, Direction.DOWN
    };
    private static final int X = -33 * 16, Y = -16, Z = -17 * 16;
    private final ServerLevel level;
    private final LevelChunkSection[] blocks = new LevelChunkSection[27];
    private final SWMRNibbleArray[] lights = new SWMRNibbleArray[27];

    private LightEdges(ServerLevel level) {
        this.level = level;
    }

    private static Method method(String name, Class<?>... args) throws ReflectiveOperationException {
        Method method = StarLightEngine.class.getDeclaredMethod(name, args);
        method.setAccessible(true);
        return method;
    }

    private static int section(int x, int y, int z) {
        return 13 + ((x - X) >> 4) + 3 * ((z - Z) >> 4) + 9 * ((y - Y) >> 4);
    }

    private BlockState block(BlockPos pos) {
        return blocks[section(pos.getX(), pos.getY(), pos.getZ())].getBlockState(
            pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    // Mirror Starlight's early-return contract, including the first increase above expect.
    private int reference(boolean sky, BlockPos center, int expect) {
        if (sky && expect == 15) return 15;
        BlockState state = block(center);
        int levelHere = sky ? 0 : PlatformHooks.get().getLightEmission(state, level, center) & 15;
        if (levelHere >= 14 || levelHere > expect) return levelHere;
        int opacity = Math.max(1, state.getLightBlock(level, center));
        if (!sky && opacity >= 15) return levelHere;
        for (Direction direction : DIRECTIONS) {
            BlockPos pos = center.relative(direction);
            int other = lights[section(pos.getX(), pos.getY(), pos.getZ())]
                .getUpdating(pos.getX(), pos.getY(), pos.getZ());
            if (other - 1 <= levelHere) continue;
            BlockState adjacent = block(pos);
            var out = net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(level, center, state, direction);
            var in = net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(level, pos, adjacent, direction.getOpposite());
            if (Shapes.faceShapeOccludes(out, in)) continue;
            levelHere = Math.max(levelHere, other - opacity);
            if (levelHere > expect) return levelHere;
        }
        return levelHere;
    }

    static void verify(ServerLevel level) {
        try {
            new LightEdges(level).run();
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError("Could not check the installed light engines", exception);
        }
    }

    private void run() throws ReflectiveOperationException {
        Method offset = method("setupEncodeOffset", int.class, int.class, int.class);
        Method setBlocks = method("setChunkSectionInCache", int.class, int.class, int.class, LevelChunkSection.class);
        Method setLight = method("setNibbleInCache", int.class, int.class, int.class, SWMRNibbleArray.class);
        Method calculate = method("calculateLightValue", LightChunkGetter.class, int.class, int.class, int.class, int.class);
        var engines = new StarLightEngine[] {new BlockStarLightEngine(level), new SkyStarLightEngine(level)};
        for (var engine : engines) offset.invoke(engine, X + 7, Y + 7, Z + 7);
        var states = new BlockState[] {Blocks.AIR.defaultBlockState(), Blocks.WATER.defaultBlockState(),
            Blocks.ICE.defaultBlockState(), Blocks.OAK_SLAB.defaultBlockState(), Blocks.STONE.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState(), Blocks.SEA_LANTERN.defaultBlockState(), Blocks.MAGMA_BLOCK.defaultBlockState()};
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        Random random = new Random(417109L);
        for (int dy = -1; dy <= 1; ++dy) for (int dz = -1; dz <= 1; ++dz) for (int dx = -1; dx <= 1; ++dx) {
            int x = (X >> 4) + dx, y = (Y >> 4) + dy, z = (Z >> 4) + dz;
            int slot = section(x << 4, y << 4, z << 4);
            var section = blocks[slot] = new LevelChunkSection(biomes);
            var light = lights[slot] = new SWMRNibbleArray();
            for (int j = 0; j < 4096; ++j) {
                section.setBlockState(j & 15, j >> 8, (j >> 4) & 15, states[random.nextInt(states.length)], false);
            }
            for (var engine : engines) {
                setBlocks.invoke(engine, x, y, z, section);
                setLight.invoke(engine, x, y, z, light);
            }
        }
        // A lower slab alone closes its bottom face even when the neighbour is air.
        int cy = Y + 8, cz = Z + 8;
        var slab = new BlockPos(X, cy, cz);
        for (Direction side : DIRECTIONS) {
            var p = slab.relative(side);
            blocks[section(p.getX(), p.getY(), p.getZ())].setBlockState(p.getX() & 15, p.getY() & 15,
                    p.getZ() & 15, Blocks.AIR.defaultBlockState(), false);
        }
        blocks[13].setBlockState(0, 8, 8, Blocks.OAK_SLAB.defaultBlockState(), false);
        lights[13].set((7 << 8) | (8 << 4), 15);
        for (int layer = 0; layer < 2; ++layer) {
            if (reference(layer == 1, slab, 14) != 0
                    || (int)calculate.invoke(engines[layer], level.getChunkSource(), X, cy, cz, 14) != 0) {
                throw new AssertionError("Light passed through the underside of a lower slab");
            }
        }
        lights[13].set((7 << 8) | (8 << 4), 0);
        int checked = 0;
        for (int pattern = 0; pattern < 3; ++pattern) {
            for (var light : lights) for (int i = 0; i < 4096; ++i) {
                if (pattern != 0) light.set(i, pattern == 1 ? random.nextInt(2) : random.nextInt(16));
            }
            for (int face = 0; face < 4; ++face) for (int side = 0; side < 2; ++side) {
                int normal = (face & 1) == 0 ? 15 + side : -side;
                for (int y = Y; y < Y + 16; ++y) for (int t = 0; t < 16; ++t) {
                    int x = X + (face < 2 ? normal : t), z = Z + (face < 2 ? t : normal);
                    BlockPos center = new BlockPos(x, y, z);
                    for (int layer = 0; layer < 2; ++layer) for (int expect = 0; expect < 16; ++expect) {
                        int old = reference(layer == 1, center, expect);
                        int calculated = (int) calculate.invoke(engines[layer], level.getChunkSource(), x, y, z, expect);
                        if (old != calculated) throw new AssertionError("Edge " + center + " layer " + layer
                            + " pattern " + pattern + " expect " + expect + " result " + old + "/" + calculated);
                        ++checked;
                    }
                }
            }
        }
        if (checked != 196608) throw new AssertionError("Incomplete edge checks " + checked);
    }
}
