package ci.benchmark;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataType;

/**
 * Rotate through sixteen groups crossing negative region boundaries while
 * the clients are moving. Save expected versions separately from the world
 * and read every position without generation in a second JVM.
 */
final class SoakChunks implements Listener {
    private static final int GROUPS = 16, SIDE = 4, BATCH = SIDE * SIDE;
    private static final int SPACING = 30;
    private static final Path MANIFEST = Path.of("soak-versions.txt");
    private final Map<Long, Target> positions = new HashMap<>();
    private final Target[] targets = new Target[GROUPS * BATCH];
    private final BukkitBenchmark plugin;
    private final World world;
    private final NamespacedKey key;
    private final boolean verify;
    private int age, requestedAt, startedAt, cycles, requests, completed, cancelled, acquired, released;
    private int pending, group = -1, draining;
    private volatile Throwable failure;

    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    private long started, mainCpu, mainBytes, firstSave, beforeSaveCpu, beforeSaveBytes;
    private int saves;
    private jdk.jfr.Recording recording;
    private boolean captured;

    @EventHandler public void beginTick(com.destroystokyo.paper.event.server.ServerTickStartEvent event) {
        if (verify) return;
        saves = 0;
        started = System.nanoTime();
        mainCpu = THREADS.getCurrentThreadCpuTime();
        mainBytes = THREADS.getCurrentThreadAllocatedBytes();
    }

    @EventHandler public void save(org.bukkit.event.world.WorldSaveEvent event) {
        if (verify || saves++ != 0) return;
        firstSave = System.nanoTime();
        beforeSaveCpu = THREADS.getCurrentThreadCpuTime();
        beforeSaveBytes = THREADS.getCurrentThreadAllocatedBytes();
    }

    @EventHandler public void endTick(com.destroystokyo.paper.event.server.ServerTickEndEvent event) {
        if (verify || started == 0) return;
        long end = System.nanoTime();
        if (saves == 0 && end - started < 50_000_000L) return;
        long cpu = THREADS.getCurrentThreadCpuTime();
        long bytes = THREADS.getCurrentThreadAllocatedBytes();
        // The suffix includes all remaining work after the first WorldSaveEvent.
        // Attribute actual save CPU with the independent JFR trace below.
        System.out.printf(java.util.Locale.ROOT,
                "PLAYER_BENCH tick number=%d age=%d saves=%d wall_ms=%.3f main_ms=%.3f bytes=%d"
                        + " suffix_ms=%.3f suffix_main_ms=%.3f suffix_bytes=%d%n",
                event.getTickNumber(), age, saves, (end - started) / 1e6, (cpu - mainCpu) / 1e6, bytes - mainBytes,
                saves == 0 ? 0.0 : (end - firstSave) / 1e6, saves == 0 ? 0.0 : (cpu - beforeSaveCpu) / 1e6,
                saves == 0 ? 0 : bytes - beforeSaveBytes);
        if (recording != null && saves > 0) captured = true;
    }

    private void endTrace() throws Exception {
        Path file = Path.of("first-save.jfr");
        try (var active = recording) {
            active.dump(file);
            recording = null;
        }
        // Only report method counts. Raw recordings never leave the temporary JVM directory.
        Map<String, Integer> counts = new HashMap<>();
        int samples = 0;
        try (var input = new jdk.jfr.consumer.RecordingFile(file)) {
            while (input.hasMoreEvents()) {
                var event = input.readEvent();
                if (!event.getEventType().getName().equals("jdk.ExecutionSample") || event.getStackTrace() == null) continue;
                var thread = event.getThread("sampledThread");
                if (thread == null || !"Server thread".equals(thread.getJavaName())) continue;
                var frames = event.getStackTrace().getFrames();
                if (frames.stream().noneMatch(f -> f.getMethod().getName().equals("saveEverything")
                        && f.getMethod().getType().getName().equals("net.minecraft.server.MinecraftServer"))) continue;
                ++samples;
                for (var frame : frames) {
                    var method = frame.getMethod();
                    String name = method.getType().getName() + "." + method.getName();
                    if (name.startsWith("com.mohistmc.") || name.startsWith("ca.spottedleaf.")
                            || name.startsWith("net.minecraft.") || name.startsWith("net.neoforged.")) {
                        counts.merge(name, 1, Integer::sum);
                        break;
                    }
                }
            }
        } finally {
            Files.deleteIfExists(file);
        }
        System.out.println("PLAYER_BENCH save_samples=" + samples);
        counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(16)
                .forEach(entry -> System.out.println("PLAYER_BENCH save_site " + entry));
    }

    private static final class Target {
        final int x, z;
        int version, loads, unloads;
        boolean held;
        Chunk chunk;

        Target(int index) {
            int group = index / BATCH;
            x = -322 - (group % 4) * 64 + index % SIDE;
            z = -322 - (group / 4) * 64 + index / SIDE % SIDE;
        }

