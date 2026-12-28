package ci.benchmark;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

/** Shared real-client workload. The fixture never ships with the server. */
abstract class PlayerWorkload {
    private static final com.sun.management.OperatingSystemMXBean CPU =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    static final int CLIENTS = 6;
    static final int PER_CLIENT = 256;
    private static final boolean DENSE = Boolean.getBoolean("bench.dense");
    private static final int WINDOWS = 4;
    static final int SOAK_MINUTES = Integer.getInteger("bench.soakMinutes", 0);
    private static final int MOVING_WINDOWS = SOAK_MINUTES == 0 ? WINDOWS : SOAK_MINUTES * 12;
    private static final int WINDOW = 100;
    private final double[] last = new double[CLIENTS];
    private final int[] changes = new int[CLIENTS];
    private final double[] distance = new double[CLIENTS];
    private final String token = java.util.Objects.requireNonNull(System.getProperty("bench.session"));
    private final long[] elapsed = new long[WINDOW];
    private int age;
    private int start;
    private int windows;
    private long cpu, main, bytes, wall, gc, previous;
    private jdk.jfr.Recording recording;
    private boolean moving, done;
    private int wait = 35;

    protected abstract void pin(int x, int z);
    protected abstract UUID stand(double x, double z);
    protected abstract boolean online(int index);
    protected abstract void teleport(int index, double x, double z);
    protected abstract double position(int index, double z);
    protected abstract void signal(int index, String message);
    protected abstract long[] tickTimes();
    protected abstract void stop();
    protected boolean background(boolean drain) throws Exception { return true; }

    static String name(int index) { return "PerfClient" + index; }
    private static double x(int index) { return 1032.5 + (DENSE ? 0 : 256 * index); }
    private static double z(int index) { return 1032.5 + (DENSE ? 2 * index - 5 : 0); }

    private void prepare() throws Exception {
        StringBuilder manifest = new StringBuilder();
        for (int i = 0; i < CLIENTS; ++i) {
            double center = x(i);
            if (!DENSE || i == 0) {
                for (int dz = -1; dz <= 1; ++dz) {
                    for (int dx = -1; dx <= 1; ++dx) pin(((int)center >> 4) + dx, 64 + dz);
                }
            }
            for (int n = 0; n < PER_CLIENT; ++n) {
                int id = i * PER_CLIENT + n;
                double sx = center + (DENSE ? 0.6 * (id % 48 - 23.5) : 2 * (n % 16) - 15);
                double sz = 1032.5 + (DENSE ? 0.6 * (id / 48 - 15.5) : 2 * (n / 16) - 15);
                UUID uuid = stand(sx, sz);
                manifest.append(i).append(' ').append(uuid).append(' ').append(sx).append(' ').append(sz).append('\n');
            }
        }
        Files.writeString(Path.of("stands.txt"), manifest);
        System.out.println("PLAYER_BENCH READY dense=" + DENSE);
    }

