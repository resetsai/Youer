package com.mohistmc.youer.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** One bounded region at a time for both the command and Starlight API. */
public final class ChunkRelighter {
    public record Result(int chunks, int packets) {}
    private record Held(ChunkPos pos, ChunkAccess chunk, int ticketLevel) {}

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();
    private final ServerLevel level;
    private final ChunkTaskScheduler scheduler;
    private final MoonriseBridge bridge;
    private final boolean diagnostic;
    private final boolean allowProto;
    private final Long ticket = ChunkTaskScheduler.getNextChunkRelightId();
    private final CompletableFuture<Result> completion;
    // Populated only by explicit waiters while linked under the bridge monitor.
    private ArrayList<LightWaiter> waiters;
    private Publication publication;

    // A native callback may join a sibling handle while the server is still
    // notifying the first one. Publish the outcome before invoking any callback
    // so that such a join need not pump the next job in the same radius.
    private static final class Publication {
        Throwable failure;
        volatile boolean ready;
    }

    // A queued block update and an explicit repair can overlap. Keep both
    // outcomes on the same handle. An ordinary thenCombine stage would lose
    // publishIfReady and could pump the successor inside a sibling callback.
    public static final class LightWaiter extends MoonriseBridge.ManagedFuture<Void> {
        private final Publication publication;
        private Throwable updateFailure;
        private volatile boolean updateReady;

        private LightWaiter(MoonriseBridge bridge, Publication publication, boolean pendingUpdate) {
            super(bridge);
            this.publication = publication;
            this.updateReady = !pendingUpdate;
        }

        public void updateFinished(Throwable failure) {
            updateFailure = failure;
            updateReady = true;
            // Do not run dependent actions while the update owns the radius.
            if (publication.ready && !isDone()) CompletableFuture.runAsync(this::publishIfReady);
        }

        @Override void publishIfReady() {
            if (!publication.ready || !updateReady || isDone()) return;
            Throwable failure = updateFailure == null ? publication.failure : updateFailure;
            if (failure == null) complete(null);
            else completeExceptionally(failure);
        }
    }

    private final Iterator<LinkedHashSet<ChunkPos>> groups;
    private final LongOpenHashSet targets;
    private final ArrayList<Held> held = new ArrayList<>(64);
    private final Consumer<ChunkPos> callback;
    private final IntConsumer onComplete;
    private final ArrayList<ChunkPos> published;
    private final ChunkPos anchor;
    ChunkRelighter nextJob;
    private int repaired;
    private int packets;
    private volatile boolean finished;

    private ChunkRelighter(ServerLevel level, Collection<ChunkPos> positions, boolean diagnostic, boolean allowProto,
                           Consumer<ChunkPos> callback, IntConsumer onComplete) {
        this.level = level;
        this.scheduler = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler();
        this.bridge = level.getChunkSource().youerRequests;
        this.completion = new MoonriseBridge.ManagedFuture<>(this.bridge);
        this.diagnostic = diagnostic;
        this.allowProto = allowProto;
        this.callback = callback;
        this.onComplete = onComplete;
        this.published = callback == null ? null : new ArrayList<>();
        this.targets = new LongOpenHashSet(positions.size());
        var areas = new Long2ObjectLinkedOpenHashMap<LinkedHashSet<ChunkPos>>();
        ChunkPos first = null;
        for (ChunkPos pos : positions) {
            if (allowProto && ready(pos) == null) continue;
            if (!targets.add(pos.toLong())) continue;
            if (first == null) first = pos;
            long key = ChunkPos.asLong(pos.x >> 3, pos.z >> 3);
            var group = areas.get(key);
            if (group == null) areas.put(key, group = new LinkedHashSet<>());
            group.add(pos);
        }
        anchor = first == null ? new ChunkPos(0, 0) : first;
        groups = areas.values().iterator();
    }

    private ChunkAccess ready(ChunkPos pos) {
        if (!allowProto) return level.getChunkSource().getChunkAtIfLoadedImmediately(pos.x, pos.z);
        var holder = scheduler.chunkHolderManager.getChunkHolder(pos.x, pos.z);
        if (holder == null) return null;
        // Never promote the disk-only halo or a newly created EMPTY chunk.
        ChunkAccess chunk = holder.getChunkIfPresentUnchecked(ChunkStatus.LIGHT);
        return chunk instanceof ImposterProtoChunk imposter ? imposter.getWrapped() : chunk;
    }