        Material material() {
            return (version & 1) == 1 ? Material.SEA_LANTERN : Material.STONE;
        }

        int emission() {
            return (version & 1) == 1 ? 14 : 0;
        }

        @Override public String toString() { return x + "," + z + "@" + version; }
    }

    SoakChunks(BukkitBenchmark plugin, World world, boolean verify) {
        this.plugin = plugin;
        this.world = world;
        this.verify = verify;
        this.key = new NamespacedKey(plugin, "generation");
        for (int i = 0; i < targets.length; ++i) {
            Target target = targets[i] = new Target(i);
            positions.put(coordinate(target.x, target.z), target);
        }
        Bukkit.getPluginManager().registerEvents(this, plugin);
        if (!verify && Boolean.getBoolean("bench.traceSaves")) {
            recording = new jdk.jfr.Recording();
            recording.setMaxSize(12L << 20);
            recording.setMaxAge(java.time.Duration.ofSeconds(15));
            recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1)).withStackTrace();
            recording.start();
        }
    }

    private void start() throws Exception {
        for (String name : new String[]{"Chunky", "Multiverse-Core", "WorldEdit"}) {
            if (!Bukkit.getPluginManager().isPluginEnabled(name)) throw new AssertionError("Missing plugin " + name);
        }
        Class<?> registry = Class.forName("net.neoforged.fml.ModList");
        Object mods = registry.getMethod("get").invoke(null);
        for (String id : new String[]{"ferritecore", "lithium", "modernfix"}) {
            if (!Boolean.TRUE.equals(registry.getMethod("isLoaded", String.class).invoke(mods, id))) {
                throw new AssertionError("Missing mod " + id);
            }
        }
        if (verify) {
            var versions = Files.readAllLines(MANIFEST);
            if (versions.size() != targets.length) throw new AssertionError("Incomplete manifest");
            for (int i = 0; i < targets.length; ++i) {
                if ((targets[i].version = Integer.parseInt(versions.get(i))) < 1) throw new AssertionError("Unvisited target");
            }
        }
        System.out.println("SOAK releases plugins=3 mods=3 verify=" + verify);
    }

    private static long coordinate(int x, int z) {
        return (long)z << 32 | (x & 0xffffffffL);
    }

    private void lifecycle(Chunk chunk, boolean load) {
        if (chunk.getWorld() != world) return;
        var target = positions.get(coordinate(chunk.getX(), chunk.getZ()));
        if (target == null) return;
        if (!Bukkit.isPrimaryThread() || target.held || target.loads - target.unloads != (load ? 0 : 1)) {
            failure = new AssertionError("Invalid lifecycle " + target + " load=" + load + " held=" + target.held);
        }
        if (load) ++target.loads;
        else ++target.unloads;
    }

    @EventHandler public void load(ChunkLoadEvent event) { lifecycle(event.getChunk(), true); }
    @EventHandler public void unload(ChunkUnloadEvent event) { lifecycle(event.getChunk(), false); }

    private void request(Target target, boolean urgent) {
        ++requests;
        world.getChunkAtAsync(target.x, target.z, target.version == 0, urgent).whenComplete((chunk, error) -> {
            try {
                if (error != null) throw new AssertionError("Request failed " + target, error);
                if (!Bukkit.isPrimaryThread() || chunk == null || chunk.getWorld() != world
                        || chunk.getX() != target.x || chunk.getZ() != target.z || !chunk.isLoaded()
                        || target.loads != target.unloads + 1 || (target.held && target.chunk != chunk)) {
                    throw new AssertionError("Invalid callback " + target);
                }
                if (!target.held) {
                    if (!world.addPluginChunkTicket(target.x, target.z, plugin)
                            || world.addPluginChunkTicket(target.x, target.z, plugin)
                            || !world.getPluginChunkTickets(target.x, target.z).contains(plugin)) {
                        throw new AssertionError("Failed to pin " + target);
                    }
                    target.held = true;
                    target.chunk = chunk;
                    ++acquired;
                    var data = chunk.getPersistentDataContainer();
                    Integer version = data.get(key, PersistentDataType.INTEGER);
                    var block = chunk.getBlock(8, 128, 8);
                    if (target.version == 0 ? version != null : !Integer.valueOf(target.version).equals(version)
                            || block.getType() != target.material()
                            || chunk.getBlock(9, 128, 8).getLightFromBlocks() != target.emission()) {
                        throw new AssertionError("Unexpected saved state " + target + " stored=" + version
                                + " block=" + block.getType() + " light=" + chunk.getBlock(9, 128, 8).getLightFromBlocks());
                    }
                    if (!verify) {
                        data.set(key, PersistentDataType.INTEGER, ++target.version);
                        block.setType(target.material(), false);
                    }
                }
                ++completed;
                --pending;
            } catch (Throwable problem) {
                if (failure == null) failure = problem;
            }
        });
    }

    private boolean free(Target target) {
        return !target.held && target.loads == target.unloads && !world.isChunkLoaded(target.x, target.z);
    }

    private void begin(int next) {
        group = next;
        startedAt = requestedAt = age;
        pending = BATCH + SIDE;
        for (int i = 0; i < BATCH; ++i) {
            var target = targets[group * BATCH + i];
            request(target, false);
            if (i % SIDE == 0) request(target, true);
            if (i == 0) {
                var discard = world.getChunkAtAsync(target.x, target.z, target.version == 0, false);
                if (!discard.cancel(false) || !discard.isCancelled()) throw new AssertionError("Cannot cancel " + target);
                ++cancelled;
            }
        }
    }

    private void updateBatch() {
        if (age - startedAt > 600) throw new AssertionError("Group stalled " + group + " pending=" + pending);
        if (pending != 0) return;
        for (int i = 0; i < BATCH; ++i) {
            var target = targets[group * BATCH + i];
            if (!target.held || !target.chunk.isLoaded() || target.chunk.getBlock(8, 128, 8).getType() != target.material()) {
                throw new AssertionError("Unpinned or changed " + target);
            }
            if (target.chunk.getBlock(9, 128, 8).getLightFromBlocks() != target.emission()) return;
        }
        for (int i = 0; i < BATCH; ++i) {
            var target = targets[group * BATCH + i];
            target.held = false;
            target.chunk = null;
            if (!world.removePluginChunkTicket(target.x, target.z, plugin)
                    || world.getPluginChunkTickets(target.x, target.z).contains(plugin)
                    || !world.unloadChunkRequest(target.x, target.z)) {
                throw new AssertionError("Release failed " + target);
            }
            ++released;
        }
        ++cycles;
        group = -1;
    }

    private boolean drain() throws Exception {
        if (++draining > 600) throw new AssertionError("Timed out draining chunks");
        int loads = 0, unloads = 0;
        for (var target : targets) {
            if (!free(target)) return false;
            if (world.getPluginChunkTickets(target.x, target.z).contains(plugin)
                    || target.loads != (verify ? 1 : target.version)) throw new AssertionError("Lifecycle mismatch " + target);
            loads += target.loads;
            unloads += target.unloads;
        }
        if (cycles < GROUPS || completed != requests || completed != cycles * (BATCH + SIDE) || cancelled != cycles
                || acquired != cycles * BATCH || released != acquired || loads != acquired || unloads != loads) {
            throw new AssertionError("Unbalanced cycles=" + cycles + " completed=" + completed + " loads=" + loads);
        }
        if (recording != null) {
            if (!captured) throw new AssertionError("No complete world save captured");
            endTrace();
        }
        if (!verify) Files.write(MANIFEST, Arrays.stream(targets).map(t -> Integer.toString(t.version)).toList());
        System.out.println("CHUNK_BENCH done phase=" + (verify ? "verify" : "soak") + " errors=0 cycles=" + cycles
                + " requests=" + requests + " callbacks=" + completed + " cancelled=" + cancelled
                + " acquired=" + acquired + " released=" + released + " loads=" + loads + " unloads=" + unloads);
        return true;
    }

    boolean tick(boolean stop) throws Exception {
        if (captured && recording != null && recording.getState() == jdk.jfr.RecordingState.RUNNING) recording.stop();
        if (++age == 1) start();
        if (failure != null) throw new AssertionError("Soak callback", failure);
        if (group >= 0) updateBatch();
        if (age % 1200 == 0) {
            var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long retained = 0;
            for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
                var after = pool.getCollectionUsage();
                if (pool.getType() == java.lang.management.MemoryType.HEAP && after != null) {
                    retained += after.getUsed();
                }
            }
            System.out.println("CHUNK_BENCH progress ticks=" + age + " cycles=" + cycles + " live=" + world.getLoadedChunks().length
                    + " held=" + (acquired - released) + " heap=" + heap.getUsed() + " max_heap=" + heap.getMax() + " post_gc_heap=" + retained);
        }
        if (group >= 0) return false;
        if (stop || (verify && cycles == GROUPS)) return drain();
        if (cycles != 0 && !verify && age - requestedAt < SPACING) return false;
        int next = cycles % GROUPS;
        for (int i = 0; i < BATCH; ++i) {
            if (!free(targets[next * BATCH + i])) {
                if (age - requestedAt > 600) throw new AssertionError("Target stayed loaded " + next);
                return false;
            }
        }
        begin(next);
        return false;
    }

    void verifyTick() {
        try {
            if (!tick(false)) return;
        } catch (Throwable problem) {
            System.out.println("CHUNK_BENCH FAIL " + problem);
            problem.printStackTrace();
        }
        Bukkit.shutdown();
    }
}
