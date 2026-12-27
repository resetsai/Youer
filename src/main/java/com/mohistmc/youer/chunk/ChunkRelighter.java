package com.mohistmc.youer.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

/** Bounded, main-thread-owned light repair for already loaded Bukkit chunks. */
public final class ChunkRelighter {
    public record Result(int chunks, int packets) {}

    private final ServerLevel level;
    private final ChunkTaskScheduler scheduler;
    private final boolean diagnostic;
    private final Long ticket = ChunkTaskScheduler.getNextChunkRelightId();
    private final CompletableFuture<Result> completion;
    private final Iterator<LinkedHashSet<ChunkPos>> groups;
    private final ArrayList<LevelChunk> held = new ArrayList<>(64);
    private int repaired;
    private int packets;

    private ChunkRelighter(ServerLevel level, Collection<ChunkPos> positions, boolean diagnostic) {
        this.level = level;
        this.scheduler = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler();
        this.diagnostic = diagnostic;
        var areas = new Long2ObjectLinkedOpenHashMap<LinkedHashSet<ChunkPos>>();
        for (ChunkPos pos : positions) {
            long key = ChunkPos.asLong(pos.x >> 3, pos.z >> 3);
            var group = areas.get(key);
            if (group == null) areas.put(key, group = new LinkedHashSet<>());
            group.add(pos);
        }
        groups = areas.values().iterator();
        completion = new CompletableFuture<>();
    }

    /** At most one group of 8x8 chunks is pinned per world. Complete after the last packet. */
    public static CompletableFuture<Result> run(ServerLevel level, Collection<ChunkPos> positions, boolean diagnostic) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Start light repair on the server thread");
        MoonriseBridge bridge = level.getChunkSource().youerRequests;
        if (bridge.isClosed()) return CompletableFuture.failedFuture(new RejectedExecutionException("World closing"));
        if (bridge.relighting != null) return CompletableFuture.failedFuture(new IllegalStateException("Light repair already active"));
        ChunkRelighter job = new ChunkRelighter(level, positions, diagnostic);
        bridge.relighting = job;
        CompletableFuture<Result> result = job.completion.whenComplete((ignored, failure) -> {
            try {
                job.release();
            } finally {
                bridge.relighting = null;
            }
        });
        job.next();
        // A caller can cancel or time out its view, never the internal cleanup.
        return result.copy();
    }

    void close() {
        completion.completeExceptionally(new RejectedExecutionException("World closing"));
    }

    private void next() {
        if (completion.isDone()) return;
        try {
            if (scheduler.hasShutdown() || level.getServer().hasStopped()
                    || ((ChunkSystemServerLevel)(Object)level).moonrise$isMarkedClosing()) {
                throw new RejectedExecutionException("World closing");
            }
            while (groups.hasNext()) {
                var group = groups.next();
                var source = level.getChunkSource();
                for (var it = group.iterator(); it.hasNext();) {
                    ChunkPos pos = it.next();
                    LevelChunk chunk = source.getChunkAtIfLoadedImmediately(pos.x, pos.z);
                    if (chunk == null || !chunk.isLightCorrect()) {
                        it.remove();
                        continue;
                    }
                    if (!scheduler.chunkHolderManager.addTicketAtLevel(ChunkTaskScheduler.CHUNK_RELIGHT,
                            pos, ChunkTaskScheduler.getTicketLevel(net.minecraft.world.level.chunk.status.ChunkStatus.FULL), ticket)) {
                        throw new IllegalStateException("Duplicate light repair ticket " + pos);
                    }
                    held.add(chunk);
                    // Never save a partial sky/block pair, even on failure or during shutdown.
                    chunk.youer$deferLightSave = true;
                    chunk.setUnsaved(true);
                }
                if (group.isEmpty()) continue;
                scheduler.chunkHolderManager.processTicketUpdates();
                if (completion.isDone()) return;
                ChunkPos first = group.iterator().next();
                // Starlight reads neighbours of neighbours. The 8x8 square plus this halo
                // fits a radius of six, leaving unrelated areas available to other workers.
                scheduler.radiusAwareScheduler.queueTask((first.x & ~7) + 4, (first.z & ~7) + 4, 6,
                        () -> relight(group));
                return;
            }
            completion.complete(new Result(repaired, packets));
        } catch (Throwable failure) {
            completion.completeExceptionally(failure);
        }
    }

    private void relight(LinkedHashSet<ChunkPos> group) {
        if (completion.isDone()) return;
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
                provider.starlight$getLightEngine().relightChunks(group, null, null);
            }
            level.getServer().scheduleOnMain(this::publish);
        } catch (Throwable failure) {
            level.getServer().scheduleOnMain(() -> completion.completeExceptionally(failure));
        }
    }

    private void publish() {
        if (completion.isDone() || level.getChunkSource().youerRequests.isClosed()) return;
        try {
            var engine = level.getChunkSource().getLightEngine();
            for (LevelChunk chunk : held) {
                ChunkPos pos = chunk.getPos();
                chunk.youer$deferLightSave = diagnostic;
                chunk.setUnsaved(true);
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
            completion.completeExceptionally(failure);
        }
    }

    private void release() {
        for (LevelChunk chunk : held) {
            scheduler.chunkHolderManager.removeTicketAtLevel(ChunkTaskScheduler.CHUNK_RELIGHT, chunk.getPos(),
                    ChunkTaskScheduler.getTicketLevel(net.minecraft.world.level.chunk.status.ChunkStatus.FULL), ticket);
        }
        held.clear();
    }
}
