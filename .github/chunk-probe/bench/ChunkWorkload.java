package ci.benchmark;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Shared by the Bukkit and NeoForge drivers. No game-specific code or dependencies. */
public abstract class ChunkWorkload {
    private static final com.sun.management.OperatingSystemMXBean CPU =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int SIDE = Integer.getInteger("bench.side", 10);
    private static final int ROUNDS = Integer.getInteger("bench.rounds", 5);
    private static final int HOT = 100_000;
    private static final int COUNT = SIDE * SIDE;
    private static final int PIN = 16;
    private final String phase = System.getProperty("bench.phase");
    protected final boolean reading = !"write".equals(phase);
    protected final boolean direct = "direct".equals(phase);
    private final long[] ticks = new long[16384];
    private int tickSamples;
    private long previousTick;
    private int remainingWait = 50;
    private int round = -1;
    private Batch batch;
    private boolean done;
    private boolean collision;
    protected final boolean support = Boolean.getBoolean("bench.support");
    private int preparing = -1;
    private int fullLoads, freshLoads;
    private jdk.jfr.Recording recording;

    private void startProfile() {
        recording = new jdk.jfr.Recording();
        recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(5)).withStackTrace();
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "120/s").withStackTrace();
        recording.start();
    }

    private void endProfile() throws java.io.IOException {
        if (recording == null) return;
        try (var active = recording) {
            active.stop();
            active.dump(java.nio.file.Path.of(phase + ".jfr"));
        }
        recording = null;
    }
    private int failures;

    protected abstract void request(int x, int z, boolean urgent, Consumer<Boolean> completion);
    protected void prepare(int x, int z) {}
    protected void publish() {}
    protected abstract boolean release(int x, int z);
    protected abstract boolean loaded(int x, int z);
    protected abstract boolean hot(int x, int z);
    protected abstract boolean marker(int x, int z, boolean write);
    protected abstract void pin(int x, int z, boolean forced);
    protected abstract long[] tickTimes();
    protected abstract void shutdown();
    protected abstract void ensureFull(int x, int z);

    // Measure real FULL transitions inside the entire footprint of level-31 tickets.
    // Exclude the initial spawn area and the post-batch hot-cache tests.
    protected final void onLoad(int x, int z, boolean fresh) {
        if (round >= ROUNDS || z < z(0) - 2 || z >= z(0) + SIDE + 2) return;
        int offset = x - x(-1, 0) + 2;
        if (offset < 0 || offset / 32 > ROUNDS || offset % 32 >= SIDE + 4) return;
        ++fullLoads;
        if (fresh) ++freshLoads;
    }

    private void prepareSupport() {
        // Only after every timed write window. Use normal synchronous server APIs so no
        // engine can skip a neighbouring FULL chunk. Bound main-thread work per tick.
        int width = SIDE + 4;
        int area = width * width;
        int total = area * (ROUNDS + 1);
        for (int i = 0; i < 8 && preparing < total; ++i, ++preparing) {
            int group = preparing / area - 1;
            int local = preparing % area;
            int x = x(group, 0) + local % width - 2, z = z(0) + local / width - 2;
            ensureFull(x, z);
            if (!loaded(x, z)) throw new AssertionError("Missing support chunk at " + x + "," + z);
        }
        if (preparing == total) finish();
    }

    private void finish() {
        if (support && !"write".equals(phase) && (freshLoads != 0 || fullLoads < COUNT * ROUNDS + 25)) {
            throw new AssertionError("Expected persisted loads, got " + fullLoads + " total, " + freshLoads + " fresh");
        }
        done = true;
        report("done phase=%s errors=%d full_loads=%d new_loads=%d prepared=%d", phase, failures, fullLoads, freshLoads, preparing);
        shutdown();
    }

    private static int x(int round, int i) { return 251 + 32 * round + i % SIDE; }
    private static int z(int i) { return 251 + i / SIDE; }

    private int hotX(int index) {
        return collision ? x(ROUNDS - 1 - (index & 1), index >>> 1) : x(ROUNDS - 1, index);
    }

    private int hotZ(int index) { return z(collision ? index >>> 1 : index); }

    private void pinTargets(boolean forced) {
        for (int i = 0; i < PIN; ++i) pin(hotX(i), hotZ(i), forced);
    }

    private static long gcMillis() {
        long time = 0;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) time += Math.max(0, collector.getCollectionTime());
        return time;
    }

    private static double ms(long nanos) { return nanos / 1e6; }
    private static double quantile(long[] values, int n, int percent) {
        return n == 0 ? 0 : ms(values[Math.max(0, ((n * percent + 99) / 100) - 1)]);
    }

    private static void report(String format, Object... args) {
        System.out.printf(Locale.ROOT, "CHUNK_BENCH " + format + "%n", args);
    }

    private final class Batch {
        final int unique = round < 0 ? 25 : COUNT;
        final int total = unique + (unique + 7) / 8;
        final AtomicInteger left = new AtomicInteger(total);
        final AtomicInteger errors = new AtomicInteger();
        final long[] latency = new long[unique];
        final long[] submitted = new long[unique];
        final long[] duplicate = new long[total - unique];
        long start;
        long beforeGC;
        long serverThread, cpuStart, mainStart, cpuUsed, mainUsed, allocatedStart, allocated;
        volatile long finish;

        void submit() {
            beforeGC = gcMillis();
            serverThread = Thread.currentThread().threadId();
            allocatedStart = THREADS.getCurrentThreadAllocatedBytes();
            mainStart = THREADS.getCurrentThreadCpuTime();
            cpuStart = CPU.getProcessCpuTime();
            start = System.nanoTime();
            for (int i = 0; i < unique; ++i) prepare(x(round, i), z(i));
            publish();
            for (int i = 0; i < unique; ++i) {
                send(i, i, false);
                if ((i & 7) == 0) send(i, unique + i / 8, true);
            }
        }

        void send(int i, int index, boolean urgent) {
            long sent = System.nanoTime();
            request(x(round, i), z(i), urgent, valid -> {
                long time = System.nanoTime();
                if (urgent) duplicate[index - unique] = time - start;
                else {
                    latency[index] = time - start;
                    submitted[index] = time - sent;
                }
                if (!valid) errors.incrementAndGet();
                if (left.decrementAndGet() == 0) {
                    long end = System.nanoTime();
                    cpuUsed = CPU.getProcessCpuTime() - cpuStart;
                    mainUsed = THREADS.getThreadCpuTime(serverThread) - mainStart;
                    allocated = THREADS.getThreadAllocatedBytes(serverThread) - allocatedStart;
                    finish = end;
                }
            });
        }

        void validate() {
            long gc = gcMillis() - beforeGC;
            int callbackErrors = errors.get();
            int releaseErrors = 0;
            int absent = 0;
            int missing = 0;
            boolean write = phase.equals("write");
            // Both Bukkit read groups verify markers in each callback. Only explicit
            // plugin tickets guarantee residency afterwards. Release grace tickets in both.
            if (!direct) {
                for (int i = 0; i < unique; ++i) {
                    int x = x(round, i), z = z(i);
                    if (!loaded(x, z)) ++absent;
                    else if (!marker(x, z, write)) ++missing;
                }
            }
            for (int i = 0; i < unique; ++i) if (!release(x(round, i), z(i))) ++releaseErrors;
            int bad = callbackErrors + absent + missing + releaseErrors;
            if (bad != 0) report("validation phase=%s round=%d callback=%d absent=%d marker=%d release=%d",
                    phase, round, callbackErrors, absent, missing, releaseErrors);
            failures += bad;
            if (round < 0) {
                report("warmup errors=%d", bad);
                return;
            }
            Arrays.sort(latency);
            Arrays.sort(submitted);
            Arrays.sort(duplicate);
            Arrays.sort(ticks, 0, tickSamples);
            // Work bound for this observed CPU cost and the current vCPU allotment.
            // It is local to this workload. GC and JVM compilation are included.
            double lowerBound = Math.max(mainUsed, (double)cpuUsed / Runtime.getRuntime().availableProcessors());
            report("batch phase=%s round=%d unique=%d total=%d errors=%d elapsed_ms=%.3f rate=%.3f p50_ms=%.3f p95_ms=%.3f p99_ms=%.3f submitted95_ms=%.3f duplicate95_ms=%.3f ticks=%d gap95_ms=%.3f gapmax_ms=%.3f gc_ms=%d cpu_ms=%.3f main_ms=%.3f cores=%.3f cpu_bound_rate=%.3f main_bytes=%d",
                    phase, round, unique, total, bad, ms(finish - start), unique * 1e9 / (finish - start),
                    quantile(latency, unique, 50), quantile(latency, unique, 95), quantile(latency, unique, 99),
                    quantile(submitted, unique, 95), quantile(duplicate, duplicate.length, 95),
                    tickSamples, quantile(ticks, tickSamples, 95), quantile(ticks, tickSamples, 100), gc,
                    ms(cpuUsed), ms(mainUsed), (double)cpuUsed / (finish - start), unique * 1e9 / Math.max(1, lowerBound), allocated);
        }
    }

    public final void tick() {
        if (done) return;
        try {
            if (preparing >= 0) {
                prepareSupport();
                return;
            }
            long now = System.nanoTime();
            if (batch != null && previousTick != 0 && tickSamples < ticks.length) ticks[tickSamples++] = now - previousTick;
            previousTick = now;
            if (remainingWait > 0) {
                --remainingWait;
                return;
            }
            if (round < ROUNDS) {
                if (batch == null) {
                    if (round == 0 && Boolean.getBoolean("bench.profile")) startProfile();
                    tickSamples = 0;
                    batch = new Batch();
                    batch.submit();
                } else if (batch.finish != 0) {
                    batch.validate();
                    batch = null;
                    ++round;
                    remainingWait = 12;
                    if (round == ROUNDS) {
                        endProfile();
                        pinTargets(true);
                        remainingWait = 130;
                    }
                }
                return;
            }
            if (round == ROUNDS && !collision) {
                long[] samples = tickTimes().clone();
                Arrays.sort(samples);
                report("tick phase=%s pinned=%d samples=%d p50_ms=%.4f p95_ms=%.4f p99_ms=%.4f max_ms=%.4f",
                        phase, PIN, samples.length, quantile(samples, samples.length, 50),
                        quantile(samples, samples.length, 95), quantile(samples, samples.length, 99),
                        quantile(samples, samples.length, 100));
            }
            int pass = round++ - ROUNDS - 2;
            if (pass < ROUNDS) {
                int errors = 0;
                long bytes = THREADS.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                for (int i = 0; i < HOT; ++i) {
                    int target = i & (PIN - 1);
                    if (!hot(hotX(target), hotZ(target))) ++errors;
                }
                long elapsed = System.nanoTime() - start;
                long allocated = THREADS.getCurrentThreadAllocatedBytes() - bytes;
                failures += errors;
                if (pass >= 0) report((collision ? "collision" : "hot") + " phase=%s round=%d calls=%d errors=%d ns_per_op=%.3f bytes_per_op=%.2f",
                        phase, pass, HOT, errors, (double)elapsed / HOT, (double)allocated / HOT);
                remainingWait = 2;
                return;
            }
            pinTargets(false);
            if (!collision) {
                // Equal number of pinned chunks, alternating x and x - 32 at the same z.
                collision = true;
                pinTargets(true);
                round = ROUNDS;
                remainingWait = 30;
                return;
            }
            if (support && "write".equals(phase) && failures == 0) preparing = 0;
            else finish();
        } catch (Throwable failure) {
            done = true;
            report("FAIL phase=%s type=%s", phase, failure);
            failure.printStackTrace();
            shutdown();
        }
    }
}
