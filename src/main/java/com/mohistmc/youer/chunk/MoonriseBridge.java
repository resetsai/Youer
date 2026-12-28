package com.mohistmc.youer.chunk;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** One lifetime per chunk source. The scheduler owns generation, coalescing, priorities and I/O. */
public final class MoonriseBridge {
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    // Futures may outlive their world. Hold only its closing flag after a request is detached.
    private static final class Lifetime {
        volatile boolean closed;
    }

    private final Lifetime lifetime = new Lifetime();
    // Main-thread edits cannot race world close. Worker edits drain their
    // short admission sections before the scheduler is halted.
    private final java.util.concurrent.locks.ReentrantReadWriteLock lightAdmissions =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    public boolean enterLightUpdate() {
        if (lifetime.closed) return false;
        lightAdmissions.readLock().lock();
        if (!lifetime.closed) return true;
        lightAdmissions.readLock().unlock();
        return false;
    }

    public void exitLightUpdate() {
        lightAdmissions.readLock().unlock();
    }
    private volatile ChunkRelighter relighting;
    private ChunkRelighter lastRepair;

    // Admission may originate from a mod worker. Never call out under the
    // monitor. All tickets and publication are owned by the server thread.
    synchronized boolean enqueueRepair(ChunkRelighter job) {
        if (lifetime.closed) throw closedError();
        boolean start = lastRepair == null;
        if (start) relighting = job;
        else lastRepair.nextJob = job;
        lastRepair = job;
        return start;
    }

    synchronized ChunkRelighter removeRepair(ChunkRelighter job) {
        if (relighting != job) throw new IllegalStateException("Out-of-order light repair");
        relighting = job.nextJob;
        job.nextJob = null;
        if (relighting == null) lastRepair = null;
        return lifetime.closed ? null : relighting;
    }

    public boolean hasRepairs() {
        return relighting != null;
    }

    public CompletableFuture<Void> waitForRepair(int x, int z) {
        return waitForRepair(x, z, false);
    }

    public ChunkRelighter.LightWaiter waitForRepair(int x, int z, boolean pendingUpdate) {
        if (relighting == null) return null;
        long key = ChunkPos.asLong(x, z);
        synchronized (this) {
            ChunkRelighter last = null;
            for (var job = relighting; job != null; job = job.nextJob) {
                if (job.includes(key)) last = job;
            }
            return last == null ? null : last.waitForCompletion(pendingUpdate);
        }
    }

    /** Workers have stopped touching the current lighting group. Its tickets can now leave. */
    public void finishLightingShutdown() {
        for (;;) {
            ChunkRelighter job;
            synchronized (this) { job = relighting; }
            if (job == null) return;
            job.close();
        }
    }

    public static <T> CompletableFuture<T> future() {
        return new ManagedFuture<>();
    }

    /** Even a cache hit may be composed with another load that needs the tick thread. */
    public static <T> CompletableFuture<T> completed(T value) {
        ManagedFuture<T> result = new ManagedFuture<>();
        result.complete(value);
        return result;
    }

    public <T> CompletableFuture<T> track() {
        if (lifetime.closed) return CompletableFuture.failedFuture(closedError());
        return track(new ManagedFuture<>(this));
    }

    <T> CompletableFuture<T> track(CompletableFuture<T> request) {
        pending.add(request);
        request.whenComplete((ignored, error) -> pending.remove(request));
        if (lifetime.closed) request.completeExceptionally(closedError());
        return request;
    }

    private static RejectedExecutionException closedError() {
        return new RejectedExecutionException("Chunk source has closed");
    }

    public boolean isClosed() {
        return lifetime.closed;
    }

    public void close() {
        synchronized (open) {
            lifetime.closed = true;
            java.util.Arrays.fill(open, null);
        }
        // No new worker can enter after closed becomes visible.
        lightAdmissions.writeLock().lock();
        lightAdmissions.writeLock().unlock();
        // Never invoke plugin code while holding the batch monitor.
        for (CompletableFuture<?> request : pending) {
            request.completeExceptionally(closedError());
            if (request instanceof Request<?> scheduled) scheduled.release();
        }
    }

