package ci.benchmark;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;

/** Continuous, non-generating reads on a copy of a verified common region fixture. */
final class StreamWorkload implements Listener {
    private static final com.sun.management.OperatingSystemMXBean CPU =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int SIDE = 16, GROUPS = 4, SIZE = SIDE * SIDE * GROUPS;
    private static final int WINDOW = Integer.getInteger("bench.window", 128);
    private static final int WIDTH = SIDE + 4, AREA = WIDTH * WIDTH;
    private final boolean explicitUnload = Boolean.getBoolean("bench.unload");
    private final boolean reverse = Boolean.getBoolean("bench.reverse");
    private final boolean reverseTargets = Boolean.getBoolean("bench.reverseTargets");
    private final BukkitBenchmark plugin;
    private final World world;
    private final int rotation = Math.floorMod(Integer.getInteger("bench.rotation", 0), 4);
    private int sequence;

    // Keep the warm-up footprint fixed. Rotate the four measured regions
    // identically for each server in a pair so stage order is not geography.
    private int region(int stage) {
        return stage == 0 ? 0 : 1 + ((stage - 1 + rotation) & 3);
    }
    private int delay = 50;
    private int next;
    private boolean stopped;
    private volatile Throwable failure;
    private Stage current;
    private long started, startCpu, startMain, ended, observedCpu, observedMain;
    private int lastEvent;
    private static final long TAIL_LIMIT_NS = 20_000_000_000L;
    private final ChunkWorkload.Profile profile = new ChunkWorkload.Profile("stream");
    private final Stage[] stages = new Stage[5];

    StreamWorkload(BukkitBenchmark plugin, World world) {
        this.plugin = plugin;
        this.world = world;
        for (int i = 0; i < stages.length; ++i) {
            stages[i] = new Stage(i, ((i == 2 || i == 3) ^ reverse) ? 20 : 5);
        }
    }

    private static int tickNumber() { return Bukkit.getServer().getCurrentTick(); }
    private static double millis(long ns) { return ns * 1.0e-6; }
    private static double quantile(long[] values, int n, int percentile) {
        if (n == 0) return 0;
        var copy = Arrays.copyOf(values, n);
        Arrays.sort(copy);
        return millis(copy[(percentile * n - 1) / 100]);
    }

    // Count each stage's own edges, even if a late unload occurs in another stage.
    private void event(int x, int z, boolean loaded, boolean fresh) {
        final int offset = x - 249, dz = z - 249;
        if (offset < 0 || offset >= stages.length * GROUPS * 32 || offset % 32 >= WIDTH || dz < 0 || dz >= WIDTH) return;
        final int region = offset / (32 * GROUPS);
        final Stage s = stages[region == 0 ? 0 : 1 + ((region - 1 - rotation) & 3)];
        final int local = (offset / 32 % GROUPS) * AREA + dz * WIDTH + offset % 32;
        final int tick = tickNumber();
        if (ended != 0) lastEvent = tick;
        if (loaded) {
            s.loadedAt[local] = tick;
            s.loadOrder[local] = ++sequence;
            if (failure == null && (fresh || s.started == 0)) failure = new AssertionError("Unexpected load " + x + "," + z + " fresh=" + fresh);
            if (s.seen[local]) ++s.repeated;
            s.seen[local] = true;
            ++s.loads;
        } else {
            s.unloadedAt[local] = tick;
            s.unloadOrder[local] = ++sequence;
            ++s.unloads;
        }
    }

    @EventHandler public void load(ChunkLoadEvent e) {
        if (e.getWorld() == world) event(e.getChunk().getX(), e.getChunk().getZ(), true, e.isNewChunk());
    }

    @EventHandler public void unload(ChunkUnloadEvent e) {
        if (e.getWorld() == world) event(e.getChunk().getX(), e.getChunk().getZ(), false, false);
    }

