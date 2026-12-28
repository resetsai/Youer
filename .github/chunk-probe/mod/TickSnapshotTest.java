package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_tick_iteration.ChunkTickServerLevel;
import com.destroystokyo.paper.event.entity.PlayerNaturallySpawnCreaturesEvent;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;

/** Demote a member of the shuffled tick snapshot before and during the spawn pass. */
public final class TickSnapshotTest implements Listener {
    // Inside ChunkCI's eight-chunk spawn radius but beyond its simulation range.
    private static final ChunkPos TARGET = new ChunkPos(25, 5);
    static final TicketType<Integer> TYPE = TicketType.create("youer_probe_snapshot", Integer::compare);
    private enum Stage { WAIT, BEFORE, DEMOTED, CONTROL, DURING, DONE }
    private static TickSnapshotTest active;
    private Stage stage = Stage.WAIT;
    private ChunkHolderManager manager;
    private ChunkHolder holder;
    private LevelChunk chunk;
    private long inhabited;
    private boolean monsters, animals;
    private int spawnPasses, blockTicks;

    static void checkMembership(ServerLevel level, LevelChunk chunk, boolean expected) {
        var ticking = ((ChunkTickServerLevel)(Object)level).moonrise$getPlayerTickingChunks();
        int copies = 0;
        for (int i = 0; i < ticking.size(); ++i) {
            if (ticking.getUnchecked(i).chunk() == chunk) ++copies;
        }
        if (copies != (expected ? 1 : 0)) throw new AssertionError("Wrong snapshot membership " + chunk.getPos() + " copies=" + copies);
    }

    public static void afterSpawn(LevelChunk chunk) {
        TickSnapshotTest test = active;
        if (test == null || test.chunk != chunk) return;
        ++test.spawnPasses;
        if (test.stage == Stage.DURING) test.demote();
    }

    public static void beforeBlockTicks(LevelChunk chunk) {
        TickSnapshotTest test = active;
        if (test != null && test.chunk == chunk) ++test.blockTicks;
    }

    void tick(ServerLevel level, Consumer<String> mark) {
        switch (stage) {
            case WAIT -> {
                if (level.players().stream().noneMatch(p -> "ChunkCI".equals(p.getGameProfile().getName()))) return;
                manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
                manager.addTicketAtLevel(TYPE, TARGET, 33, 33);
                promote();
                stage = Stage.BEFORE;
                active = this;
                var plugins = org.bukkit.Bukkit.getPluginManager();
                plugins.registerEvent(PlayerNaturallySpawnCreaturesEvent.class, this, EventPriority.HIGHEST, (ignored, raw) -> {
                    var event = (PlayerNaturallySpawnCreaturesEvent)raw;
                    if (!event.getPlayer().getName().equals("ChunkCI")) return;
                    if (stage == Stage.BEFORE) {
                        checkMembership(level, chunk, true);
                        var map = level.getChunkSource().chunkMap;
                        if (holder.getTickingChunk() != chunk || !map.anyPlayerCloseEnoughForSpawning(TARGET)) {
                            throw new AssertionError("Expected ticking target in player snapshot");
                        }
                        inhabited = chunk.getInhabitedTime();
                        demote();
                        if (!map.anyPlayerCloseEnoughForSpawning(TARGET)) throw new AssertionError("Missing nearby player");
                        stage = Stage.DEMOTED;
                    } else if (stage == Stage.CONTROL || stage == Stage.DURING) {
                        event.setCancelled(false);
                        event.setSpawnRadius((byte)8);
                    }
                }, plugins.getPlugin("ChunkProbe"));
            }
            case BEFORE -> throw new AssertionError("Missing pre-spawn callback");
            case DEMOTED -> {
                if (spawnPasses != 0 || blockTicks != 0 || chunk.getInhabitedTime() != inhabited) {
                    throw new AssertionError("Demoted chunk ticked from stale snapshot");
                }
                mark.accept("TICK_SNAPSHOT");
                promote();
                monsters = level.getWorld().getAllowMonsters();
                animals = level.getWorld().getAllowAnimals();
                level.getWorld().setSpawnFlags(false, true);
                stage = Stage.CONTROL;
            }
            case CONTROL -> {
                check(1);
                inhabited = chunk.getInhabitedTime();
                spawnPasses = blockTicks = 0;
                stage = Stage.DURING;
            }
            case DURING -> {
                active = null;
                HandlerList.unregisterAll(this);
                level.getWorld().setSpawnFlags(monsters, animals);
                check(0);
                release(33);
                stage = Stage.DONE;
                chunk = null;
                holder = null;
                manager = null;
                mark.accept("TICK_AFTER_SPAWN");
            }
            case DONE -> {}
        }
    }

    private void check(int expected) {
        if (spawnPasses != 1 || blockTicks != expected || chunk.getInhabitedTime() <= inhabited) {
            throw new AssertionError("Wrong tick order " + stage + " spawnPasses=" + spawnPasses + " blocks=" + blockTicks
                    + " inhabited=" + (chunk.getInhabitedTime() - inhabited));
        }
    }

    private void promote() {
        manager.addTicketAtLevel(TYPE, TARGET, 32, 32);
        manager.processTicketUpdates();
        holder = manager.getChunkHolder(TARGET.x, TARGET.z).vanillaChunkHolder;
        var ready = holder.getTickingChunkFuture().orTimeout(15, TimeUnit.SECONDS).join().orElse(null);
        if (ready == null || chunk != null && ready != chunk) throw new AssertionError("Missing tick fixture");
        chunk = ready;
    }

    private void demote() {
        release(32);
        if (holder.getTickingChunk() != null || holder.getFullChunkNow() != chunk) {
            throw new AssertionError("Invalid snapshot transition");
        }
    }

    private void release(int level) {
        if (!manager.removeTicketAtLevel(TYPE, TARGET, level, level)) throw new AssertionError("Missing snapshot ticket");
        manager.flushDelayedRemoval(TARGET.x, TARGET.z);
        manager.processTicketUpdates();
    }
}