    public static CompletableFuture<Result> run(ServerLevel level, Collection<ChunkPos> positions, boolean diagnostic) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Start light repair on the server thread");
        ChunkRelighter job = new ChunkRelighter(level, positions, diagnostic, false, null, null);
        try {
            if (job.bridge.enqueueRepair(job)) job.next();
        } catch (RejectedExecutionException closed) {
            return CompletableFuture.failedFuture(closed);
        }
        // A caller can cancel or time out its view, never the internal cleanup.
        return job.completion.copy();
    }

    /** Return the distinct ready positions accepted at submission. Chunks that
     * unload before their group starts are excluded from the final count. */
    public static int request(ServerLevel level, Collection<ChunkPos> positions, Consumer<ChunkPos> callback, IntConsumer done) {
        ChunkRelighter job = new ChunkRelighter(level, positions, false, true, callback, done);
        if (job.bridge.enqueueRepair(job)) {
            if (level.getServer().isSameThread()) job.next();
            else job.scheduleStart();
        }
        return job.targets.size();
    }

    boolean includes(long key) {
        return targets.contains(key);
    }

    LightWaiter waitForCompletion(boolean pendingUpdate) {
        if (publication == null) publication = new Publication();
        var waiter = new LightWaiter(bridge, publication, pendingUpdate);
        bridge.track(waiter);
        if (!waiter.isDone()) {
            if (waiters == null) waiters = new ArrayList<>(2);
            waiters.add(waiter);
        }
        return waiter;
    }

    private void publishWaiters(Throwable failure) {
        if (waiters == null) return;
        publication.failure = failure;
        publication.ready = true;
        // A command waiter may synchronously join the command result and vice
        // versa. Native callbacks must also see every finished sibling ready.
        for (int i = allowProto ? 1 : 0; i < waiters.size(); ++i) {
            var waiter = waiters.get(i);
            if (waiter.updateReady && !waiter.isDone()) CompletableFuture.runAsync(waiter::publishIfReady);
        }
        if (allowProto) {
            for (var waiter : waiters) waiter.publishIfReady();
        }
        waiters = null;
    }

    private void scheduleStart() {
        scheduler.scheduleChunkTask(anchor.x, anchor.z, this::next);
    }

    void close() {
        finish(new RejectedExecutionException("World closing"));
    }

    private void finish(Throwable failure) {
        if (finished) return;
        finished = true;
        try {
            release();
        } catch (Throwable problem) {
            if (failure == null) failure = problem;
            else failure.addSuppressed(problem);
        }

        // Detach and queue the successor before any user callback can wait
        // synchronously on another repair. Never run callbacks under a radius.
        var successor = bridge.removeRepair(this);
        if (successor != null) successor.scheduleStart();
        publishWaiters(failure);
        if (callback != null) {
            for (ChunkPos pos : published) {
                try {
                    callback.accept(pos);
                } catch (Throwable problem) {
                    LOGGER.error("Relight callback failed at {}", pos, problem);
                }
            }
        }
        if (onComplete != null) {
            try {
                onComplete.accept(repaired);
            } catch (Throwable problem) {
                LOGGER.error("Relight completion callback failed", problem);
            }
        }
        if (failure == null) completion.complete(new Result(repaired, packets));
        else {
            if (allowProto && !bridge.isClosed()) LOGGER.error("Starlight repair failed", failure);
            completion.completeExceptionally(failure);
        }
    }

    private void next() {
        if (finished) return;
        try {
            if (bridge.isClosed() || scheduler.hasShutdown() || level.getServer().hasStopped()
                    || ((ChunkSystemServerLevel)(Object)level).moonrise$isMarkedClosing()) {
                throw new RejectedExecutionException("World closing");
            }
            while (groups.hasNext()) {
                var group = groups.next();
                for (var it = group.iterator(); it.hasNext();) {
                    ChunkPos pos = it.next();
                    ChunkAccess chunk = ready(pos);
                    if (chunk == null || (diagnostic && !chunk.isLightCorrect())) {
                        it.remove();
                        continue;
                    }
                    boolean full = !allowProto || level.getChunkSource().getChunkAtIfLoadedImmediately(pos.x, pos.z) != null;
                    int ticketLevel = ChunkTaskScheduler.getTicketLevel(full ? ChunkStatus.FULL : ChunkStatus.LIGHT);
                    if (!scheduler.chunkHolderManager.addTicketAtLevel(ChunkTaskScheduler.CHUNK_RELIGHT,
                            pos, ticketLevel, ticket)) {
                        throw new IllegalStateException("Duplicate light repair ticket " + pos);
                    }
                    held.add(new Held(pos, chunk, ticketLevel));
                    // Never save a partial sky/block pair, even on failure or during shutdown.
                    chunk.youer$deferLightSave = true;
                    chunk.setUnsaved(true);
                }
                if (group.isEmpty()) continue;
                scheduler.chunkHolderManager.processTicketUpdates();
                if (finished) return;
                scheduleGroup(group);
                return;
            }
            finish(null);
        } catch (Throwable failure) {
            finish(failure);
        }
    }

    private void scheduleGroup(LinkedHashSet<ChunkPos> group) {
        ChunkPos first = group.iterator().next();
        // 8x8 plus the two-chunk halo fits inside radius six.
        scheduler.radiusAwareScheduler.queueTask((first.x & ~7) + 4, (first.z & ~7) + 4, 6, () -> relight(group));
    }

    private void relight(LinkedHashSet<ChunkPos> group) {
        if (finished) return;
        try {
            if (diagnostic) {
                for (var pos : group) {
                    var view = level.getChunkSource().getChunkForLighting(pos.x, pos.z);
                    if (!(view instanceof StarlightChunk data)) throw new IllegalStateException("Lost light chunk " + pos);
                    for (var layer : data.starlight$getBlockNibbles()) {
                        layer.setZero();
                        layer.updateVisible();
                    }
                    for (var layer : data.starlight$getSkyNibbles()) {
                        layer.setZero();
                        layer.updateVisible();
                    }
                }
            } else {
                var provider = (StarLightLightingProvider)(Object)level.getChunkSource().getLightEngine();
                provider.starlight$getLightEngine().relightChunks(group, null, null, false);
                // Overlapping light tasks can run as soon as we release this
                // radius, before the server thread delivers the repair. They
                // must see the completed pair or they can skip a new update.
                // Keep saves blocked until the main thread verifies ownership.
                for (Held entry : held) {
                    var pos = entry.pos();
                    var view = level.getChunkSource().getChunkForLighting(pos.x, pos.z);
                    if (view instanceof ImposterProtoChunk imposter) view = imposter.getWrapped();
                    if (view == entry.chunk()) entry.chunk().setLightCorrect(true);
                }
            }
            scheduler.scheduleChunkTask(anchor.x, anchor.z, () -> publish(group));
        } catch (Throwable failure) {
            scheduler.scheduleChunkTask(anchor.x, anchor.z, () -> finish(failure));
        }
    }

    private void publish(LinkedHashSet<ChunkPos> group) {
        if (finished || level.getChunkSource().youerRequests.isClosed()) return;
        try {
            boolean changed = false;
            for (int i = 0; i < held.size(); ++i) {
                Held entry = held.get(i);
                ChunkAccess current = ready(entry.pos());
                if (current == null) throw new IllegalStateException("Lost pinned light target " + entry.pos());
                if (current == entry.chunk() && (diagnostic || current.isLightCorrect())) continue;
                // Repeat on promotion between layers or invalidation after
                // releasing the radius. Never certify a different object here.
                current.youer$deferLightSave = true;
                current.setUnsaved(true);
                held.set(i, new Held(entry.pos(), current, entry.ticketLevel()));
                changed = true;
            }
            if (changed) {
                scheduleGroup(group);
                return;
            }

            var engine = level.getChunkSource().getLightEngine();
            for (Held entry : held) {
                ChunkPos pos = entry.pos();
                ChunkAccess chunk = entry.chunk();
                chunk.youer$deferLightSave = diagnostic;
                chunk.setUnsaved(true);
                if (published != null) published.add(pos);
                ++repaired;
                var holder = scheduler.chunkHolderManager.getChunkHolder(pos.x, pos.z);
                if (holder == null) throw new IllegalStateException("Missing pinned holder " + pos);
                var viewers = ((ChunkSystemChunkHolder)(Object)holder.vanillaChunkHolder).moonrise$getPlayers(false);
                if (viewers.isEmpty()) continue;
                var packet = new ClientboundLightUpdatePacket(pos, engine, null, null);
                for (var player : viewers) {
                    if (player.connection == null) continue;
                    player.connection.send(packet);
                    ++packets;
                }
            }
            release();
            next();
        } catch (Throwable failure) {
            finish(failure);
        }
    }

    private void release() {
        RuntimeException failure = null;
        while (!held.isEmpty()) {
            Held entry = held.removeLast();
            try {
                scheduler.chunkHolderManager.removeTicketAtLevel(ChunkTaskScheduler.CHUNK_RELIGHT, entry.pos(),
                        entry.ticketLevel(), ticket);
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