    // Each batch represents one status and priority. The bounded queue is only used on a
    // cache miss. Moonrise coalesces generation and reads at the holder itself.
    private final Batch[] open = new Batch[4];

    // Initial admission stays NORMAL. Give at most two batches of explicit FULL
    // destinations a head start on the incidental work around plugin tickets.
    // Once exhausted, finish this group before promoting more requests. Only
    // the server thread grants and returns the slots, including on cancellation.
    private static final int PRIORITY_BURST = 128;
    private int remainingPromotions = PRIORITY_BURST, activePromotions;

    public CompletableFuture<org.bukkit.Chunk> request(ChunkTaskScheduler scheduler, int x, int z,
                                                        boolean generate, boolean urgent) {
        return submit(new Request<org.bukkit.Chunk>(scheduler, x, z, urgent ? Priority.HIGHER : Priority.HIGH) {
            @Override void inspected(ChunkAccess access) {
                if (access == null) {
                    completeExceptionally(new IllegalStateException("Chunk inspection cancelled"));
                } else if (access.getPersistedStatus().isOrAfter(ChunkStatus.FULL)) {
                    enqueue(this, ChunkStatus.FULL);
                } else {
                    complete(null);
                }
            }

            @Override void resolveVisible() {
                // A ChunkLoadEvent listener can wait for the request that triggered it.
                // The holder is already visible to the synchronous API at that point.
                LevelChunk chunk = scheduler.world.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                if (chunk != null) loaded(chunk);
            }

            @Override void loaded(LevelChunk chunk) {
                scheduler.world.getChunkSource().addRegionTicket(TicketType.PLUGIN, chunk.getPos(), 0, net.minecraft.util.Unit.INSTANCE);
                complete(chunk.youer$getBukkitChunk());
            }
        }, generate ? ChunkStatus.FULL : ChunkStatus.EMPTY);
    }

    /** Return true if an existing FULL chunk was skipped. No Bukkit handles or grace tickets. */
    public CompletableFuture<Boolean> preGenerate(ChunkTaskScheduler scheduler, int x, int z,
                                                   java.util.function.BooleanSupplier stopped) {
        return submit(new Request<Boolean>(scheduler, x, z, Priority.NORMAL) {
            @Override void inspected(ChunkAccess access) {
                if (stopped.getAsBoolean()) cancel(false);
                else if (access == null) completeExceptionally(new IllegalStateException("Chunk inspection cancelled"));
                else if (access.getPersistedStatus().isOrAfter(ChunkStatus.FULL)) complete(true);
                else enqueue(this, ChunkStatus.FULL);
            }

            @Override void loaded(LevelChunk chunk) { complete(false); }
        }, ChunkStatus.EMPTY);
    }

    private <T> CompletableFuture<T> submit(Request<T> request, ChunkStatus initial) {
        var scheduler = request.scheduler;
        pending.add(request);
        request.whenComplete((chunk, error) -> {
            if (scheduler.world.getServer().isSameThread()) request.release();
            else if (!scheduler.hasShutdown()) request.queue(request::release);
            else pending.remove(request);
        });
        enqueue(request, initial);
        return request;
    }

    private void enqueue(Request<?> request, ChunkStatus status) {
        int index = (request.priority == Priority.HIGHER ? 2 : 0) | (status == ChunkStatus.EMPTY ? 1 : 0);
        try {
            synchronized (open) {
                if (request.stopped()) throw closedError();
                if (request.isDone()) return;
                Batch batch = open[index];
                if (batch == null) {
                    batch = new Batch(index, status);
                    request.queue(batch);
                    open[index] = batch;
                }
                batch.requests[batch.size++] = request;
                if (batch.size == batch.requests.length) open[index] = null;
            }
        } catch (RuntimeException failure) {
            request.completeExceptionally(failure);
        }
    }

