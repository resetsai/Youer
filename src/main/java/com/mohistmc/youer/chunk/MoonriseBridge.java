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
    private volatile boolean closed;

    public <T> CompletableFuture<T> track() {
        if (closed) return CompletableFuture.failedFuture(closedError());
        CompletableFuture<T> request = new CompletableFuture<>();
        pending.add(request);
        request.whenComplete((ignored, error) -> pending.remove(request));
        if (closed) request.completeExceptionally(closedError());
        return request;
    }

    private static RejectedExecutionException closedError() {
        return new RejectedExecutionException("Chunk source has closed");
    }

    public void close() {
        closed = true;
        for (CompletableFuture<?> request : pending) request.completeExceptionally(closedError());
    }

    public static ChunkEntitySlices entities(ChunkSystemServerLevel level, int x, int z) {
        var slices = level.moonrise$getEntityLookup().getChunk(x, z);
        return slices != null && !slices.isTransient() ? slices : null;
    }

    public static List<Entity> loadedEntities(ServerLevel world, ChunkPos pos) {
        if ((Object)world instanceof ChunkSystemServerLevel level) {
            var slices = entities(level, pos.x, pos.z);
            return slices == null ? List.of() : slices.getAllEntities();
        }
        return world.entityManager.areEntitiesLoaded(pos.toLong())
                ? world.entityManager.getEntities(pos) : List.of();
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
                                for (var destination : loaded) callback.accept(destination);
                                result.complete(null);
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