    void tick() {
        if (stopped) return;
        try {
            if (failure != null) throw failure;
            if (delay-- > 0) return;
            if (current == null) {
                if (next == stages.length) {
                    if (!reportSession()) return;
                    profile.finish();
                    for (Stage s : stages) s.report();
                    System.out.println("CHUNK_BENCH done phase=stream errors=0");
                    stopped = true;
                    Bukkit.shutdown();
                    return;
                }
                if (next == 1) {
                    profile.start();
                    startCpu = CPU.getProcessCpuTime();
                    startMain = THREADS.getCurrentThreadCpuTime();
                    started = System.nanoTime();
                }
                current = stages[next++];
                current.start();
            }
            if (current.advance()) {
                current = null;
                if (next == stages.length) {
                    ended = System.nanoTime();
                    observedCpu = CPU.getProcessCpuTime() - startCpu;
                    observedMain = THREADS.getCurrentThreadCpuTime() - startMain;
                    profile.boundary(false);
                    lastEvent = tickNumber();
                }
            }
        } catch (Throwable problem) {
            stopped = true;
            System.out.println("CHUNK_BENCH FAIL phase=stream cause=" + problem);
            problem.printStackTrace();
            Bukkit.shutdown();
        }
    }

    // Include inter-stage work once in the full session. After the measured interval,
    // watch the whole footprint for paired load/unload events and three quiet ticks.
    // These are Bukkit visibility observations, not proof of durable disk writes.
    private boolean reportSession() {
        int outstanding = 0;
        for (Stage s : stages) outstanding += s.loads - s.unloads;
        long now = System.nanoTime();
        long extra = now - ended;
        boolean quiet = tickNumber() - lastEvent >= 3;
        if ((outstanding != 0 || !quiet) && extra < TAIL_LIMIT_NS) return false;
        long tailCpu = CPU.getProcessCpuTime() - startCpu - observedCpu;
        long tailMain = THREADS.getCurrentThreadCpuTime() - startMain - observedMain;
        int remaining = 0;
        for (int group = 0; group < stages.length * GROUPS; ++group) {
            for (int dx = 0; dx < WIDTH; ++dx) {
                for (int dz = 0; dz < WIDTH; ++dz) {
                    if (world.isChunkLoaded(249 + group * 32 + dx, 249 + dz)) ++remaining;
                }
            }
        }
        System.out.println(String.format(Locale.ROOT,
                "CHUNK_BENCH session phase=stream targets=%d elapsed_ms=%.3f cpu_ms=%.3f main_ms=%.3f"
                + " tail_ms=%.3f tail_cpu_ms=%.3f tail_main_ms=%.3f balance=%d remaining=%d quiet=%d processors=%d",
                SIZE * (stages.length - 1), millis(ended - started), millis(observedCpu), millis(observedMain),
                millis(extra), millis(tailCpu), millis(tailMain), outstanding, remaining, quiet ? 1 : 0,
                Runtime.getRuntime().availableProcessors()));
        return true;
    }

    private final class Stage {
        final int index, hold;
        final int[] order = new int[SIZE], deadlines = new int[SIZE];
        final int[] firstTicket = new int[GROUPS], firstRelease = new int[GROUPS], firstUnloadRequest = new int[GROUPS];
        final boolean[] seen = new boolean[GROUPS * AREA];
        final int[] loadedAt = new int[GROUPS * AREA], unloadedAt = new int[GROUPS * AREA];
        final int[] requestedAt = new int[SIZE], requestOrder = new int[SIZE];
        final int[] loadOrder = new int[GROUPS * AREA], unloadOrder = new int[GROUPS * AREA];
        final long[] times = new long[SIZE], held = new long[SIZE], gaps = new long[4096];
        long started, first, last, released, observed, cpu, main, bytes, lastTick;
        long beforeDrainCpu, beforeDrainMain, midStart, midEnd, dispatch;
        int hits, resident, repeatedAtCallbacks, repeatedAtRelease, repeatedAtObservation;
        int unloadAtCallbacks, unloadAtRelease, unloadAtObservation;
        int submitted, completed, removed, peak, releaseTick, ticks, loads, repeated, unloads, atCallbacks, atRelease, atObservation;
        boolean filling;
        Stage(int index, int hold) {
            this.index = index;
            this.hold = hold;
        }
        int axis(int i) { return reverseTargets ? SIDE - 1 - i % SIDE : i % SIDE; }
        int x(int i) { return 251 + (region(index) * GROUPS + i / (SIDE * SIDE)) * 32 + axis(i); }
        int z(int i) { return 251 + axis(i / SIDE); }
        int key(int i) { return (i / (SIDE * SIDE)) * AREA + (z(i) - 249) * WIDTH + axis(i) + 2; }
        void start() {
            cpu = CPU.getProcessCpuTime();
            main = THREADS.getCurrentThreadCpuTime();
            bytes = THREADS.getCurrentThreadAllocatedBytes();
            lastTick = started = System.nanoTime();
            fill();
            dispatch = System.nanoTime() - started;
        }