    private final class Batch implements Runnable {
        final Request<?>[] requests = new Request<?>[64];
        final int index;
        final ChunkStatus status;
        int size;

        Batch(int index, ChunkStatus status) {
            this.index = index;
            this.status = status;
        }

        @Override public void run() {
            synchronized (open) {
                if (open[index] == this) open[index] = null;
            }
            var first = requests[0];
            try {
                if (first.stopped()) throw closedError();
                boolean any = false;
                for (int i = 0; i < size; ++i) {
                    Request<?> request = requests[i];
                    try {
                        any |= request.hold(status);
                    } catch (RuntimeException failure) {
                        request.completeExceptionally(failure);
                    }
                }
                if (!any) return;
                // Queue the continuation before propagation. Reentrant main-thread loads
                // can pump it after the holder transitions have been published.
                first.queue(this::submit);
                first.scheduler.chunkHolderManager.processTicketUpdates();
            } catch (RuntimeException failure) {
                for (int i = 0; i < size; ++i) requests[i].completeExceptionally(failure);
            }
        }

        private void submit() {
            for (int i = 0; i < size; ++i) {
                Request<?> request = requests[i];
                if (request.isDone()) continue;
                try {
                    if (request.stopped()) throw closedError();
                    Priority taskPriority = request.taskPriority(status);
                    request.scheduler.scheduleChunkLoad(request.x, request.z, status, false, taskPriority, request);
                } catch (RuntimeException failure) {
                    request.completeExceptionally(failure);
                }
            }
        }
    }

    private abstract class Request<T> extends ManagedFuture<T> implements Consumer<ChunkAccess> {
        final ChunkTaskScheduler scheduler;
        final int x, z;
        final Priority priority;
        final Long id = ChunkTaskScheduler.getNextChunkLoadId();
        private int held = -1;
        private boolean promoted;

        Request(ChunkTaskScheduler scheduler, int x, int z, Priority priority) {
            super(MoonriseBridge.this);
            this.scheduler = scheduler;
            this.x = x;
            this.z = z;
            this.priority = priority;
        }

        boolean stopped() {
            return isClosed() || scheduler.hasShutdown() || scheduler.world.getServer().hasStopped()
                    || ((ChunkSystemServerLevel)(Object)scheduler.world).moonrise$isMarkedClosing();
        }

        void queue(Runnable task) {
            scheduler.scheduleChunkTask(x, z, task, priority == Priority.HIGH ? Priority.NORMAL : priority);
        }

        Priority taskPriority(ChunkStatus target) {
            if (priority != Priority.HIGH) return priority;
            if (target != ChunkStatus.FULL || remainingPromotions == 0) return Priority.NORMAL;
            --remainingPromotions;
            ++activePromotions;
            promoted = true;
            return Priority.HIGH;
        }

        // Only the server thread mutates the held ticket, including cancellation cleanup.
        boolean hold(ChunkStatus target) {
            if (isDone()) return false;
            var manager = scheduler.chunkHolderManager;
            int radius = ChunkTaskScheduler.getAccessRadius(target);
            if (manager.ticketLockArea.isHeldByCurrentThread(x, z, radius)
                    || scheduler.schedulingLockArea.isHeldByCurrentThread(x, z, radius)) {
                throw new IllegalStateException("Recursive chunk load at " + x + ", " + z);
            }
            int next = ChunkTaskScheduler.getTicketLevel(target);
            var type = ChunkTaskScheduler.CHUNK_LOAD;
            long key = ChunkPos.asLong(x, z);
            boolean added = held < 0 ? manager.addTicketAtLevel(type, key, next, id)
                    : manager.addIfRemovedTicket(key, type, next, id, type, held, id);
            if (!added) throw new IllegalStateException("Lost chunk ticket at " + x + ", " + z);
            held = next;
            return true;
        }

