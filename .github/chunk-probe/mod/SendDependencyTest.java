package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.event.level.ChunkWatchEvent;

/** Keep the login chunk back while a real client continues to receive its neighbours. */
final class SendDependencyTest {
    private static final ChunkPos LOGIN = new ChunkPos(31, 5);
    private final CompletableFuture<Void> first = new CompletableFuture<>();
    private final CompletableFuture<Void> second = new CompletableFuture<>();
    private final CompletableFuture<Void> watch = new CompletableFuture<>();
    private final CompletableFuture<Void> update = new CompletableFuture<>();
    private ServerLevel level;
    private ServerPlayer player;
    private ChunkHolder holder;
    private CompletableFuture<?> both;
    private boolean neighbour;
    private int stage;
    private int ticks;

    static ChunkHolder holder(ServerLevel level, ChunkPos pos) {
        return ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler()
                .chunkHolderManager.getChunkHolder(pos.x, pos.z).vanillaChunkHolder;
    }

    void join(ServerPlayer client) {
        if (this.player != null || !"ChunkCI".equals(client.getGameProfile().getName())) return;
        this.player = client;
        this.level = client.serverLevel();
        this.holder = holder(level, LOGIN);
        holder.addSendDependency(first);
        holder.addSendDependency(second);
        holder.getSendSyncFuture().cancel(false);
        both = holder.getSendSyncFuture();
        if (both.isDone() || holder.getChunkToSend() != null || first.isDone() || second.isDone()) {
            throw new AssertionError("Cancelling one view released the send");
        }
    }

    void event(ChunkWatchEvent event) {
        if (event.getPlayer() != player || event.getLevel() != level) return;
        if (!event.getPos().equals(LOGIN)) {
            if (event instanceof ChunkWatchEvent.Sent) neighbour = true;
        } else if (event instanceof ChunkWatchEvent.Watch) {
            if (stage != 2 || !both.isDone() || holder.getChunkToSend() == null) {
                throw new AssertionError("Premature or duplicate Watch " + stage);
            }
            holder.addSendDependency(watch);
            stage = 3;
        } else if (event instanceof ChunkWatchEvent.Sent) {
            if (stage != 4 || holder.getChunkToSend() == null) throw new AssertionError("Premature Sent " + stage);
            // The new gate must not swallow a block change for the current viewer.
            holder.addSendDependency(update);
            if (holder.getChunkToSend() != null) throw new AssertionError("Unexpected send readiness");
            holder.blockChanged(new BlockPos(506, 216, 83));
            stage = 5;
        } else if (stage < 6) {
            throw new AssertionError("Lost a pending watch " + stage);
        }
    }

    void tick(ServerLevel current, Consumer<String> mark) {
        if (level != current) return;
        switch (stage) {
            case 0 -> {
                if (!neighbour) return;
                second.complete(null);
                stage = 1;
            }
            case 1 -> {
                if (both.isDone() || holder.getChunkToSend() != null) throw new AssertionError("Lost first dependency");
                first.complete(null);
                stage = 2;
            }
            case 3 -> {
                if (holder.getSendSyncFuture().isDone() || holder.getChunkToSend() != null) {
                    throw new AssertionError("Watch did not hold the packet");
                }
                watch.cancel(false);
                stage = 4;
            }
            case 5 -> {
                if (++ticks < 4) return;
                player.sendSystemMessage(Component.literal("CHUNK_PROBE_DELTA_SENT"));
                update.complete(null);
                stage = 6;
                mark.accept("SEND_DEPENDENCIES");
            }
        }
    }
}
