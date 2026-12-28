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
    private static final double CPU_BUDGET = Double.parseDouble(System.getProperty("bench.cpuBudget",
            Integer.toString(Runtime.getRuntime().availableProcessors())));
    private static final int HOT = 100_000;
    private static final int COUNT = SIDE * SIDE;
    private static final int PIN = 16;
    private final String phase = System.getProperty("bench.phase");
    protected final boolean reading = !"write".equals(phase);
    protected final boolean direct = "direct".equals(phase);
    protected final boolean resident = "resident".equals(phase);
    private final int holdTicks = phase.startsWith("hold-") ? Integer.parseInt(phase.substring(5)) : 0;
    private static final int WIDTH = SIDE + 4, FOOTPRINT = WIDTH * WIDTH;
    private final int[] lastLoad = new int[(ROUNDS + 1) * FOOTPRINT];
    private final int[] lastUnload = new int[lastLoad.length];
    private int sequence;
    private final int[] fullByRing = new int[3];
    private final int[] perBatch = new int[ROUNDS + 1];
    private final long[] fullAt = new long[ROUNDS + 1];
    private int repeatedLoads, targetLoads;
    private long tick;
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
    private final Profile profile = new Profile(phase);

    static final class Profile {
        private final String phase;

        Profile(String phase) {
            this.phase = phase;
        }

        private jdk.jfr.Recording recording;
        private final boolean cpuOnly = Boolean.getBoolean("bench.cpuProfile");

        @jdk.jfr.Name("youer.StreamBoundary")
        @jdk.jfr.StackTrace(false)
        static final class Boundary extends jdk.jfr.Event {
            public boolean start;
        }

        void boundary(boolean start) {
            if (recording == null || !cpuOnly) return;
            Boundary event = new Boundary();
            event.start = start;
            event.commit();
        }

        void start() {
            if (!Boolean.getBoolean("bench.profile")) return;
            recording = new jdk.jfr.Recording();
            recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(5)).withStackTrace();
            if (cpuOnly) recording.enable(Boundary.class).withoutStackTrace();
            else recording.enable("jdk.ObjectAllocationSample").with("throttle", "120/s").withStackTrace();
            recording.start();
            boundary(true);
        }

        void finish() throws java.io.IOException {
            if (recording == null) return;
            try (var active = recording) {
                active.stop();
                active.dump(java.nio.file.Path.of(phase + ".jfr"));
            }
            recording = null;
        }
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
    protected boolean entityTicking(int x, int z) { return false; }

    // Measure real FULL transitions inside the entire footprint of level-31 tickets.
    protected final int requestOrder() {
        return ++sequence;
    }

    private static int slot(int x, int z) {
        int dx = x - x(-1, 0) + 2;
        int dz = z - z(0) + 2;
        if (dx < 0 || dx / 32 > ROUNDS || dx % 32 >= WIDTH || dz < 0 || dz >= WIDTH) return -1;
        return dx / 32 * FOOTPRINT + dz * WIDTH + dx % 32;
    }

    protected final void onUnload(int x, int z) {
        int key = slot(x, z);
        if (key >= 0) lastUnload[key] = ++sequence;
    }

    protected final String nonresident(int x, int z, int request, boolean worldLoaded) {
        int key = slot(x, z);
        return "not loaded worldLoaded=" + worldLoaded + " order(request,load,unload,callback)="
                + request + "," + lastLoad[key] + "," + lastUnload[key] + "," + ++sequence;
    }

    // Exclude the initial spawn area and the post-batch hot-cache tests.
    protected final void onLoad(int x, int z, boolean fresh) {
        int key = slot(x, z);
        if (round >= ROUNDS || key < 0) return;
        ++fullLoads;
        if (fresh) ++freshLoads;
        int previous = lastLoad[key];
        lastLoad[key] = ++sequence;
        if (previous != 0) {
            ++repeatedLoads;
            return;
        }
        int localX = key % WIDTH, localZ = z - z(0) + 2;
        int group = key / FOOTPRINT;
        int ring = Math.max(0, 2 - Math.min(Math.min(localX, WIDTH - 1 - localX), Math.min(localZ, WIDTH - 1 - localZ)));
        if (group > 0) ++fullByRing[ring];
        if (ring == 0 && (group > 0 || (localZ - 2) * SIDE + localX - 2 < 25)) ++targetLoads;
        if (++perBatch[group] == FOOTPRINT) fullAt[group] = System.nanoTime();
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
        if (support && (targetLoads != COUNT * ROUNDS + 25 || (reading && freshLoads != 0))) {
            throw new AssertionError("Expected distinct targets, got " + targetLoads + ", " + freshLoads + " fresh");
        }
        if (resident && fullByRing[0] + fullByRing[1] + fullByRing[2] != ROUNDS * FOOTPRINT) {
            throw new AssertionError("Ticket footprint not fully loaded");
        }
        done = true;
        report("done phase=%s errors=%d full_loads=%d new_loads=%d prepared=%d targets=%d core=%d ring1=%d ring2=%d repeated=%d",
                phase, failures, fullLoads, freshLoads, preparing, targetLoads, fullByRing[0], fullByRing[1], fullByRing[2], repeatedLoads);
        shutdown();
    }

    private static int x(int round, int i) { return 251 + 32 * round + i % SIDE; }
    private static int z(int i) { return 251 + i / SIDE; }

    // Each marker has a distinct position within its chunk across all groups.
    // Keep every column at least four blocks away from a chunk edge.
    protected static int markerX(int x) { return 4 + ((x - 219) & 7); }
    protected static int markerZ(int z) { return 4 + ((z - 251) & 7); }
    protected static int markerY(int x, int z) {
        return 224 + ((x - 219) >> 5) * 4 + ((x - 219) & 8) / 4 + ((z - 251) & 8) / 8;
    }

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

    private long[] workerIds;

    // Discover the pool once, during warmup, outside a timed interval. Its
    // threads are stable for the duration of a tuning JVM.
    private long[] findWorkers() {
        var info = THREADS.getThreadInfo(THREADS.getAllThreadIds(), 0);
        long[] ids = Arrays.stream(info).filter(t -> t != null && t.getThreadName().startsWith("Moonrise Common Worker #"))
                .mapToLong(java.lang.management.ThreadInfo::getThreadId).sorted().toArray();
        if (ids.length == 0) throw new AssertionError("Missing Moonrise worker pool");
        return ids;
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
        long firstTick = -1, callbacks, releasedTick = -1, releaseEnd, releaseCpu, releaseMain;
        int loadedAtCallbacks;
        long[] workersStart, workersEnd;
        final long[] releaseAt = holdTicks > 0 ? new long[unique] : null;
        int acquired, outstanding, removed;
        volatile long finish;

        void submit() {
            if (Boolean.getBoolean("bench.workerCpu")) {
                if (workerIds == null) workerIds = findWorkers();
                workersStart = THREADS.getThreadCpuTime(workerIds);
            }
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
                    if (firstTick < 0) firstTick = tick;
                    if (releaseAt != null && valid) {
                        if (Thread.currentThread().threadId() != serverThread) throw new AssertionError("Off-thread plugin ticket");
                        releaseAt[index] = tick + holdTicks;
                        ++acquired;
                        ++outstanding;
                    }
                    latency[index] = time - start;
                    submitted[index] = time - sent;
                }
                if (!valid) errors.incrementAndGet();
                if (left.decrementAndGet() == 0) {
                    callbacks = System.nanoTime();
                    loadedAtCallbacks = perBatch[round + 1];
                    measure(callbacks);
                }
            });
        }

        void measure(long end) {
            cpuUsed = CPU.getProcessCpuTime() - cpuStart;
            mainUsed = THREADS.getThreadCpuTime(serverThread) - mainStart;
            allocated = THREADS.getThreadAllocatedBytes(serverThread) - allocatedStart;
            if (workersStart != null) workersEnd = THREADS.getThreadCpuTime(workerIds);
            finish = end;
        }

        // A ticket's lifetime starts at its own successful callback. Waiting
        // for the last callback first would favour slower implementations.
        void releaseDue() {
            if (outstanding == 0) return;
            for (int i = 0; i < unique; ++i) {
                long deadline = releaseAt[i];
                if (deadline == 0 || deadline > tick) continue;
                int x = x(round, i), z = z(i);
                if (deadline != tick || !loaded(x, z) || !marker(x, z, false) || !release(x, z)) {
                    throw new AssertionError("Invalid timed release at " + x + "," + z + " tick=" + tick + " due=" + deadline);
                }
                releaseAt[i] = 0;
                --outstanding;
                ++removed;
            }
        }

        boolean ready() {
            if (releaseAt != null) return outstanding == 0;
            if (!resident || round < 0 || errors.get() != 0) return true;
            if (System.nanoTime() - callbacks > 60_000_000_000L) {
                throw new AssertionError("Ticket footprint timed out at " + perBatch[round + 1] + "/" + FOOTPRINT);
            }
            if (perBatch[round + 1] != FOOTPRINT) return false;
            for (int j = 0; j < FOOTPRINT; ++j) {
                if (!loaded(x(round, 0) + j % WIDTH - 2, z(0) + j / WIDTH - 2)) return false;
            }
            for (int i = 0; i < unique; ++i) {
                if (!entityTicking(x(round, i), z(i))) return false;
            }
            // Only the resident phase includes the tick-boundary simulation check.
            measure(System.nanoTime());
            return true;
        }

        // A fixed observation interval is comparable across implementations. It does
        // not assert that a server's internal queues have become empty.
        void afterRelease() {
            if (round < 0) return;
            long now = System.nanoTime();
            long process = CPU.getProcessCpuTime();
            long main = THREADS.getThreadCpuTime(serverThread);
            report("settle phase=%s round=%d removed_ms=%.3f removed_cpu_ms=%.3f removed_main_ms=%.3f observed_ms=%.3f observed_cpu_ms=%.3f observed_main_ms=%.3f observed_full=%d ticks=%d hold_ticks=%d timed_releases=%d",
                    phase, round, ms(releaseEnd - start), ms(releaseCpu - cpuStart), ms(releaseMain - mainStart),
                    ms(now - start), ms(process - cpuStart), ms(main - mainStart), perBatch[round + 1], tick - releasedTick, holdTicks, removed);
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
            if (releaseAt != null) {
                releaseErrors = acquired - removed;
                if (acquired != unique && callbackErrors == 0) throw new AssertionError("Missing ticket callbacks");
            } else if (!direct) {
                for (int i = 0; i < unique; ++i) {
                    int x = x(round, i), z = z(i);
                    if (!loaded(x, z)) ++absent;
                    else if (!marker(x, z, write)) ++missing;
                }
            }
            long releasedAt = System.nanoTime();
            int beforeRelease = perBatch[round + 1];
            if (releaseAt == null) {
                for (int i = 0; i < unique; ++i) if (!release(x(round, i), z(i))) ++releaseErrors;
            }
            releasedTick = tick;
            releaseEnd = System.nanoTime();
            releaseCpu = CPU.getProcessCpuTime();
            releaseMain = THREADS.getThreadCpuTime(serverThread);
            int bad = callbackErrors + absent + missing + releaseErrors;
            if (bad != 0) report("validation phase=%s round=%d callback=%d absent=%d marker=%d release=%d",
                    phase, round, callbackErrors, absent, missing, releaseErrors);
            failures += bad;
            if (round < 0) {
                report("warmup errors=%d", bad);
                return;
            }
            if (workersEnd != null) {
                StringBuilder row = new StringBuilder("workers phase=").append(phase).append(" round=").append(round);
                long totalCpu = 0;
                for (int i = 0; i < workerIds.length; ++i) {
                    if (workersStart[i] < 0 || workersEnd[i] < workersStart[i]) throw new AssertionError("Worker disappeared");
                    long delta = workersEnd[i] - workersStart[i];
                    row.append(" cpu_ns_").append(i).append('=').append(delta);
                    totalCpu += delta;
                }
                report("%s count=%d cpu_ms=%.3f utilization=%.5f", row, workerIds.length, ms(totalCpu),
                        (double)totalCpu / workerIds.length / (finish - start));
            }
            report("coverage phase=%s round=%d first_tick=%d release_tick=%d callbacks_ms=%.3f footprint_ms=%.3f before_release=%d at_callbacks=%d release_ms=%.3f tail_ms=%.3f",
                    phase, round, firstTick, tick, ms(callbacks - start),
                    fullAt[round + 1] == 0 ? -1 : ms(fullAt[round + 1] - start), beforeRelease, loadedAtCallbacks,
                    ms(releasedAt - start), ms(releasedAt - callbacks));
            Arrays.sort(latency);
            Arrays.sort(submitted);
            Arrays.sort(duplicate);
            Arrays.sort(ticks, 0, tickSamples);
            // Work bound for this observed CPU cost and the current vCPU allotment.
            // It is local to this workload. GC and JVM compilation are included.
            double lowerBound = Math.max(mainUsed, cpuUsed / CPU_BUDGET);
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
        ++tick;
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
                    if (round == 0) profile.start();
                    tickSamples = 0;
                    batch = new Batch();
                    batch.submit();
                } else if (batch.releasedTick >= 0) {
                    if (tick - batch.releasedTick < 12 || now - batch.releaseEnd < 600_000_000L) return;
                    batch.afterRelease();
                    batch = null;
                    ++round;
                    if (round == ROUNDS) {
                        profile.finish();
                        pinTargets(true);
                        remainingWait = 130;
                    }
                } else {
                    if (holdTicks > 0) batch.releaseDue();
                    if (batch.finish != 0 && batch.ready()) batch.validate();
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
