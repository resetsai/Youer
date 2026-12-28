package ci.benchmark;

import com.mojang.datafixers.util.Pair;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.biome.Climate;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.ToFloatFunction;
import net.minecraft.world.level.block.entity.JigsawBlockEntity.JointType;

/** Separate from the timed benchmark. Never touch a live save or tick the sampled terrain. */
final class TerrainCheck {
    private final boolean withBiomes = Boolean.getBoolean("bench.biomes");
    private final Set<String> biomeNames = new java.util.TreeSet<>();
    private final Set<String> blockNames = new java.util.TreeSet<>();
    private final List<String> lightRows = new ArrayList<>();
    private java.io.DataOutputStream lightBytes;
    private boolean settled;
    private final int[][] CENTERS = {
            {256, 256}, {-256, -256}, {96, -160}, {-32, 192}, {520, -33}, {-97, 4096}
    };
    private final String phase = System.getProperty("bench.phase");
    private final boolean write = "write".equals(phase);
    private final List<String> rows = new ArrayList<>();
    private final Set<Long> newlyGenerated = new HashSet<>();
    private final List<ChunkPos> targets = new ArrayList<>();
    private final List<CompletableFuture<ChunkResult<ChunkAccess>>> pending = new ArrayList<>();
    private final IdentityHashMap<BlockState, byte[]> names = new IdentityHashMap<>();
    private int index;
    private int wait = 20;
    private boolean done;
    private ChunkStatus stage;

    TerrainCheck() {
        if (write && !withBiomes) {
            checkWrap();
            checkNoise();
            checkTraversal();
            checkGaussian();
            checkExternalVisitor();
            checkClimate();
        }
        NeoForge.EVENT_BUS.addListener(this::loaded);
    }

    private static Climate.Parameter axis(java.util.Random random) {
        long min = (random.nextInt(33) - 16) * 625L;
        return new Climate.Parameter(min, min + random.nextInt(8) * 625L);
    }

    // The brute-force minimum may choose a different equal-distance leaf.
    // Compare the entire sequence, including the previous winner, with the original JVM.
    private static void checkGaussian() {
        for (long seed = 0; seed < 32; ++seed) {
            var tested = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(seed);
            var uniform = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(seed);
            var reference = new net.minecraft.world.level.levelgen.MarsagliaPolarGaussian(uniform);
            for (int i = 0; i < 8192; ++i) {
                if (i % 37 == 0) {
                    long next = (seed << 32) ^ (i * -634893097981L);
                    tested.setSeed(next);
                    uniform.setSeed(next);
                    reference.reset();
                }
                if ((i & 3) == 1 && tested.nextLong() != uniform.nextLong()) throw new AssertionError("Uniform draw");
                if (Double.doubleToRawLongBits(tested.nextGaussian()) != Double.doubleToRawLongBits(reference.nextGaussian())) {
                    throw new AssertionError("Gaussian mismatch after reseeding at " + seed + "/" + i);
                }
            }
        }
        System.out.println("TERRAIN GAUSSIAN 262144 exact draws");
    }

    private static void checkExternalVisitor() {
        var input = new DensityFunctions.HolderHolder(new net.minecraft.core.Holder.Direct<>(DensityFunctions.constant(1.0)));
        var observed = new ArrayList<DensityFunction>();
        DensityFunction.Visitor visitor = value -> {
            observed.add(value);
            return value;
        };
        var first = input.mapAll(visitor);
        var second = input.mapAll(visitor);
        if (first == second || observed.size() != 4 || observed.get(0) != observed.get(2)
                || observed.get(1) != first || observed.get(3) != second) {
            throw new AssertionError("External density visitor identity or order changed");
        }
    }