        // Refill from callbacks without recursing if the future was already completed.
        void fill() {
            if (filling) return;
            filling = true;
            try {
                while (failure == null && submitted < SIZE && submitted - completed < WINDOW) {
                    final int i = submitted++, x = x(i), z = z(i);
                    requestedAt[i] = tickNumber();
                    requestOrder[i] = ++sequence;
                    if (world.isChunkLoaded(x, z)) ++hits;
                    final long sent = System.nanoTime();
                    world.getChunkAtAsync(x, z, false, false).whenComplete((chunk, error) -> {
                        try {
                            if (error != null) throw error;
                            if (!Bukkit.isPrimaryThread()) throw new AssertionError("Async callback " + x + "," + z);
                            if (current != this) throw new AssertionError("Late stage " + index + " callback " + x + "," + z);
                            if (chunk == null) throw new AssertionError("Missing stored chunk " + x + "," + z);
                            if (chunk.getX() != x || chunk.getZ() != z) throw new AssertionError("Mismatched position " + x + "," + z);
                            final int callbackOrder = ++sequence;
                            if (!chunk.isLoaded()) {
                                int key = key(i);
                                int group = i / (SIDE * SIDE);
                                throw new AssertionError("Nonresident callback " + x + "," + z
                                        + " stage=" + index + " item=" + i + " request=" + requestedAt[i]
                                        + " load=" + loadedAt[key] + " unload=" + unloadedAt[key]
                                        + " callback=" + tickNumber() + " worldLoaded=" + world.isChunkLoaded(x, z)
                                        + " order(request,load,unload,callback)=" + requestOrder[i] + "," + loadOrder[key]
                                        + "," + unloadOrder[key] + "," + callbackOrder
                                        + " firstInGroup(ticket,release,unloadRequest)=" + firstTicket[group] + ","
                                        + firstRelease[group] + "," + firstUnloadRequest[group]);
                            }
                            Material actual = chunk.getBlock(ChunkWorkload.markerX(x), ChunkWorkload.markerY(x, z),
                                    ChunkWorkload.markerZ(z)).getType();
                            if (actual != Material.EMERALD_BLOCK) throw new AssertionError("Marker " + actual + " at " + x + "," + z);
                            if (!world.addPluginChunkTicket(x, z, plugin)) throw new AssertionError("Duplicate ticket " + x + "," + z);
                            int group = i / (SIDE * SIDE);
                            if (firstTicket[group] == 0) firstTicket[group] = ++sequence;
                            int slot = completed++;
                            last = System.nanoTime();
                            if (slot == 0) first = last;
                            if (completed == WINDOW) midStart = last;
                            if (completed == SIZE - WINDOW) midEnd = last;
                            if (completed == SIZE) {
                                atCallbacks = loads;
                                repeatedAtCallbacks = repeated;
                                unloadAtCallbacks = unloads;
                            }
                            times[slot] = last - sent;
                            order[slot] = i;
                            deadlines[slot] = tickNumber() + hold;
                            held[slot] = last;
                            peak = Math.max(peak, completed - removed);
                            fill();
                        } catch (Throwable ex) {
                            if (failure == null) failure = ex;
                        }
                    });
                }
            } finally {
                filling = false;
            }
        }