    private static long gcTime() {
        long time = 0;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) time += Math.max(0, collector.getCollectionTime());
        return time;
    }

    private void begin() {
        Arrays.fill(changes, 0);
        Arrays.fill(distance, 0.0);
        start = age;
        gc = gcTime();
        cpu = CPU.getProcessCpuTime();
        main = THREADS.getCurrentThreadCpuTime();
        bytes = THREADS.getCurrentThreadAllocatedBytes();
        wall = previous = System.nanoTime();
    }

    private void sample() throws java.io.IOException {
        long now = System.nanoTime();
        elapsed[age - start - 1] = now - previous;
        previous = now;
        if (age - start != WINDOW) return;
        long allocated = THREADS.getCurrentThreadAllocatedBytes() - bytes;
        long mainCost = THREADS.getCurrentThreadCpuTime() - main;
        long processCost = CPU.getProcessCpuTime() - cpu;
        long gcCost = gcTime() - gc;
        long[] times = tickTimes().clone();
        if (times.length != WINDOW) throw new AssertionError("Unexpected tick history length " + times.length);
        Arrays.sort(times);
        Arrays.sort(elapsed);
        int min = Arrays.stream(changes).min().orElseThrow(), max = Arrays.stream(changes).max().orElseThrow();
        int minChanges = SOAK_MINUTES == 0 ? 40 : 25;
        int maxChanges = SOAK_MINUTES == 0 ? 60 : 90;
        if (times[0] <= 0 || (moving ? min < minChanges || max > maxChanges : max != 0)) {
            throw new AssertionError("Invalid sample times=" + times[0] + " moving=" + moving + " " + Arrays.toString(changes));
        }
        System.out.printf(Locale.ROOT, "PLAYER_BENCH sample phase=%s window=%d ticks=%d wall_ms=%.3f " +
                        "p50_ms=%.3f p95_ms=%.3f p99_ms=%.3f max_ms=%.3f gap95_ms=%.3f " +
                        "cpu_ms_tick=%.4f main_ms_tick=%.4f main_bytes_tick=%.1f gc_ms=%d min_moves=%d max_moves=%d " +
                        "moves=%d min_blocks=%.1f max_blocks=%.1f%n",
                moving ? "moving" : "stationary", ++windows, WINDOW, (now - wall) / 1e6,
                times[49] / 1e6, times[94] / 1e6, times[98] / 1e6, times[99] / 1e6, elapsed[94] / 1e6,
                processCost / 1e6 / WINDOW, mainCost / 1e6 / WINDOW, (double)allocated / WINDOW, gcCost, min, max,
                Arrays.stream(changes).sum(), Arrays.stream(distance).min().orElseThrow(), Arrays.stream(distance).max().orElseThrow());
        start = 0;
        if (windows == (moving ? MOVING_WINDOWS : WINDOWS)) {
            if (moving) {
                if (recording != null) {
                    try (var active = recording) {
                        active.stop();
                        active.dump(Path.of("players.jfr"));
                    }
                    recording = null;
                }
                for (int i = 0; i < CLIENTS; ++i) signal(i, token + "-pause");
                exitStep = 1;
            } else {
                moving = true;
                windows = 0;
                warm = 240;
                System.out.println("PLAYER_BENCH MOVE");
            }
        }
    }

    // Outside timed windows, cross the tracking boundary in both directions. Require all
    // sockets to consume the final ordered marker before shutdown can remove any entities.
    private int exitStep;
    private int settle;

    private void verifyRoundTrip() {
        if (age % 5 != 0) return;
        switch (exitStep) {
            case 1 -> {
                if (!Files.exists(Path.of("clients.paused"))) return;
                for (int i = 0; i < CLIENTS; ++i) teleport(i, x(i), z(i) + 160);
                exitStep = 2;
            }
            case 2 -> {
                if (!Files.exists(Path.of("clients.away"))) return;
                for (int i = 0; i < CLIENTS; ++i) teleport(i, x(i), z(i));
                exitStep = 3;
            }
            case 3 -> {
                if (!Files.exists(Path.of("clients.returned")) || ++settle < 4) return;
                for (int i = 0; i < CLIENTS; ++i) signal(i, token + "-finish");
                exitStep = 4;
            }
            case 4 -> {
                if (!Files.exists(Path.of("clients.done"))) return;
                done = true;
                System.out.println("PLAYER_BENCH PASS");
                stop();
            }
            default -> throw new AssertionError("Invalid exit step");
        }
    }

    private boolean joined;
    private boolean drained;
    private boolean clientsReady;
    private int warm = 400;

    final void tick() {
        if (done || wait-- > 0) return;
        try {
            if (++age == 1) {
                prepare();
                return;
            }
            if (age > 3400 + MOVING_WINDOWS * (WINDOW + 1)) throw new AssertionError("Client workload stalled");
            if (SOAK_MINUTES != 0 && moving && !drained) {
                drained = background(exitStep != 0);
                if (exitStep != 0 && !drained) return;
            }
            if (exitStep != 0) {
                verifyRoundTrip();
                return;
            }
            if (!joined) {
                for (int i = 0; i < CLIENTS; ++i) if (!online(i)) return;
                for (int i = 0; i < CLIENTS; ++i) teleport(i, x(i), z(i));
                joined = true;
                return;
            }
            if (!clientsReady) {
                if (age % 5 != 0 || !Files.exists(Path.of("clients.ready"))) return;
                clientsReady = true;
                if (Boolean.getBoolean("bench.workerCpu")) {
                    System.out.println("PLAYER_BENCH workers=" + ChunkWorkload.findWorkers().length);
                }
                if (Boolean.getBoolean("bench.profile")) {
                    recording = new jdk.jfr.Recording();
                    recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(2)).withStackTrace();
                    recording.enable("jdk.ObjectAllocationSample").with("throttle", "80/s").withStackTrace();
                    recording.start();
                }
                System.out.println("PLAYER_BENCH WARMUP");
            }
            for (int i = 0; i < CLIENTS; ++i) {
                double here = position(i, z(i));
                if (!Double.isFinite(here) || Math.abs(here - x(i)) > (moving ? 11 : 0)) {
                    throw new AssertionError("Player left test lane " + name(i) + " at " + here);
                }
                if (here != last[i]) {
                    ++changes[i];
                    distance[i] += Math.abs(here - last[i]);
                }
                last[i] = here;
            }
            if (warm-- > 0) return;
            // Each snapshot covers one distinct 100-tick ring, excluding measurement setup.
            if (start == 0) begin();
            else sample();
        } catch (Throwable failure) {
            done = true;
            System.out.println("PLAYER_BENCH FAIL " + failure);
            failure.printStackTrace();
            stop();
        }
    }
}
