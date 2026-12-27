// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.scheduling.task;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.PriorityHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import java.util.function.BooleanSupplier;

public final class ChunkLightTask extends ChunkProgressionTask {

    private static final Logger LOGGER = LogManager.getLogger();

    private final ChunkAccess fromChunk;

    private final LightTaskPriorityHolder priorityHolder;

    public ChunkLightTask(final ChunkTaskScheduler scheduler, final ServerLevel world, final int chunkX, final int chunkZ,
                          final ChunkAccess chunk, final Priority priority) {
        super(scheduler, world, chunkX, chunkZ);
        if (!Priority.isValidPriority(priority)) {
            throw new IllegalArgumentException("Invalid priority " + priority);
        }
        this.priorityHolder = new LightTaskPriorityHolder(priority, this);
        this.fromChunk = chunk;
    }

    @Override
    public boolean isScheduled() {
        return this.priorityHolder.isScheduled();
    }

    @Override
    public ChunkStatus getTargetStatus() {
        return ChunkStatus.LIGHT;
    }

    @Override
    public void schedule() {
        this.priorityHolder.schedule();
    }

    @Override
    public void cancel() {
        this.priorityHolder.cancel();
    }

    @Override
    public Priority getPriority() {
        return this.priorityHolder.getPriority();
    }

    @Override
    public void lowerPriority(final Priority priority) {
        this.priorityHolder.lowerPriority(priority);
    }

    @Override
    public void setPriority(final Priority priority) {
        this.priorityHolder.setPriority(priority);
    }

    @Override
    public void raisePriority(final Priority priority) {
        this.priorityHolder.raisePriority(priority);
    }

    private static final class LightTaskPriorityHolder extends PriorityHolder {

        private final ChunkLightTask task;

        private LightTaskPriorityHolder(final Priority priority, final ChunkLightTask task) {
            super(priority);
            this.task = task;
        }

        @Override
        protected void cancelScheduled() {
            final ChunkLightTask task = this.task;
            task.complete(null, null);
        }

        @Override
        protected Priority getScheduledPriority() {
            final ChunkLightTask task = this.task;
            return ((StarLightLightingProvider)task.world.getChunkSource().getLightEngine()).starlight$getLightEngine().getServerLightQueue().getPriority(task.chunkX, task.chunkZ);
        }

        @Override
        protected void scheduleTask(final Priority priority) {
            final ChunkLightTask task = this.task;
            final StarLightInterface starLightInterface = ((StarLightLightingProvider)task.world.getChunkSource().getLightEngine()).starlight$getLightEngine();
            final StarLightInterface.ServerLightQueue lightQueue = starLightInterface.getServerLightQueue();
            lightQueue.queueChunkLightTask(new ChunkPos(task.chunkX, task.chunkZ), new LightTask(starLightInterface, task), priority);
            lightQueue.setPriority(task.chunkX, task.chunkZ, priority);
        }

        @Override
        protected void lowerPriorityScheduled(final Priority priority) {
            final ChunkLightTask task = this.task;
            final StarLightInterface starLightInterface = ((StarLightLightingProvider)task.world.getChunkSource().getLightEngine()).starlight$getLightEngine();
            final StarLightInterface.ServerLightQueue lightQueue = starLightInterface.getServerLightQueue();
            lightQueue.lowerPriority(task.chunkX, task.chunkZ, priority);
        }

        @Override
        protected void setPriorityScheduled(final Priority priority) {
            final ChunkLightTask task = this.task;
            final StarLightInterface starLightInterface = ((StarLightLightingProvider)task.world.getChunkSource().getLightEngine()).starlight$getLightEngine();
            final StarLightInterface.ServerLightQueue lightQueue = starLightInterface.getServerLightQueue();
            lightQueue.setPriority(task.chunkX, task.chunkZ, priority);
        }