        void release() {
            pending.remove(this);
            if (promoted) {
                promoted = false;
                if (--activePromotions == 0) remainingPromotions = PRIORITY_BURST;
            }
            if (held < 0) return;
            scheduler.chunkHolderManager.removeTicketAtLevel(ChunkTaskScheduler.CHUNK_LOAD, x, z, held, id);
            held = -1;
        }

        @Override public void accept(ChunkAccess access) {
            if (isDone()) return;
            try {
                // A user callback may wait for a sibling request on the same holder.
                // Let Moonrise publish all callbacks before invoking plugin continuations.
                if (promoted) scheduler.scheduleChunkTask(x, z, () -> finish(access), Priority.HIGH);
                else queue(() -> finish(access));
            } catch (RuntimeException failure) {
                completeExceptionally(failure);
            }
        }

        abstract void inspected(ChunkAccess access);
        abstract void loaded(LevelChunk chunk);

        private void finish(ChunkAccess access) {
            if (isDone()) return;
            try {
                if (stopped()) throw closedError();
                if (held == ChunkTaskScheduler.getTicketLevel(ChunkStatus.EMPTY)) {
                    inspected(access);
                } else if (access instanceof LevelChunk chunk) {
                    loaded(chunk);
                } else {
                    throw new IllegalStateException("Chunk did not reach FULL at " + x + ", " + z);
                }
            } catch (RuntimeException failure) {
                completeExceptionally(failure);
            }
        }

        void resolveVisible() {}
    }

    /** A mod can cancel its view without releasing another player's delivery gate. */
    public CompletableFuture<?> sendView(CompletableFuture<?> dependency) {
        if (dependency == null) return completed(null);
        var view = new SendView(this, dependency);
        return view.isDone() ? view : track(view);
    }

    private static final class SendView extends ManagedFuture<Object> {
        private final CompletableFuture<?> dependency;

        SendView(MoonriseBridge bridge, CompletableFuture<?> dependency) {
            super(bridge);
            this.dependency = dependency;
            dependency.whenComplete(this::publish);
        }

        private void publish(Object result, Throwable error) {
            if (error == null) complete(result);
            else completeExceptionally(error);
        }

        @Override void publishIfReady() {
            if (dependency.isDone()) dependency.whenComplete(this::publish);
        }
    }

    /** Status reads observe an existing ticket. Each caller may cancel independently. */
    public CompletableFuture<ChunkResult<LevelChunk>> statusView(CompletableFuture<LevelChunk> source) {
        return new StatusView(this, source);
    }

    private static final class StatusView extends ManagedFuture<ChunkResult<LevelChunk>> {
        private final CompletableFuture<LevelChunk> ready;

        StatusView(MoonriseBridge bridge, CompletableFuture<LevelChunk> ready) {
            super(bridge);
            this.ready = ready;
            ready.whenComplete(this::publish);
        }

        private void publish(LevelChunk chunk, Throwable error) {
            if (error != null && !(error instanceof RejectedExecutionException)) {
                completeExceptionally(error);
            } else {
                complete(chunk == null ? ChunkHolder.UNLOADED_LEVEL_CHUNK : ChunkResult.of(chunk));
            }
        }

        @Override void publishIfReady() {
            // A sibling callback can wait for us before CompletableFuture reaches
            // this view in its completion stack. Read the shared result directly.
            if (ready.isDone()) {
                ready.whenComplete(this::publish);
            } else if (sourceClosed()) {
                complete(ChunkHolder.UNLOADED_LEVEL_CHUNK);
            } else if (ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager.isProcessingTicketUpdates()) {
                throw new IllegalStateException("Cannot wait for a chunk status inside a ticket update");
            }
        }
    }

    /** Pump only when a caller explicitly waits on the server thread. Derived stages must
     * not keep an otherwise released world alive. Off-thread waiting stays with the JDK. */
    static class ManagedFuture<T> extends CompletableFuture<T> {
        private final Lifetime source;
        private volatile java.lang.ref.WeakReference<ManagedFuture<?>> root;