    private void checkShipwreck(ServerLevel level) {
        boolean transformed = Boolean.getBoolean("bench.transform");
        var loot = new java.util.ArrayList<String>();
        for (BlockPos pos : java.util.List.of(new BlockPos(-4091, 52, -4072),
                new BlockPos(-4093, 51, -4056), new BlockPos(-4090, 52, -4061))) {
            if (!(level.getBlockEntity(pos) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity chest)) {
                throw new AssertionError("Missing chest at " + pos);
            }
            if (transformed && (chest.getCustomName() == null
                    || !chest.getCustomName().getString().equals("wreck-" + pos.getX() + "-" + pos.getZ())
                    || !level.getBlockState(pos).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED))) {
                throw new AssertionError("Lost transformed shipwreck chest name or fluid at " + pos);
            }
            var table = chest.getLootTable();
            loot.add((table == null ? "-" : table.location().toString()) + " " + chest.getLootTableSeed());
        }
        try {
            Files.write(Path.of(phase + "-shipwreck.txt"), loot, StandardCharsets.UTF_8);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
        System.out.println("TERRAIN SHIPWRECK " + loot);
    }

    private static void checkClimate() {
        int[] widths = {1, 2, 6, 7, 18, 37, 240, 513};
        int samples = 1 << 17;
        var output = java.nio.ByteBuffer.allocate(Integer.BYTES * widths.length * samples);
        var random = new java.util.Random(417109L);
        var threads = (com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
        long elapsed = 0, bytes = 0;
        for (int width : widths) {
            var entries = new ArrayList<Pair<Climate.ParameterPoint, Integer>>();
            for (int i = 0; i < width; ++i) {
                Climate.ParameterPoint point = i % 11 == 10 ? entries.get(i - 1).getFirst()
                        : new Climate.ParameterPoint(axis(random), axis(random), axis(random), axis(random),
                                axis(random), axis(random), random.nextInt(5) * 625L);
                entries.add(Pair.of(point, i));
            }
            var tree = new Climate.ParameterList<Integer>(entries);
            var queries = new Climate.TargetPoint[8192];
            for (int i = 0; i < queries.length; ++i) {
                if (i % 16 == 1) {
                    queries[i] = queries[i - 1];
                } else if (i % 16 == 2) {
                    var p = entries.get(i % width).getFirst();
                    queries[i] = new Climate.TargetPoint(p.temperature().min(), p.humidity().max(), p.continentalness().min(),
                            p.erosion().max(), p.depth().min(), p.weirdness().max());
                } else {
                    int step = i % 2 == 0 ? 625 : 1;
                    int radius = 15000 / step;
                    queries[i] = new Climate.TargetPoint(random.nextInt(-radius, radius) * step,
                            random.nextInt(-radius, radius) * step, random.nextInt(-radius, radius) * step,
                            random.nextInt(-radius, radius) * step, random.nextInt(-radius, radius) * step,
                            random.nextInt(-radius, radius) * step);
                }
            }
            long before = threads.getCurrentThreadAllocatedBytes();
            var begin = System.nanoTime();
            for (int i = 0; i < samples; i++) output.putInt(tree.findValue(queries[i & (queries.length - 1)]));
            elapsed += System.nanoTime() - begin;
            bytes += threads.getCurrentThreadAllocatedBytes() - before;
        }
        try {
            Files.write(Path.of("climate.bin"), output.array());
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
        System.out.println("TERRAIN CLIMATE ns=" + elapsed + " queries=" + widths.length * samples + " bytes=" + bytes);
    }

    private static void checkTraversal() {
        for (var entry : JointType.values()) {
            if (JointType.byName(entry.getSerializedName()).orElseThrow() != entry) throw new AssertionError(entry);
        }
        if (JointType.byName(null).isPresent() || JointType.byName("ROLLABLE").isPresent()
                || JointType.byName("unknown").isPresent()) throw new AssertionError("Invalid joint fallback");
        var inner = ToFloatFunction.createUnlimited(value -> -value);
        var outer = ToFloatFunction.IDENTITY;
        var shared = CubicSpline.<Float, ToFloatFunction<Float>>builder(inner)
                .addPoint(-1F, 2F).addPoint(1F, -2F).build();
        var root = CubicSpline.<Float, ToFloatFunction<Float>>builder(outer)
                .addPoint(-1F, shared).addPoint(1F, shared).build();
        List<ToFloatFunction<Float>> visits = new ArrayList<>();
        var mapped = root.mapAll(coordinate -> {
            visits.add(coordinate);
            return coordinate;
        });
        if (!visits.equals(List.of(outer, inner, inner)) || mapped.minValue() != root.minValue()
                || mapped.maxValue() != root.maxValue()) throw new AssertionError("Spline traversal order or bounds");
        for (int i = -512; i <= 512; ++i) {
            float x = i / 256F;
            if (Float.floatToRawIntBits(root.apply(x)) != Float.floatToRawIntBits(mapped.apply(x))) {
                throw new AssertionError("Spline changed at " + x);
            }
        }
    }

    // Compare every raw result across JVMs. Include negative sections, 255 -> 0
    // wraparound, vertical quantization and the random stream after construction.
    @SuppressWarnings("deprecation")
    private static void checkNoise() {
        int seeds = 16, points = 65536;
        var output = java.nio.ByteBuffer.allocate(Long.BYTES * seeds * (points + 1));
        var input = new java.util.Random(417109L);
        for (int seed = 0; seed < seeds; ++seed) {
            net.minecraft.util.RandomSource source = (seed & 1) == 0
                    ? new net.minecraft.world.level.levelgen.XoroshiroRandomSource(seed * -3169813L)
                    : net.minecraft.util.RandomSource.create(seed * -3169813L);
            var noise = new net.minecraft.world.level.levelgen.synth.ImprovedNoise(source);
            output.putLong(source.nextLong());
            for (int i = 0; i < points; ++i) {
                double x = input.nextDouble() * 60000000.0 - 30000000.0;
                double y = input.nextDouble() * 4096.0 - 2048.0;
                double z = input.nextDouble() * 60000000.0 - 30000000.0;
                if ((i & 3) == 0) x = 255.0 - noise.xo + (i % 7 - 3) * 256.0 + (i & 255) / 256.0;
                if ((i & 7) == 1) y = -1.0 - noise.yo;
                if ((i & 7) == 2) z = Math.nextDown(256.0 - noise.zo);
                double quantize = (i & 8) == 0 ? 0.0 : (i % 19 + 1) / 19.0;
                double limit = (i & 16) == 0 ? -1.0 : (i % 13) / 13.0;
                output.putLong(Double.doubleToRawLongBits(noise.noise(x, y, z, quantize, limit)));
            }
        }
        try {
            Files.write(Path.of("noise.bin"), output.array());
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private static void verifyWrap(double x) {
        double reference = x - (double)net.minecraft.util.Mth.lfloor(x / 3.3554432E7 + 0.5) * 3.3554432E7;
        double actual = net.minecraft.world.level.levelgen.synth.PerlinNoise.wrap(x);
        if (Double.doubleToLongBits(reference) != Double.doubleToLongBits(actual)) {
            throw new AssertionError("Perlin wrap differs at " + Double.toHexString(x));
        }
    }

    private static void checkWrap() {
        for (double value : new double[] {0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE,
                Double.MAX_VALUE, -Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN}) {
            verifyWrap(value);
        }
        for (int k = -128; k <= 128; ++k) {
            double edge = (k + 0.5) * 3.3554432E7;
            verifyWrap(Math.nextDown(edge));
            verifyWrap(edge);
            verifyWrap(Math.nextUp(edge));
        }
        var random = new java.util.Random(417109L);
        for (int i = 0; i < 100_000; ++i) {
            verifyWrap(Double.longBitsToDouble(random.nextLong()));
            verifyWrap((random.nextDouble() - 0.5) * 60_000_000);
        }
    }

    private static final class Retained implements DensityFunctions.BeardifierOrMarker {
        private final double value;
        private final List<double[]> buffers = new ArrayList<>();
        private Runnable onFill;
        private Retained(double value) { this.value = value; }
        @Override public double compute(FunctionContext ignored) { return value; }
        @Override public double minValue() { return -4; }
        @Override public double maxValue() { return 4; }
        @Override public void fillArray(double[] output, ContextProvider context) {
            Arrays.fill(output, value);
            buffers.add(output);
            Runnable nested = onFill;
            onFill = null;
            if (nested != null) nested.run();
        }
    }

    private static void checkDensity(ServerLevel level, ChunkAccess chunk) {
        var source = level.getChunkSource();
        var settings = ((NoiseBasedChunkGenerator)source.getGenerator()).generatorSettings().value();
        var beard = Beardifier.forStructuresInChunk(level.structureManager(), chunk.getPos());
        var air = new Aquifer.FluidStatus(-64, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        var noise = NoiseChunk.forChunk(chunk, source.randomState(), beard, settings, (x, y, z) -> air, Blender.empty());
        var cell = settings.noiseSettings();
        int n = cell.getCellWidth() * cell.getCellWidth() * cell.getCellHeight();
        var left = new Retained(1.0);
        var right = new Retained(2.0);
        var custom = DensityFunctions.add(left, right);
        var normal = DensityFunctions.add(left, beard);
        double[] expected = new double[n];
        beard.fillArray(expected, noise);
        for (int i = 0; i < n; ++i) expected[i] += 1.0;
        var first = new double[n];
        var nested = new double[n];
        right.onFill = () -> normal.fillArray(nested, noise);
        custom.fillArray(first, noise);
        if (!Arrays.equals(expected, nested)) throw new AssertionError("Nested noise fill changed values");
        right.onFill = () -> { throw new IllegalStateException("fixture"); };
        try {
            custom.fillArray(first, noise);
            throw new AssertionError("Missing filler exception");
        } catch (IllegalStateException failure) {
            if (!"fixture".equals(failure.getMessage())) throw failure;
        }
        custom.fillArray(first, noise);
        normal.fillArray(nested, noise);
        if (!Arrays.equals(expected, nested) || right.buffers.size() != 3 || new HashSet<>(right.buffers).size() != 3) {
            throw new AssertionError("Reused an external density buffer");
        }
        for (int i = 0; i < n; ++i) {
            if (first[i] != 3.0) throw new AssertionError("Wrong density sum");
            for (double[] extra : right.buffers) if (extra[i] != 2.0) throw new AssertionError("Retained array changed");
        }
    }

    private void loaded(ChunkEvent.Load event) {
        if (!write && event.isNewChunk() && event.getLevel() instanceof ServerLevel level
                && level == level.getServer().overworld()) newlyGenerated.add(event.getChunk().getPos().toLong());
    }

    private static int distance(ChunkStatus target) { return 33 - ChunkLevel.byStatus(target); }

    private final boolean ordered = !Boolean.getBoolean("bench.concurrentFeatures");
    private final List<ChunkPos> support = new ArrayList<>();
    private final List<ChunkPos> decorated = new ArrayList<>();
    private final List<ChunkPos> full = new ArrayList<>();
    private int feature;

    private static void tickets(ServerChunkCache source, List<ChunkPos> group, ChunkStatus stage, boolean add) {
        for (ChunkPos pos : group) {
            if (add) source.addRegionTicket(TicketType.FORCED, pos, distance(stage), pos);
            else source.removeRegionTicket(TicketType.FORCED, pos, distance(stage), pos);
        }
    }

    private void selectBiomes(ServerLevel level) {
        for (String id : List.of("terrablender", "glitchcore", "biomesoplenty")) {
            if (!net.neoforged.fml.ModList.get().isLoaded(id)) throw new AssertionError("Missing " + id);
        }
        // Keep two vanilla coordinates. Search the same disjoint region boundaries
        // in all JVMs and require four distinct modded surface biome keys.
        Set<String> found = new HashSet<>();
        for (int i = 0; i < 2048 && found.size() < 4; ++i) {
            int x = (33 + i) * 32;
            int z = -(34 + i % 23) * 32;
            var key = level.getUncachedNoiseBiome(x * 4 + 2, 18, z * 4 + 2).unwrapKey().orElseThrow().location();
            if ("biomesoplenty".equals(key.getNamespace()) && found.add(key.toString())) {
                CENTERS[1 + found.size()] = new int[] {x, z};
                System.out.println("TERRAIN modded center " + x + " " + z + " " + key);
            }
        }
        if (found.size() != 4) throw new AssertionError("Unexpected modded biome sample " + found);
    }

    private void group() {
        int[] center = CENTERS[index];
        feature = 0;
        support.clear();
        decorated.clear();
        full.clear();
        for (int z = -5; z <= 5; ++z) {
            for (int x = -5; x <= 5; ++x) {
                ChunkPos pos = new ChunkPos(center[0] + x, center[1] + z);
                int radius = Math.max(Math.abs(x), Math.abs(z));
                support.add(pos);
                if (radius <= 4) decorated.add(pos);
                if (radius <= 3) full.add(pos);
            }
        }
        if (Boolean.getBoolean("bench.reverseFeatures")) java.util.Collections.reverse(decorated);
    }

    @SuppressWarnings("unchecked")
    private void start(ServerChunkCache source, ChunkStatus next, MethodHandle future, Runnable publish) throws Throwable {
        targets.clear();
        if (next == ChunkStatus.FEATURES) targets.add(decorated.get(feature++));
        else targets.addAll(next == ChunkStatus.FULL ? full : support);
        if (next != ChunkStatus.CARVERS || distance(next) != distance(ChunkStatus.SURFACE)) {
            tickets(source, targets, next, true);
            if (next == ChunkStatus.CARVERS) tickets(source, support, ChunkStatus.SURFACE, false);
        }
        if (write && next == ChunkStatus.FULL) {
            if (ordered) tickets(source, decorated, ChunkStatus.FEATURES, false);
            tickets(source, support, ChunkStatus.CARVERS, false);
        }
        stage = next;
        publish.run();
        pending.clear();
        for (ChunkPos pos : targets) {
            var task = (CompletableFuture<ChunkResult<ChunkAccess>>)future.invokeExact(source, pos.x, pos.z, stage, true);
            pending.add(task);
        }
    }

    private static final TicketType<Integer> ANCHOR = TicketType.create("probe_anchor", Integer::compare);
    private static final TicketType<Integer> TIMED = TicketType.create("probe_timed", Integer::compare, 5);
    private static final TicketType<Integer> SHORT = TicketType.create("probe_short", Integer::compare, 1);
    private static final ChunkPos[] TICKET_POSITIONS = {
        new ChunkPos(1024, -1024), new ChunkPos(1028, -1024), new ChunkPos(1032, -1024), new ChunkPos(1036, -1024)
    };
    private final StringBuilder forcedIndex = new StringBuilder();
    private int age;

    // Run the same mod on stock NeoForge and Youer. A permanent level 33 ticket
    // keeps the holder visible while each level 32 ticket expires independently.
    private boolean checkExpiry(ServerChunkCache source, Runnable publish) throws Exception {
        var manager = source.chunkMap.getDistanceManager();
        var positions = TICKET_POSITIONS;
        if (age == 0) {
            for (int i = 0; i < positions.length; ++i) source.addRegionTicket(ANCHOR, positions[i], 0, i);
            source.addRegionTicket(TIMED, positions[0], 1, 0);
            source.addRegionTicket(TIMED, positions[1], 1, 1, true);
            source.addRegionTicket(TIMED, positions[2], 1, 2);
            manager.addTicket(SHORT, positions[3], 32, 3);
            publish.run();
        } else if (age == 2) {
            source.addRegionTicket(TIMED, positions[2], 1, 2);
        }
        for (int i = 0; i < positions.length; ++i) {
            var holder = source.chunkMap.getVisibleChunkIfPresent(positions[i].toLong());
            int actual = holder == null ? -1 : holder.getTicketLevel();
            int last = i == 3 ? 1 : i == 2 ? 7 : 5;
            if (actual != (age <= last ? 32 : 33)) {
                throw new AssertionError("Wrong ticket lifetime " + i + " age=" + age + " level=" + actual);
            }
        }
        // The force index may remain populated after a ticket expires. Record
        // this separately so a stale index cannot pass the level checks above.
        forcedIndex.append(manager.shouldForceTicks(positions[1].toLong()) ? '1' : '0');
        if (++age <= 8) return false;
        source.removeRegionTicket(TIMED, positions[1], 1, 1, true);
        for (int i = 0; i < positions.length; ++i) source.removeRegionTicket(ANCHOR, positions[i], 0, i);
        Files.writeString(Path.of(phase + "-tickets.txt"), forcedIndex);
        System.out.println("TERRAIN TICKETS " + phase + " ages=0..8 last=5,5,7,1 forcedIndex=" + forcedIndex);
        return true;
    }

    private void checkHeight(ServerLevel level) throws Exception {
        final int min = -128, max = 384;
        if (level.dimensionType().minY() != min || level.dimensionType().height() != max - min
                || level.getMinBuildHeight() != min || level.getMaxBuildHeight() != max
                || level.getHeight() != max - min || level.getSectionsCount() != 32
                || level.getMinSection() != -8 || level.getMaxSection() != 24) {
            throw new AssertionError("Wrong custom level bounds " + level.getMinBuildHeight() + ".." + level.getMaxBuildHeight());
        }
        var chunk = level.getChunk(-2, 3);
        if (chunk.getSections().length != 32) throw new AssertionError("Wrong section array size");
        for (int y = min - 17; y <= max + 17; ++y) {
            var pos = new BlockPos(-29, y, 50);
            int index = (y >> 4) + 8;
            boolean outside = y < min || y >= max;
            if (level.isOutsideBuildHeight(y) != outside || level.isOutsideBuildHeight(pos) != outside
                    || level.getSectionIndex(y) != index || chunk.getSectionIndex(y) != index
                    || level.getSectionIndexFromSectionY(y >> 4) != index
                    || level.getSectionYFromSectionIndex(index) != (y >> 4)) {
                throw new AssertionError("Wrong vertical section mapping at " + pos);
            }
            if (outside && (!level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.VOID_AIR)
                    || !level.getFluidState(pos).isEmpty())) throw new AssertionError("Wrong outside state " + pos);
        }
        for (int y : new int[]{min, max - 1}) {
            var pos = new BlockPos(-29, y, 50);
            var expected = y == min ? net.minecraft.world.level.block.Blocks.EMERALD_BLOCK
                    : net.minecraft.world.level.block.Blocks.LAPIS_BLOCK;
            if ("height-write".equals(phase)) level.setBlock(pos, expected.defaultBlockState(), 18);
            if (!level.getBlockState(pos).is(expected) || !chunk.getBlockState(pos).is(expected)) {
                throw new AssertionError("Lost height marker " + pos);
            }
        }
        Files.writeString(Path.of(phase + ".tsv"), "-128 384 32\n");
        System.out.println("TERRAIN PASS " + phase + " bounds=-128..384 sections=32");
        done = true;
        level.getServer().halt(false);
    }

    void tick(ServerLevel level, MethodHandle future, Runnable publish) {
        if (done || wait-- > 0) return;
        try {
            if (phase.startsWith("height-")) {
                if (checkExpiry(level.getChunkSource(), publish)) checkHeight(level);
                return;
            }
            var source = level.getChunkSource();
            if (stage == null) {
                if (index == CENTERS.length) {
                    done = true;
                    if (states != null) states.close();
                    if (lightBytes != null) lightBytes.close();
                    if (withBiomes) {
                        if (biomeNames.size() < 4 || blockNames.isEmpty() || lightRows.size() != 150) {
                            throw new AssertionError("Missing generated biome/block/light evidence");
                        }
                        Files.write(Path.of(phase + "-light.tsv"), lightRows, StandardCharsets.UTF_8);
                        Files.write(Path.of(phase + "-biomes.txt"), biomeNames, StandardCharsets.UTF_8);
                        Files.write(Path.of(phase + "-blocks.txt"), blockNames, StandardCharsets.UTF_8);
                        System.out.println("TERRAIN MODS biomes=" + biomeNames.size() + " blocks=" + blockNames.size());
                    }
                    Files.write(Path.of(phase + ".tsv"), rows, StandardCharsets.UTF_8);
                    System.out.println("TERRAIN PASS " + phase + " samples=" + rows.size());
                    level.getServer().halt(false);
                    return;
                }
                if (withBiomes && index == 0) selectBiomes(level);
                settled = false;
                group();
                start(source, write ? ChunkStatus.SURFACE : ChunkStatus.FULL, future, publish);
                return;
            }
            for (var task : pending) if (!task.isDone()) return;
            if (withBiomes && stage == ChunkStatus.FULL && !settled) {
                settled = true;
                wait = 6;
                return;
            }
            for (int i = 0; i < targets.size(); ++i) {
                ChunkPos pos = targets.get(i);
                ChunkAccess chunk = pending.get(i).join().orElse(null);
                if (chunk == null || !chunk.getPos().equals(pos) || !chunk.getPersistedStatus().isOrAfter(stage)
                        || (!write && newlyGenerated.contains(pos.toLong()))) {
                    throw new AssertionError("Missing or regenerated chunk " + pos + " during " + phase + " " + stage);
                }
                int[] center = CENTERS[index];
                if (stage != ChunkStatus.FEATURES && Math.abs(pos.x - center[0]) <= 2 && Math.abs(pos.z - center[1]) <= 2) {
                    sample(level, chunk);
                }
            }
            if (stage == ChunkStatus.SURFACE) {
                start(source, ChunkStatus.CARVERS, future, publish);
            } else if (stage != ChunkStatus.FULL) {
                // Cross-border feature writes depend on ordering. Advance one completed future at
                // a time and pin the support ring, including the neighbours required for lighting.
                start(source, ordered && feature < decorated.size() ? ChunkStatus.FEATURES : ChunkStatus.FULL, future, publish);
            } else {
                if (write && !withBiomes && index == 0) checkDensity(level, pending.get(pending.size() / 2).join().orElse(null));
                if (index == 1 && !withBiomes) checkShipwreck(level);
                System.out.println("TERRAIN group=" + index + " samples=" + rows.size());
                tickets(source, full, ChunkStatus.FULL, false);
                pending.clear();
                stage = null;
                ++index;
                wait = 15;
            }
        } catch (Throwable failure) {
            done = true;
            System.out.println("TERRAIN FAIL " + phase + " " + failure);
            failure.printStackTrace();
            level.getServer().halt(false);
        }
    }

    private java.util.zip.GZIPOutputStream states;
    private final StringBuilder run = new StringBuilder();

    private void emit(BlockState state, int count) {
        run.append(count).append(' ').append(state).append('\n');
    }

    private static String hex(MessageDigest digest) { return HexFormat.of().formatHex(digest.digest()); }

    private void sample(ServerLevel level, ChunkAccess chunk) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ChunkPos pos = chunk.getPos();
        int x0 = pos.getMinBlockX(), z0 = pos.getMinBlockZ();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        boolean dump = write && stage == ChunkStatus.FULL;
        if (dump && states == null) states = new java.util.zip.GZIPOutputStream(Files.newOutputStream(Path.of("states.gz")));
        run.setLength(0);
        if (dump) run.append('@').append(pos.x).append('/').append(pos.z).append(' ').append(chunk.getMinBuildHeight()).append('\n');
        BlockState previous = null;
        int count = 0;
        // State names and biome keys, never numerical registry IDs.
        for (int y = chunk.getMinBuildHeight(); y < chunk.getMaxBuildHeight(); ++y) {
            for (int z = z0; z < z0 + 16; ++z) {
                for (int x = x0; x < x0 + 16; ++x) {
                    var state = chunk.getBlockState(cursor.set(x, y, z));
                    if (withBiomes && stage == ChunkStatus.FULL && state != previous) {
                        var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
                        if ("biomesoplenty".equals(id.getNamespace())) blockNames.add(id.toString());
                        if (!dump) previous = state;
                    }
                    if (dump) {
                        if (state != previous) {
                            if (previous != null) emit(previous, count);
                            previous = state;
                            count = 0;
                        }
                        ++count;
                    }
                    digest.update(names.computeIfAbsent(state, s -> (s + "\n").getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
        if (dump) {
            emit(previous, count);
            states.write(run.toString().getBytes(StandardCharsets.UTF_8));
        }
        String blocks = hex(digest);
        for (int y = chunk.getMinBuildHeight() >> 2; y < (chunk.getMaxBuildHeight() >> 2); ++y) {
            for (int z = z0 >> 2; z < (z0 >> 2) + 4; ++z) {
                for (int x = x0 >> 2; x < (x0 >> 2) + 4; ++x) {
                    var key = chunk.getNoiseBiome(x, y, z).unwrapKey().orElseThrow().location();
                    if (withBiomes && stage == ChunkStatus.FULL && "biomesoplenty".equals(key.getNamespace())) {
                        biomeNames.add(key.toString());
                    }
                    digest.update((key + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        String biomes = hex(digest);
        if (withBiomes && stage == ChunkStatus.FULL) {
            if (!chunk.isLightCorrect()) throw new AssertionError("Incomplete light " + pos);
            if (lightBytes == null) lightBytes = new java.io.DataOutputStream(
                    new java.util.zip.GZIPOutputStream(Files.newOutputStream(Path.of(phase + "-light.bin.gz"))));
            byte[] light = new byte[256 * (chunk.getMaxBuildHeight() - chunk.getMinBuildHeight())];
            int next = 0;
            for (int y = chunk.getMinBuildHeight(); y < chunk.getMaxBuildHeight(); ++y) {
                for (int z = z0; z < z0 + 16; ++z) {
                    for (int x = x0; x < x0 + 16; ++x) {
                        cursor.set(x, y, z);
                        int block = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, cursor);
                        int sky = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, cursor);
                        if (((block | sky) & ~15) != 0) throw new AssertionError("Invalid light " + cursor);
                        light[next++] = (byte)(sky << 4 | block);
                    }
                }
            }
            lightBytes.writeInt(pos.x);
            lightBytes.writeInt(pos.z);
            lightBytes.writeInt(chunk.getMinBuildHeight());
            lightBytes.writeInt(light.length);
            lightBytes.write(light);
            digest.update(light);
            lightRows.add(pos.x + "\t" + pos.z + "\t" + hex(digest));
        }
        List<String> structures = new ArrayList<>();
        var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        chunk.getAllStarts().forEach((type, start) -> {
            if (start.isValid()) {
                // The live start may still cache the pre-placement box (e.g. for a shipwreck
                // adjusted to the ocean floor). Compare persisted piece positions instead.
                var box = type.adjustBoundingBox(net.minecraft.world.level.levelgen.structure.StructurePiece.createBoundingBox(start.getPieces().stream()));
                if (pos.x == -256 && pos.z == -255) {
                    System.out.println("TERRAIN structure " + phase + " " + registry.getKey(type) + " cached="
                            + start.getBoundingBox() + " pieces=" + box);
                }
                for (var piece : start.getPieces()) {
                    structures.add(registry.getKey(type) + "/" + net.minecraft.core.registries.BuiltInRegistries.STRUCTURE_PIECE.getKey(piece.getType())
                            + "/" + piece.getBoundingBox());
                }
                structures.add(registry.getKey(type) + ":" + box.minX() + "," + box.minY() + "," + box.minZ()
                        + "," + box.maxX() + "," + box.maxY() + "," + box.maxZ());
            }
        });
        chunk.getAllReferences().forEach((type, chunks) -> {
            if (chunks.isEmpty()) return;
            var refs = chunks.toLongArray();
            Arrays.sort(refs);
            structures.add(registry.getKey(type) + "@" + Arrays.toString(refs));
        });
        structures.sort(String::compareTo);
        for (String value : structures) digest.update((value + "\n").getBytes(StandardCharsets.UTF_8));
        String starts = hex(digest);
        for (var offsets : chunk.getPostProcessing()) {
            short[] values = offsets == null ? new short[0] : offsets.toShortArray();
            Arrays.sort(values);
            for (short value : values) {
                digest.update((byte)(value >>> 8));
                digest.update((byte)value);
            }
            digest.update((byte)255);
        }
        rows.add(String.join("\t", stage == ChunkStatus.SURFACE ? "surface" : stage == ChunkStatus.CARVERS ? "carvers" : "full",
                Integer.toString(pos.x), Integer.toString(pos.z), blocks, biomes, starts, hex(digest), Integer.toString(structures.size())));
    }
}
