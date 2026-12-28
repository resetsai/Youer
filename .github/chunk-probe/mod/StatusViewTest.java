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
    private static boolean cancelled;

    // This notification runs inside both region locks, before the queued work is submitted.
    static void changed(ChunkTicketLevelUpdatedEvent event) {
        if (event.getLevel() == testing && event.getChunkPos() == TARGET.toLong() && event.getNewTicketLevel() == 33) {
            var holder = event.getChunkHolder();
            subscribed = holder.getFullChunkFuture();
            cancelled = holder.getFullChunkFuture().cancel(false);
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

    static void verify(ServerLevel level) {
        var manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        var priority = level.getChunkSource().chunkMap.getChunkQueueLevel(TARGET.toLong());
        testing = level;
        try {
            var holder = add(manager, TARGET, 34);
            unloaded(holder.getFullChunkFuture());
            if (add(manager, TARGET, 33) != holder || !cancelled || subscribed == null || subscribed.isDone()) {
                throw new AssertionError("No pending ticket callback");
            }
            var retired = subscribed;
            subscribed = null;
            cancelled = false;
            remove(manager, 33);
            unloaded(holder.getFullChunkFuture());
            if (add(manager, TARGET, 33) != holder || !cancelled || subscribed == null) {
                throw new AssertionError("Missing second ticket generation");
            }
            var worker = CompletableFuture.supplyAsync(holder::getFullChunkFuture).orTimeout(5, TimeUnit.SECONDS).join();
            if (await(retired) != null) throw new AssertionError("Old observer survived ticket withdrawal");
            var live = await(subscribed);
            if (live == null || await(worker) != live || priority.getAsInt() != 33
                    || holder.getFullChunkFuture().getNow(null).orElse(null) != live) {
                throw new AssertionError("Missing FULL owner");
            }
            unloaded(holder.getTickingChunkFuture());
            unloaded(holder.getEntityTickingChunkFuture());
            if (add(manager, TARGET, 32) != holder || await(holder.getTickingChunkFuture()) != live) {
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
            testing = null;
            subscribed = null;
        }
    }

    static void closing(ServerLevel level, Consumer<String> mark) {
        var manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        var holder = add(manager, new ChunkPos(-1322, 1219), 33);
        var pending = holder.getFullChunkFuture();
        if (pending.isDone()) throw new AssertionError("Closing observer was not pending");
        pending.whenComplete((result, error) -> mark.accept(error == null && !result.isSuccess()
                && level.getServer().isSameThread() ? "CLOSED_STATUS" : "FAIL closing observer"));
    }
}