        boolean advance() {
            long now = System.nanoTime();
            int tick = tickNumber();
            if (now - started > 120_000_000_000L) throw new AssertionError("Stream stalled at " + completed);
            if (lastTick != 0 && released == 0) gaps[ticks++] = now - lastTick;
            lastTick = now;
            while (removed < completed && deadlines[removed] <= tick) {
                int i = order[removed];
                int x = x(i), z = z(i);
                if (tick != deadlines[removed] || !world.isChunkLoaded(x, z)
                        || !world.removePluginChunkTicket(x, z, plugin)) {
                    throw new AssertionError("Late or missing release " + x + "," + z + " at " + tick + " due " + deadlines[removed]);
                }
                int group = i / (SIDE * SIDE);
                if (firstRelease[group] == 0) firstRelease[group] = ++sequence;
                if (explicitUnload) {
                    if (firstUnloadRequest[group] == 0) firstUnloadRequest[group] = ++sequence;
                    if (!world.unloadChunkRequest(x, z)) throw new AssertionError("Rejected unload " + x + "," + z);
                }
                held[removed] = System.nanoTime() - held[removed];
                ++removed;
            }
            if (removed < SIZE) return false;
            if (released == 0) {
                released = System.nanoTime();
                releaseTick = tick;
                beforeDrainCpu = CPU.getProcessCpuTime() - cpu;
                beforeDrainMain = THREADS.getCurrentThreadCpuTime() - main;
                atRelease = loads;
                repeatedAtRelease = repeated;
                unloadAtRelease = unloads;
            }
            if (tick - releaseTick < 12 || now - released < 600_000_000L) return false;
            observed = now;
            cpu = CPU.getProcessCpuTime() - cpu;
            main = THREADS.getCurrentThreadCpuTime() - main;
            bytes = THREADS.getCurrentThreadAllocatedBytes() - bytes;
            atObservation = loads;
            repeatedAtObservation = repeated;
            unloadAtObservation = unloads;
            // Inventory the whole radius-two footprint after the timed observations.
            for (int group = 0; group < GROUPS; ++group) {
                int origin = 249 + (region(index) * GROUPS + group) * 32;
                for (int dx = 0; dx < WIDTH; ++dx) {
                    for (int dz = 0; dz < WIDTH; ++dz) {
                        if (world.isChunkLoaded(origin + dx, 249 + dz)) ++resident;
                    }
                }
            }
            for (int i = 0; i < SIZE; ++i) {
                int local = key(i);
                if (!seen[local]) throw new AssertionError("Missing target load " + x(i) + "," + z(i));
            }
            return true;
        }

        void report() {
            System.out.println(String.format(Locale.ROOT,
                    "CHUNK_BENCH stream phase=stream stage=%d hold=%d callbacks=%d removed=%d peak=%d"
                    + " first_ms=%.3f elapsed_ms=%.3f steady_ms=%.3f release_ms=%.3f observed_ms=%.3f"
                    + " callback95_ms=%.3f hold50_ms=%.3f hold95_ms=%.3f gap95_ms=%.3f gapmax_ms=%.3f"
                    + " cpu_ms=%.3f main_ms=%.3f observed_cpu_ms=%.3f observed_main_ms=%.3f main_bytes=%d"
                    + " dispatch_ms=%.3f hits=%d resident=%d callback_full=%d callback_repeats=%d callback_unloaded=%d"
                    + " release_full=%d release_repeats=%d release_unloaded=%d full=%d repeats=%d unloaded=%d"
                    + " late_full=%d late_repeats=%d late_unloaded=%d",
                    index, hold, completed, removed, peak, millis(first - started), millis(last - started),
                    millis(midEnd - midStart), millis(released - started), millis(observed - started),
                    quantile(times, SIZE, 95), quantile(held, SIZE, 50), quantile(held, SIZE, 95),
                    quantile(gaps, ticks, 95), quantile(gaps, ticks, 100),
                    millis(beforeDrainCpu), millis(beforeDrainMain), millis(cpu), millis(main), bytes,
                    millis(dispatch), hits, resident, atCallbacks, repeatedAtCallbacks, unloadAtCallbacks,
                    atRelease, repeatedAtRelease, unloadAtRelease, atObservation, repeatedAtObservation, unloadAtObservation,
                    loads - atObservation, repeated - repeatedAtObservation, unloads - unloadAtObservation));
        }
    }
}
