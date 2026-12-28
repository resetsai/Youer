package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.event.level.ChunkTicketLevelUpdatedEvent;

final class StatusViewTest {
    private static final ChunkPos TARGET = new ChunkPos(1322, -1219);
    private static final TicketType<Integer> TYPE = TicketType.create("youer_probe_status", Integer::compare);
    private static ServerLevel testing;
    private static CompletableFuture<ChunkResult<LevelChunk>> subscribed;
    private static CompletableFuture<ChunkResult<LevelChunk>> duringLoad;
    private static boolean cancelled;
    private static boolean rejectedWait;

    // This notification runs inside both region locks, before the queued work is submitted.
    static void changed(ChunkTicketLevelUpdatedEvent event) {
        if (event.getLevel() == testing && event.getChunkPos() == TARGET.toLong() && event.getNewTicketLevel() == 33) {
            var holder = event.getChunkHolder();
            subscribed = holder.getFullChunkFuture();
            cancelled = holder.getFullChunkFuture().cancel(false);
            if (!subscribed.isDone()) {
                try {
                    subscribed.get(10, TimeUnit.MILLISECONDS);
                } catch (IllegalStateException expected) {
                    rejectedWait = true;
                } catch (Exception failure) {
                    throw new AssertionError("Reentrant ticket wait was not rejected", failure);
                }
            }
        }
    }

    private static ChunkHolder add(ChunkHolderManager manager, ChunkPos pos, int level) {
        if (!manager.addTicketAtLevel(TYPE, pos, level, level)) throw new AssertionError("Duplicate probe ticket");
        manager.processTicketUpdates();
        return manager.getChunkHolder(pos.x, pos.z).vanillaChunkHolder;
    }

    private static void remove(ChunkHolderManager manager, int level) {
        if (!manager.removeTicketAtLevel(TYPE, TARGET, level, level)) throw new AssertionError("Missing probe ticket");
        manager.flushDelayedRemoval(TARGET.x, TARGET.z);
        manager.processTicketUpdates();
    }

    private static LevelChunk await(CompletableFuture<ChunkResult<LevelChunk>> f) {
        return f.orTimeout(30, TimeUnit.SECONDS).join().orElse(null);
    }

    private static void unloaded(CompletableFuture<ChunkResult<LevelChunk>> f) {
        if (!f.isDone() || f.join().isSuccess()) throw new AssertionError("Status requested without a ticket");
    }

    private static CompletableFuture<ChunkResult<LevelChunk>> worker(ChunkHolder holder) {
        return CompletableFuture.supplyAsync(holder::getFullChunkFuture).orTimeout(5, TimeUnit.SECONDS).join();
    }

    private static CompletableFuture<ChunkResult<LevelChunk>> joinSibling(ChunkHolder holder) {
        var first = holder.getFullChunkFuture();
        return holder.getFullChunkFuture().thenApply(result -> {
            try {
                if (first.get(1, TimeUnit.SECONDS).orElse(null) != result.orElse(null)) {
                    throw new AssertionError("Sibling observers disagree");
                }
            } catch (Exception failure) {
                throw new AssertionError("Sibling wait during status publication", failure);
            }
            return result;
        });
    }