        @Override
        protected void raisePriorityScheduled(final Priority priority) {
            final ChunkLightTask task = this.task;
            final StarLightInterface starLightInterface = ((StarLightLightingProvider)task.world.getChunkSource().getLightEngine()).starlight$getLightEngine();
            final StarLightInterface.ServerLightQueue lightQueue = starLightInterface.getServerLightQueue();
            lightQueue.raisePriority(task.chunkX, task.chunkZ, priority);
        }
    }

    private static final class LightTask implements BooleanSupplier {

        private final StarLightInterface lightEngine;
        private final ChunkLightTask task;

        public LightTask(final StarLightInterface lightEngine, final ChunkLightTask task) {
            this.lightEngine = lightEngine;
            this.task = task;
        }

        private static ChunkAccess owner(final ChunkAccess chunk) {
            return chunk instanceof net.minecraft.world.level.chunk.ImposterProtoChunk imposter ? imposter.getWrapped() : chunk;
        }

        // A repaired source may have saved and unloaded again by the time the
        // diagonal is read. A local face check cannot detect every stale corner.
        private boolean rebuildEdges(final ChunkAccess center, final int x, final int z) {
            final long[] seen = center.youer$seenLight;
            long[] next = seen;
            boolean rebuild = !center.isLightCorrect() && center.youer$lightRevision != 0L;
            boolean any = false;
            int index = 0;
            for (int dz = -1; dz <= 1; ++dz) {
                for (int dx = -1; dx <= 1; ++dx) {
                    if ((dx | dz) == 0) continue;
                    final ChunkAccess neighbour = owner(this.lightEngine.getAnyChunkNow(x + dx, z + dz));
                    final long stamp = neighbour == null ? 0L : neighbour.youer$lightRevision;
                    any |= stamp != 0L;
                    if ((seen == null ? 0L : seen[index]) != stamp) {
                        if (next == seen) next = seen == null ? new long[8] : seen.clone();
                        next[index] = stamp;
                        rebuild = true;
                    }
                    if (neighbour != null && !neighbour.isLightCorrect()
                            && neighbour.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT)) rebuild = true;
                    ++index;
                }
            }
            if (!rebuild) return false;

            // Recompute the halo from block states into private arrays. A change
            // racing the calculation retains a different neighbour version, so
            // the next load must validate it again. Never sign from the save path.
            center.setLightCorrect(false);
            this.lightEngine.relightChunks(java.util.Collections.singleton(center.getPos()), null, null);
            center.youer$seenLight = any ? next : null;
            center.setLightCorrect(true);
            center.setUnsaved(true);
            return true;
        }

        @Override
        public boolean getAsBoolean() {
            final ChunkLightTask task = this.task;
            // executed on light thread
            if (!task.priorityHolder.markExecuting()) {
                // cancelled
                return false;
            }

            try {
                final boolean persisted = task.fromChunk.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT);
                if (!persisted || !this.rebuildEdges(owner(task.fromChunk), task.chunkX, task.chunkZ)) {
                    final Boolean[] emptySections = StarLightEngine.getEmptySectionsForChunk(task.fromChunk);
                    if (persisted && task.fromChunk.isLightCorrect()) {
                        this.lightEngine.forceLoadInChunk(task.fromChunk, emptySections);
                        this.lightEngine.checkChunkEdges(task.chunkX, task.chunkZ);
                    } else {
                        task.fromChunk.setLightCorrect(false);
                        this.lightEngine.lightChunk(task.fromChunk, emptySections);
                        task.fromChunk.setLightCorrect(true);
                    }
                }
                // we need to advance status
                if (task.fromChunk instanceof ProtoChunk chunk && chunk.getPersistedStatus() == ChunkStatus.LIGHT.getParent()) {
                    chunk.setPersistedStatus(ChunkStatus.LIGHT);
                }
            } catch (final Throwable thr) {
                LOGGER.fatal(
                        "Failed to light chunk " + task.fromChunk.getPos().toString()
                                + " in world '" + WorldUtil.getWorldName(this.lightEngine.getWorld()) + "'", thr
                );

                task.complete(null, thr);

                return true;
            }

            task.complete(task.fromChunk, null);
            return true;
        }
    }
}