        ManagedFuture() { this.source = null; }
        ManagedFuture(MoonriseBridge bridge) { this.source = bridge.lifetime; }

        @Override public <V> CompletableFuture<V> newIncompleteFuture() {
            ManagedFuture<V> child = new ManagedFuture<>();
            if (root == null && source != null) root = new java.lang.ref.WeakReference<>(this);
            child.root = root;
            return child;
        }

        final boolean sourceClosed() { return source != null && source.closed; }

        void publishIfReady() {}

        private void pump(boolean interruptible, boolean timed, long deadline) {
            if (isDone()) return;
            ManagedFuture<?> origin = root == null ? this : root.get();
            if (origin != null && !origin.isDone()) origin.publishIfReady();
            if (isDone()) return;
            var server = net.minecraft.server.MinecraftServer.getServer();
            if (server == null || !server.isSameThread()) return;

            // Close invokes callbacks synchronously. A callback can join a sibling
            // before close reaches it. Resolve only the abandoned source, leaving
            // dependent stages free to recover on a different live world.
            if (origin != null && origin.sourceClosed() && !origin.isDone()) {
                origin.completeExceptionally(closedError());
            }
            if (origin instanceof Request<?> request && !request.isDone()) {
                ChunkTaskScheduler.pushChunkWait(request.scheduler.world, request.x, request.z);
                try {
                    if (!request.stopped()) request.resolveVisible();
                    request.scheduler.world.getChunkSource().mainThreadProcessor.managedBlock(() ->
                            isDone() || request.isDone() || request.stopped() || (timed && System.nanoTime() - deadline >= 0)
                                    || (interruptible && Thread.currentThread().isInterrupted()));
                    if (!isDone() && !request.isDone() && request.stopped()) request.completeExceptionally(closedError());
                } finally {
                    ChunkTaskScheduler.popChunkWait();
                }
            }

            // A composed stage can depend on an entirely different world, including
            // after its original world was released. Pump live chunk sources only.
            if (!isDone()) {
                server.youer$awaitChunks(() -> isDone() || server.hasStopped()
                        || (timed && System.nanoTime() - deadline >= 0)
                        || (interruptible && Thread.currentThread().isInterrupted()));
                if (!isDone() && server.hasStopped()) completeExceptionally(closedError());
            }
        }

        @Override public T join() {
            pump(false, false, 0);
            return super.join();
        }

        @Override public T get() throws InterruptedException, java.util.concurrent.ExecutionException {
            if (!isDone() && Thread.interrupted()) throw new InterruptedException();
            pump(true, false, 0);
            return super.get();
        }