    static void verify(ServerLevel level) {
        var manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        var priority = level.getChunkSource().chunkMap.getChunkQueueLevel(TARGET.toLong());
        var listener = new org.bukkit.event.Listener() {};
        var plugins = org.bukkit.Bukkit.getPluginManager();
        plugins.registerEvent(org.bukkit.event.world.ChunkLoadEvent.class, listener, org.bukkit.event.EventPriority.NORMAL,
                (ignored, event) -> {
                    var chunk = ((org.bukkit.event.world.ChunkLoadEvent)event).getChunk();
                    if (chunk.getX() != TARGET.x || chunk.getZ() != TARGET.z || chunk.getWorld() != level.getWorld()) return;
                    var holder = manager.getChunkHolder(TARGET.x, TARGET.z).vanillaChunkHolder;
                    if (holder.getFullChunkFuture().getNow(null) == null) throw new AssertionError("Reentrant main-thread view");
                    var observed = worker(holder);
                    if (!observed.isDone()) duringLoad = observed;
                }, plugins.getPlugin("ChunkProbe"));
        testing = level;
        try {
            var holder = add(manager, TARGET, 34);
            var absent = holder.getFullChunkFuture();
            unloaded(absent);
            if (add(manager, TARGET, 33) != holder || !cancelled || !rejectedWait || subscribed == null || subscribed.isDone()) {
                throw new AssertionError("No pending ticket callback");
            }
            var retired = subscribed;
            var oldWorker = worker(holder);
            var oldPair = joinSibling(holder);
            subscribed = null;
            cancelled = false;
            remove(manager, 33);
            unloaded(holder.getFullChunkFuture());
            if (add(manager, TARGET, 33) != holder || !cancelled || subscribed == null) {
                throw new AssertionError("Missing second ticket generation");
            }
            var worker = worker(holder);
            var pair = joinSibling(holder);
            if (await(retired) != null || await(oldWorker) != null || await(oldPair) != null) {
                throw new AssertionError("Old observer survived ticket withdrawal");
            }
            var live = await(absent.thenCompose(result -> subscribed));
            if (duringLoad == null || await(duringLoad) != live || await(pair) != live) {
                throw new AssertionError("Status published before load callbacks completed");
            }
            if (live == null || await(worker) != live || priority.getAsInt() != 33
                    || holder.getFullChunkFuture().getNow(null).orElse(null) != live) {
                throw new AssertionError("Missing FULL owner");
            }
            unloaded(holder.getTickingChunkFuture());
            unloaded(holder.getEntityTickingChunkFuture());
            var ready = holder.getFullChunkFuture();
            if (add(manager, TARGET, 32) != holder
                    || await(ready.thenCompose(result -> holder.getTickingChunkFuture())) != live) {
                throw new AssertionError("Missing BLOCK_TICKING owner");
            }
            unloaded(holder.getEntityTickingChunkFuture());
            if (add(manager, TARGET, 31) != holder || await(holder.getEntityTickingChunkFuture()) != live) {
                throw new AssertionError("Missing ENTITY_TICKING owner");
            }
            var tickets = manager.youer$getTicketsCopy(TARGET.toLong());
            if (priority.getAsInt() != 31 || tickets == null || tickets.size() != 4
                    || tickets.stream().anyMatch(ticket -> ticket.getType() != TYPE)) {
                throw new AssertionError("Status observers changed tickets: " + tickets);
            }
            if (!CompletableFuture.supplyAsync(() -> holder.getEntityTickingChunkFuture().getNow(null).orElse(null) == live)
                    .orTimeout(5, TimeUnit.SECONDS).join()) throw new AssertionError("Worker missed ready owner");
            remove(manager, 31);
            unloaded(holder.getEntityTickingChunkFuture());
            remove(manager, 32);
            unloaded(holder.getTickingChunkFuture());
            remove(manager, 33);
            unloaded(holder.getFullChunkFuture());
            remove(manager, 34);
        } finally {
            org.bukkit.event.HandlerList.unregisterAll(listener);
            duringLoad = null;
            rejectedWait = false;
            testing = null;
            subscribed = null;
        }
    }

    static void closing(ServerLevel level, Consumer<String> mark) {
        var manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        var holder = add(manager, new ChunkPos(-1322, 1219), 33);
        var pending = joinSibling(holder);
        if (pending.isDone()) throw new AssertionError("Closing observer was not pending");
        pending.whenComplete((result, error) -> mark.accept(error == null && !result.isSuccess()
                && level.getServer().isSameThread() ? "CLOSED_STATUS" : "FAIL closing observer"));
    }
}
