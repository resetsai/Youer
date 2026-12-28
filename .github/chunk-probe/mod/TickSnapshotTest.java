package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_tick_iteration.ChunkTickServerLevel;
import com.destroystokyo.paper.event.entity.PlayerNaturallySpawnCreaturesEvent;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;

/** Demote a member of the shuffled tick snapshot inside a real Bukkit callback. */
final class TickSnapshotTest implements Listener {
    // Inside ChunkCI's eight-chunk spawn radius but beyond its simulation range.
    private static final ChunkPos TARGET = new ChunkPos(25, 5);
    private static final TicketType<Integer> TYPE = TicketType.create("youer_probe_snapshot", Integer::compare);
    private ChunkHolderManager manager;
    private LevelChunk chunk;
    private long inhabited;
    private boolean demoted;
    private boolean done;

    void tick(ServerLevel level, Consumer<String> mark) {
        if (done) return;
        if (demoted) {
            if (chunk.getInhabitedTime() != inhabited) throw new AssertionError("Demoted chunk ticked from stale snapshot");
            release(33);
            chunk = null;
            manager = null;
            done = true;
            mark.accept("TICK_SNAPSHOT");
            return;
        }
        if (manager != null || level.players().stream().noneMatch(p -> "ChunkCI".equals(p.getGameProfile().getName()))) return;
        manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        manager.addTicketAtLevel(TYPE, TARGET, 33, 33);
        manager.addTicketAtLevel(TYPE, TARGET, 32, 32);
        manager.processTicketUpdates();
        var holder = manager.getChunkHolder(TARGET.x, TARGET.z).vanillaChunkHolder;
        chunk = holder.getTickingChunkFuture().orTimeout(15, TimeUnit.SECONDS).join().orElse(null);
        if (chunk == null) throw new AssertionError("Missing tick fixture");
        var plugins = org.bukkit.Bukkit.getPluginManager();
        plugins.registerEvent(PlayerNaturallySpawnCreaturesEvent.class, this, EventPriority.MONITOR, (ignored, raw) -> {
            var event = (PlayerNaturallySpawnCreaturesEvent)raw;
            if (!event.getPlayer().getName().equals("ChunkCI")) return;
            HandlerList.unregisterAll(this);
            var active = ((ChunkTickServerLevel)(Object)level).moonrise$getPlayerTickingChunks();
            var map = level.getChunkSource().chunkMap;
            boolean found = false;
            for (int i = 0; i < active.size(); ++i) {
                if (active.getUnchecked(i).chunk() == chunk) found = true;
            }
            if (!found || holder.getTickingChunk() != chunk || !map.anyPlayerCloseEnoughForSpawning(TARGET)) {
                throw new AssertionError("Expected ticking target in player snapshot");
            }
            inhabited = chunk.getInhabitedTime();
            release(32);
            if (holder.getTickingChunk() != null || holder.getFullChunkNow() != chunk
                    || !map.anyPlayerCloseEnoughForSpawning(TARGET)) throw new AssertionError("Invalid snapshot transition");
            demoted = true;
        }, plugins.getPlugin("ChunkProbe"));
    }

    private void release(int level) {
        if (!manager.removeTicketAtLevel(TYPE, TARGET, level, level)) throw new AssertionError("Missing snapshot ticket");
        manager.flushDelayedRemoval(TARGET.x, TARGET.z);
        manager.processTicketUpdates();
    }
}