        @Override public T get(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException,
                java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
            if (timeout <= 0 || isDone()) return super.get(timeout, unit);
            if (Thread.interrupted()) throw new InterruptedException();
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            pump(true, true, deadline);
            return super.get(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    public static ChunkEntitySlices entities(ChunkSystemServerLevel level, int x, int z) {
        var slices = level.moonrise$getEntityLookup().getChunk(x, z);
        return slices != null && !slices.isTransient() ? slices : null;
    }

    public static List<Entity> loadedEntities(ServerLevel world, ChunkPos pos) {
        var slices = entities((ChunkSystemServerLevel)(Object)world, pos.x, pos.z);
        return slices == null ? List.of() : slices.getAllEntities();
    }

    public static void onEntities(LevelChunk chunk, boolean load) {
        var level = (ServerLevel)chunk.getLevel();
        ChunkPos pos = chunk.getPos();
        var slices = entities((ChunkSystemServerLevel)(Object)level, pos.x, pos.z);
        if (slices == null) return;
        if (load) {
            if (org.bukkit.event.world.EntitiesLoadEvent.getHandlerList().getRegisteredListeners().length != 0) {
                org.bukkit.craftbukkit.event.CraftEventFactory.callEntitiesLoadEvent(level, pos, slices.getAllEntities());
            }
        } else if (org.bukkit.event.world.EntitiesUnloadEvent.getHandlerList().getRegisteredListeners().length != 0) {
            org.bukkit.craftbukkit.event.CraftEventFactory.callEntitiesUnloadEvent(level, pos,
                    slices.getAllEntities().stream().filter(Entity::shouldBeSaved).toList());
        }
    }

    /** Pin each result until all targets have completed and the caller has installed its own tickets. */
    public CompletableFuture<Void> loadBatch(ServerLevel level, ChunkSystemServerLevel moon,
                                             List<ChunkPos> targets, Priority priority, Consumer<ChunkAccess> callback) {
        CompletableFuture<Void> result = track();
        if (result.isDone()) return result;
        final var server = level.getServer();
        Runnable start = () -> {
            if (result.isDone()) return;
            final var scheduler = moon.moonrise$getChunkTaskScheduler();
            if (server.hasStopped() || scheduler == null || scheduler.hasShutdown() || moon.moonrise$isMarkedClosing()) {
                result.completeExceptionally(closedError());
                return;
            }
            final var manager = scheduler.chunkHolderManager;
            final Long id = ChunkTaskScheduler.getNextChunkLoadId();
            final int ticketLevel = ChunkTaskScheduler.getTicketLevel(ChunkStatus.FULL);
            final var held = new java.util.ArrayList<ChunkPos>(targets.size());
            final var loaded = new LevelChunk[targets.size()];
            final int[] remaining = {targets.size()};
            result.whenComplete((ignored, error) -> {
                Runnable release = () -> {
                    for (var pos : held) {
                        manager.removeTicketAtLevel(TicketType.FUTURE_AWAIT, pos, ticketLevel, id);
                    }
                };
                if (server.isSameThread()) release.run();
                else server.scheduleOnMain(release);
            });
            try {
                // Propagate the entire footprint once. A duplicate target shares its ticket
                // but still occupies a result slot and receives its own callback.
                final int radius = ChunkTaskScheduler.getAccessRadius(net.minecraft.server.level.FullChunkStatus.FULL);
                for (var pos : targets) {
                    if (result.isDone()) return;
                    if (manager.ticketLockArea.isHeldByCurrentThread(pos.x, pos.z, radius)
                            || scheduler.schedulingLockArea.isHeldByCurrentThread(pos.x, pos.z, radius)) {
                        throw new IllegalStateException("Cannot schedule recursive chunk loads at " + pos);
                    }
                    if (manager.addTicketAtLevel(TicketType.FUTURE_AWAIT, pos, ticketLevel, id)) held.add(pos);
                }
                manager.processTicketUpdates();
                for (int i = 0; i < targets.size() && !result.isDone(); ++i) {
                    final ChunkPos pos = targets.get(i);
                    final int index = i;
                    scheduler.scheduleChunkLoad(pos.x, pos.z, ChunkStatus.FULL, false, priority, access -> {
                        if (result.isDone()) return;
                        try {
                            if (!(access instanceof LevelChunk chunk)) {
                                throw new IllegalStateException("Chunk did not reach FULL at " + pos);
                            }
                            loaded[index] = chunk;
                            if (--remaining[0] == 0) {
                                // Leave the holder's consumer loop before entering arbitrary plugin code.
                                scheduler.scheduleChunkTask(pos.x, pos.z, () -> {
                                    try {
                                        for (var destination : loaded) {
                                            if (result.isDone()) return;
                                            callback.accept(destination);
                                        }
                                        result.complete(null);
                                    } catch (Throwable failure) {
                                        result.completeExceptionally(failure);
                                    }
                                }, priority);
                            }
                        } catch (Throwable failure) {
                            result.completeExceptionally(failure);
                        }
                    });
                }
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        };
        if (server.isSameThread()) start.run();
        else server.scheduleOnMain(start);
        return result;
    }
}
