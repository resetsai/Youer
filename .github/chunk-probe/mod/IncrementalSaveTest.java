package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.event.level.ChunkDataEvent;

/** A disposable secondary world has a short interval and a one-chunk budget. */
final class IncrementalSaveTest {
    private static final List<LevelChunk> pinned = new ArrayList<>();
    private static ServerLevel counting;
    private static int writes;
    private static int age;

    static void saving(ChunkDataEvent.Save event) {
        if (counting != null && event.getLevel() == counting) ++writes;
    }

    static void tick(ServerLevel level, Consumer<String> mark) {
        if (age < 0 || !level.getWorld().getName().equals("probe-guard")) return;
        var settings = level.paperConfig().chunks;
        if (age++ == 0) {
            if (settings.autoSaveInterval.value() != 3 || settings.maxAutoSaveChunksPerTick != 1
                    || !level.getServer().youer$canSaveIncrementally()) {
                throw new AssertionError("Unexpected incremental save settings " + settings.autoSaveInterval.value()
                        + "/" + settings.maxAutoSaveChunksPerTick);
            }
            for (int x = 70; x < 74; ++x) {
                if (!level.getWorld().loadChunk(x, -49, true)) throw new AssertionError("Cannot pin test terrain");
                var chunk = level.getChunk(x, -49);
                chunk.setUnsaved(true);
                pinned.add(chunk);
            }
            level.getWorld().setAutoSave(false);
            return;
        }
        if (age < 5) return;
        age = -1;
        level.getWorld().setAutoSave(true);
        var manager = ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
        try {
            if (pinned.stream().anyMatch(chunk -> !chunk.isUnsaved())) throw new AssertionError("Disabled world saved");
            // Dirtied before invoking the manager, so a save of any due FULL holder
            // incurs one terrain write, irrespective of the level's spawn tickets.
            for (var holder : manager.getChunkHolders()) {
                if (holder.getChunkStatus().isOrAfter(FullChunkStatus.FULL)) holder.getCurrentChunk().setUnsaved(true);
            }
            counting = level;
            for (int cap : new int[]{0, 1, 2}) {
                settings.maxAutoSaveChunksPerTick = cap;
                writes = 0;
                manager.autoSave();
                if (writes != cap) throw new AssertionError("Wrong per-world budget " + cap + " -> " + writes);
            }
            counting = null;
            settings.maxAutoSaveChunksPerTick = 0;
            level.save(null, true, false);
            if (pinned.stream().anyMatch(LevelChunk::isUnsaved)) throw new AssertionError("Explicit flush obeyed tick budget");
            mark.accept("INCREMENTAL_SAVE");
        } finally {
            counting = null;
            pinned.clear();
            settings.maxAutoSaveChunksPerTick = 1;
        }
    }
}
