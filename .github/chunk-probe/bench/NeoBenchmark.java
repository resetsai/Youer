package ci.benchmark;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Same mod on the unmodified official NeoForge server, the original fork and Youer. */
@Mod("chunk_benchmark")
public final class NeoBenchmark extends ChunkWorkload {
    private final TerrainCheck terrain = Boolean.getBoolean("bench.terrain") ? new TerrainCheck() : null;
    private final PlayerWorkload players = !Boolean.getBoolean("bench.players") ? null : new PlayerWorkload() {
        private final net.minecraft.server.level.ServerPlayer[] clients = new net.minecraft.server.level.ServerPlayer[CLIENTS];

        @Override protected void pin(int x, int z) {
            level.setChunkForced(x, z, true);
            level.getChunk(x, z);
        }
        @Override protected java.util.UUID stand(double x, double z) {
            var stand = new net.minecraft.world.entity.decoration.ArmorStand(level, x, -60, z);
            stand.setNoGravity(true);
            stand.setInvulnerable(true);
            if (!level.addFreshEntity(stand)) throw new AssertionError("Entity spawn rejected");
            return stand.getUUID();
        }
        @Override protected boolean online(int index) {
            return (clients[index] = level.getServer().getPlayerList().getPlayerByName(name(index))) != null;
        }
        @Override protected void teleport(int index, double x, double z) {
            clients[index].teleportTo(level, x, -60, z, 0, 0);
        }
        @Override protected void signal(int index, String message) {
            clients[index].sendSystemMessage(net.minecraft.network.chat.Component.literal(message));
        }
        @Override protected double position(int index, double z) {
            var player = clients[index];
            if (player.isRemoved() || player.level() != level) return Double.NaN;
            return player.getZ() == z && player.getY() == -60 ? player.getX() : Double.NaN;
        }
        @Override protected long[] tickTimes() { return level.getServer().getTickTimesNanos(); }
        @Override protected void stop() { level.getServer().halt(false); }
    };
    private final MethodHandle future;
    private final MethodHandle update;
    private ServerLevel level;
    private ServerChunkCache source;

    public NeoBenchmark() throws ReflectiveOperationException {
        // The fixture's access transformer exposes the non-blocking stage without patching any behavior.
        future = MethodHandles.lookup().findVirtual(ServerChunkCache.class, "getChunkFutureMainThread",
                MethodType.methodType(CompletableFuture.class, int.class, int.class, ChunkStatus.class, boolean.class));
        update = MethodHandles.lookup().findVirtual(ServerChunkCache.class, "runDistanceManagerUpdates",
                MethodType.methodType(boolean.class));
        NeoForge.EVENT_BUS.addListener(this::tickServer);
        if (support) NeoForge.EVENT_BUS.addListener(this::chunkLoaded);
    }

    private void chunkLoaded(net.neoforged.neoforge.event.level.ChunkEvent.Load event) {
        if (event.getLevel() == level) {
            var pos = event.getChunk().getPos();
            onLoad(pos.x, pos.z, event.isNewChunk());
        }
    }

    private void tickServer(ServerTickEvent.Post event) {
        level = event.getServer().overworld();
        source = level.getChunkSource();
        if (players != null) players.tick();
        else if (terrain != null) terrain.tick(level, future, this::publish);
        else tick();
    }

    @Override protected void prepare(int x, int z) {
        ChunkPos pos = new ChunkPos(x, z);
        source.addRegionTicket(TicketType.FORCED, pos, 0, pos);
    }
    @Override protected void publish() {
        try {
            boolean changed = (boolean)update.invokeExact(source);
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }
    @Override protected boolean release(int x, int z) {
        ChunkPos pos = new ChunkPos(x, z);
        source.removeRegionTicket(TicketType.FORCED, pos, 0, pos);
        return true; // Vanilla's removal API returns void.
    }

    @SuppressWarnings("unchecked")
    @Override protected void request(int x, int z, boolean urgent, Consumer<Boolean> completion) {
        // Vanilla has no priority parameter. Use the same entry point for all NeoForge runs.
        try {
            var task = (CompletableFuture<ChunkResult<ChunkAccess>>)future.invokeExact(source, x, z, ChunkStatus.FULL, true);
            task.whenComplete((result, error) -> {
                ChunkAccess chunk = result == null ? null : result.orElse(null);
                completion.accept(error == null && chunk != null && chunk.getPos().x == x && chunk.getPos().z == z);
            });
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override protected void ensureFull(int x, int z) { level.getChunk(x, z); }
    @Override protected boolean loaded(int x, int z) { return source.getChunkNow(x, z) != null; }
    @Override protected boolean hot(int x, int z) {
        var chunk = source.getChunkNow(x, z);
        return chunk != null && chunk.getPos().x == x && chunk.getPos().z == z;
    }
    @Override protected boolean marker(int x, int z, boolean write) {
        var pos = new BlockPos(x * 16 + markerX(x), markerY(x, z), z * 16 + markerZ(z));
        if (write) level.setBlock(pos, Blocks.EMERALD_BLOCK.defaultBlockState(), 18);
        return level.getBlockState(pos).is(Blocks.EMERALD_BLOCK);
    }
    @Override protected void pin(int x, int z, boolean forced) { level.setChunkForced(x, z, forced); }
    @Override protected long[] tickTimes() { return level.getServer().getTickTimesNanos(); }
    @Override protected void shutdown() { level.getServer().halt(false); }
}
