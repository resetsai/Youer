// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.starlight.light;

import ca.spottedleaf.concurrentutil.collection.MultiThreadedQueue;
import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import ca.spottedleaf.concurrentutil.map.ConcurrentLong2ReferenceChainedHashTable;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkStatus;
import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortCollection;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

public final class StarLightInterface {

    // Only the two readers below return a private snapshot on every call.
    // Other implementations may return their live layer and must be copied.
    private interface SnapshotReader extends LayerLightEventListener {}

    public static byte[] youer$packetBytes(final LayerLightEventListener reader, final DataLayer layer) {
        return reader instanceof SnapshotReader ? layer.getData() : layer.copy().getData();
    }

    public static final TicketType<Long> CHUNK_WORK_TICKET = TicketType.create("starlight:chunk_work_ticket", Long::compareTo);
    public static final int LIGHT_TICKET_LEVEL = ChunkLevel.byStatus(ChunkStatus.LIGHT);
    // ticket level = ChunkLevel.byStatus(FullChunkStatus.FULL) - input
    public static final int REGION_LIGHT_TICKET_LEVEL = ChunkLevel.byStatus(FullChunkStatus.FULL) - LIGHT_TICKET_LEVEL;
    private static final int COLD_LIGHT_TICKET_LEVEL = ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(ChunkStatus.INITIALIZE_LIGHT);

    /**
     * Can be {@code null}, indicating the light is all empty.
     */
    public final Level world;
    public final LightChunkGetter lightAccess;

    private final ArrayDeque<SkyStarLightEngine> cachedSkyPropagators;
    private final ArrayDeque<BlockStarLightEngine> cachedBlockPropagators;

    private final LightQueue lightQueue;

    private final LayerLightEventListener skyReader;
    private final LayerLightEventListener blockReader;
    private final boolean isClientSide;

    public final int minSection;
    public final int maxSection;
    public final int minLightSection;
    public final int maxLightSection;

    public final LevelLightEngine lightEngine;

    private final boolean hasBlockLight;
    private final boolean hasSkyLight;

    public StarLightInterface(final LightChunkGetter lightAccess, final boolean hasSkyLight, final boolean hasBlockLight, final LevelLightEngine lightEngine) {
        this.lightAccess = lightAccess;
        this.world = lightAccess == null ? null : (Level)lightAccess.getLevel();
        this.cachedSkyPropagators = hasSkyLight && lightAccess != null ? new ArrayDeque<>() : null;
        this.cachedBlockPropagators = hasBlockLight && lightAccess != null ? new ArrayDeque<>() : null;
        this.isClientSide = !(this.world instanceof ServerLevel);
        if (this.world == null) {
            this.minSection = -4;
            this.maxSection = 19;
            this.minLightSection = -5;
            this.maxLightSection = 20;
        } else {
            this.minSection = WorldUtil.getMinSection(this.world);
            this.maxSection = WorldUtil.getMaxSection(this.world);
            this.minLightSection = WorldUtil.getMinLightSection(this.world);
            this.maxLightSection = WorldUtil.getMaxLightSection(this.world);
        }

        if (this.world instanceof ServerLevel) {
            this.lightQueue = new ServerLightQueue(this);
        } else {
            this.lightQueue = new ClientLightQueue(this);
        }

        this.lightEngine = lightEngine;
        this.hasBlockLight = hasBlockLight;
        this.hasSkyLight = hasSkyLight;
        this.skyReader = !hasSkyLight ? LayerLightEventListener.DummyLightLayerEventListener.INSTANCE : new SnapshotReader() {
            @Override
            public void checkBlock(final BlockPos blockPos) {
                StarLightInterface.this.lightEngine.checkBlock(blockPos.immutable());
            }

            @Override
            public void propagateLightSources(final ChunkPos chunkPos) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean hasLightWork() {
                // not really correct...
                return StarLightInterface.this.hasUpdates();
            }

            @Override
            public int runLightUpdates() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setLightEnabled(final ChunkPos chunkPos, final boolean bl) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DataLayer getDataLayerData(final SectionPos pos) {
                final ChunkAccess chunk = StarLightInterface.this.getAnyChunkNow(pos.getX(), pos.getZ());
                if (chunk == null || (!StarLightInterface.this.isClientSide && !chunk.isLightCorrect()) || !chunk.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT)) {
                    return null;
                }

                final int sectionY = pos.getY();

                if (sectionY > StarLightInterface.this.maxLightSection || sectionY < StarLightInterface.this.minLightSection) {
                    return null;
                }

                if (((StarlightChunk)chunk).starlight$getSkyEmptinessMap() == null) {
                    return null;
                }

                return ((StarlightChunk)chunk).starlight$getSkyNibbles()[sectionY - StarLightInterface.this.minLightSection].toVanillaNibble();
            }

            @Override
            public int getLightValue(final BlockPos blockPos) {
                return StarLightInterface.this.getSkyLightValue(blockPos, StarLightInterface.this.getAnyChunkNow(blockPos.getX() >> 4, blockPos.getZ() >> 4));
            }

            @Override
            public void updateSectionStatus(final SectionPos pos, final boolean notReady) {
                StarLightInterface.this.sectionChange(pos, notReady);
            }
        };
        this.blockReader = !hasBlockLight ? LayerLightEventListener.DummyLightLayerEventListener.INSTANCE : new SnapshotReader() {
            @Override
            public void checkBlock(final BlockPos blockPos) {
                StarLightInterface.this.lightEngine.checkBlock(blockPos.immutable());
            }

            @Override
            public void propagateLightSources(final ChunkPos chunkPos) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean hasLightWork() {
                // not really correct...
                return StarLightInterface.this.hasUpdates();
            }

            @Override
            public int runLightUpdates() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setLightEnabled(final ChunkPos chunkPos, final boolean bl) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DataLayer getDataLayerData(final SectionPos pos) {
                final ChunkAccess chunk = StarLightInterface.this.getAnyChunkNow(pos.getX(), pos.getZ());

                if (chunk == null || pos.getY() < StarLightInterface.this.minLightSection || pos.getY() > StarLightInterface.this.maxLightSection) {
                    return null;
                }

                return ((StarlightChunk)chunk).starlight$getBlockNibbles()[pos.getY() - StarLightInterface.this.minLightSection].toVanillaNibble();
            }

            @Override
            public int getLightValue(final BlockPos blockPos) {
                return StarLightInterface.this.getBlockLightValue(blockPos, StarLightInterface.this.getAnyChunkNow(blockPos.getX() >> 4, blockPos.getZ() >> 4));
            }

            @Override
            public void updateSectionStatus(final SectionPos pos, final boolean notReady) {
                StarLightInterface.this.sectionChange(pos, notReady);
            }
        };
    }

    public ClientLightQueue getClientLightQueue() {
        if (this.lightQueue instanceof ClientLightQueue clientLightQueue) {
            return clientLightQueue;
        }
        return null;
    }

    public ServerLightQueue getServerLightQueue() {
        if (this.lightQueue instanceof ServerLightQueue serverLightQueue) {
            return serverLightQueue;
        }
        return null;
    }

    public boolean hasSkyLight() {
        return this.hasSkyLight;
    }

    public boolean hasBlockLight() {
        return this.hasBlockLight;
    }

    public int getSkyLightValue(final BlockPos blockPos, final ChunkAccess chunk) {
        if (!this.hasSkyLight) {
            return 0;
        }
        if (!this.isClientSide && com.mohistmc.youer.YouerConfig.SkyLight15) return 15;
        final int x = blockPos.getX();
        int y = blockPos.getY();
        final int z = blockPos.getZ();

        final int minSection = this.minSection;
        final int maxSection = this.maxSection;
        final int minLightSection = this.minLightSection;
        final int maxLightSection = this.maxLightSection;

        if (chunk == null || (!this.isClientSide && !chunk.isLightCorrect()) || !chunk.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT)) {
            return 15;
        }

        int sectionY = y >> 4;

        if (sectionY > maxLightSection) {
            return 15;
        }

        if (sectionY < minLightSection) {
            sectionY = minLightSection;
            y = sectionY << 4;
        }

        final SWMRNibbleArray[] nibbles = ((StarlightChunk)chunk).starlight$getSkyNibbles();
        final SWMRNibbleArray immediate = nibbles[sectionY - minLightSection];

        if (!immediate.isNullNibbleVisible()) {
            return immediate.getVisible(x, y, z);
        }

        final boolean[] emptinessMap = ((StarlightChunk)chunk).starlight$getSkyEmptinessMap();

        if (emptinessMap == null) {
            return 15;
        }

        // are we above this chunk's lowest empty section?
        int lowestY = minLightSection - 1;
        for (int currY = maxSection; currY >= minSection; --currY) {
            if (emptinessMap[currY - minSection]) {
                continue;
            }

            // should always be full lit here
            lowestY = currY;
            break;
        }

        if (sectionY > lowestY) {
            return 15;
        }

        // this nibble is going to depend solely on the skylight data above it
        // find first non-null data above (there does exist one, as we just found it above)
        for (int currY = sectionY + 1; currY <= maxLightSection; ++currY) {
            final SWMRNibbleArray nibble = nibbles[currY - minLightSection];
            if (!nibble.isNullNibbleVisible()) {
                return nibble.getVisible(x, 0, z);
            }
        }

        // should never reach here
        return 15;
    }

    /**
     * Copy the visible light used by the point readers without packet conversions.
     * Each implicit sky section below the surface inherits the bottom plane of the
     * next explicit layer. Consecutive implicit sections share an immutable copy.
     */
    public void youer$copySnapshotLight(final ChunkAccess chunk, final byte[][] sky, final byte[][] block,
                                        final byte[] dark, final byte[] full) {
        final StarlightChunk owner = (StarlightChunk)chunk;
        final int first = this.minSection - this.minLightSection;
        if (this.hasBlockLight) {
            final SWMRNibbleArray[] layers = owner.starlight$getBlockNibbles();
            for (int i = 0; i < block.length; ++i) {
                final byte[] copy = layers[first + i].youer$copyVisible(dark);
                block[i] = copy == null ? dark : copy;
            }
        } else {
            java.util.Arrays.fill(block, dark);
        }
        if (!this.hasSkyLight) {
            java.util.Arrays.fill(sky, dark);
            return;
        }
        if ((!this.isClientSide && (com.mohistmc.youer.YouerConfig.SkyLight15 || !chunk.isLightCorrect()))
                || !chunk.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT)) {
            java.util.Arrays.fill(sky, full);
            return;
        }

        final SWMRNibbleArray[] layers = owner.starlight$getSkyNibbles();
        final boolean[] empty = owner.starlight$getSkyEmptinessMap();
        int highest = empty == null ? -1 : sky.length - 1;
        while (highest >= 0 && empty[highest]) --highest;
        byte[] source = null;
        byte[] inherited = null;
        for (int i = sky.length - 1; i >= 0; --i) {
            final byte[] copy = layers[first + i].youer$copyVisible(dark);
            if (copy != null) {
                sky[i] = source = copy;
                inherited = null;
            } else if (i > highest) {
                sky[i] = full;
            } else {
                if (inherited == null) {
                    if (source == null) source = layers[first + sky.length].youer$copyVisible(dark);
                    inherited = source == null ? full : repeatBottomPlane(source, dark, full);
                }
                sky[i] = inherited;
            }
        }
    }

    private static byte[] repeatBottomPlane(final byte[] layer, final byte[] dark, final byte[] full) {
        if (java.util.Arrays.equals(layer, 0, 128, dark, 0, 128)) return dark;
        if (java.util.Arrays.equals(layer, 0, 128, full, 0, 128)) return full;
        final byte[] result = new byte[SWMRNibbleArray.ARRAY_SIZE];
        System.arraycopy(layer, 0, result, 0, 128);
        for (int bytes = 128; bytes < result.length; bytes <<= 1) {
            System.arraycopy(result, 0, result, bytes, bytes);
        }
        return result;
    }

    public int getBlockLightValue(final BlockPos blockPos, final ChunkAccess chunk) {
        if (!this.hasBlockLight) {
            return 0;
        }
        final int y = blockPos.getY();
        final int cy = y >> 4;

        final int minLightSection = this.minLightSection;
        final int maxLightSection = this.maxLightSection;

        if (cy < minLightSection || cy > maxLightSection) {
            return 0;
        }

        if (chunk == null) {
            return 0;
        }

        final SWMRNibbleArray nibble = ((StarlightChunk)chunk).starlight$getBlockNibbles()[cy - minLightSection];
        return nibble.getVisible(blockPos.getX(), y, blockPos.getZ());
    }

    public int getRawBrightness(final BlockPos pos, final int ambientDarkness) {
        final ChunkAccess chunk = this.getAnyChunkNow(pos.getX() >> 4, pos.getZ() >> 4);

        final int sky = this.getSkyLightValue(pos, chunk) - ambientDarkness;
        // Don't fetch the block light level if the skylight level is 15, since the value will never be higher.
        if (sky == 15) {
            return 15;
        }
        final int block = this.getBlockLightValue(pos, chunk);
        return Math.max(sky, block);
    }

    public LayerLightEventListener getSkyReader() {
        return this.skyReader;
    }

    public LayerLightEventListener getBlockReader() {
        return this.blockReader;
    }

    public boolean isClientSide() {
        return this.isClientSide;
    }

    public ChunkAccess getAnyChunkNow(final int chunkX, final int chunkZ) {
        if (this.world == null) {
            // empty world
            return null;
        }
        return ((ChunkSystemLevel)this.world).moonrise$getAnyChunkIfLoaded(chunkX, chunkZ);
    }

    // A block change can cross a chunk edge. Only touch resident sections, never load
    // terrain during shutdown or while handling a failed lighting task.
    public void youer$invalidateArea(final long key) {
        final int cx = CoordinateUtils.getChunkX(key);
        final int cz = CoordinateUtils.getChunkZ(key);
        for (int z = cz - 1; z <= cz + 1; ++z) {
            for (int x = cx - 1; x <= cx + 1; ++x) {
                ChunkAccess chunk = this.getAnyChunkNow(x, z);
                if (chunk instanceof net.minecraft.world.level.chunk.ImposterProtoChunk imposter) chunk = imposter.getWrapped();
                if (chunk == null) continue;
                if (x == cx && z == cz) {
                    chunk.youer$changeLightRevision();
                } else if (!chunk.isLightCorrect()) {
                    continue;
                }
                chunk.setLightCorrect(false);
                chunk.setUnsaved(true);
            }
        }
    }

    /** Called after halting the scheduler, also for a world closed without saving. */
    public void youer$invalidatePending() {
        if (this.lightQueue instanceof ServerLightQueue queue) {
            for (final var it = queue.chunkTasks.valueIterator(); it.hasNext();) {
                final var task = it.next();
                this.youer$invalidateArea(task.chunkCoordinate);
                // Only a successful cancellation gives us ownership of the callbacks.
                // A worker still active after a shutdown timeout drains its own queue.
                if (task.cancel()) {
                    queue.chunkTasks.remove(task.chunkCoordinate, task);
                    task.youer$finish(new java.util.concurrent.RejectedExecutionException("Light queue closed"));
                }
            }
        }
    }

    public boolean hasUpdates() {
        return !this.lightQueue.isEmpty();
    }

    public Level getWorld() {
        return this.world;
    }

    public LightChunkGetter getLightAccess() {
        return this.lightAccess;
    }

    public SkyStarLightEngine getSkyLightEngine() {
        if (this.cachedSkyPropagators == null) {
            return null;
        }
        final SkyStarLightEngine ret;
        synchronized (this.cachedSkyPropagators) {
            ret = this.cachedSkyPropagators.pollFirst();
        }

        if (ret == null) {
            return new SkyStarLightEngine(this.world);
        }
        return ret;
    }

    public void releaseSkyLightEngine(final SkyStarLightEngine engine) {
        if (this.cachedSkyPropagators == null) {
            return;
        }
        synchronized (this.cachedSkyPropagators) {
            this.cachedSkyPropagators.addFirst(engine);
        }
    }

    public BlockStarLightEngine getBlockLightEngine() {
        if (this.cachedBlockPropagators == null) {
            return null;
        }
        final BlockStarLightEngine ret;
        synchronized (this.cachedBlockPropagators) {
            ret = this.cachedBlockPropagators.pollFirst();
        }

        if (ret == null) {
            return new BlockStarLightEngine(this.world);
        }
        return ret;
    }

    public void releaseBlockLightEngine(final BlockStarLightEngine engine) {
        if (this.cachedBlockPropagators == null) {
            return;
        }
        synchronized (this.cachedBlockPropagators) {
            this.cachedBlockPropagators.addFirst(engine);
        }
    }

    public LightQueue.ChunkTasks blockChange(final BlockPos pos) {
        if (this.world == null || pos.getY() < WorldUtil.getMinBlockY(this.world) || pos.getY() > WorldUtil.getMaxBlockY(this.world)) { // empty world
            return null;
        }

        return this.lightQueue.queueBlockChange(pos);
    }

    public LightQueue.ChunkTasks sectionChange(final SectionPos pos, final boolean newEmptyValue) {
        if (this.world == null || pos.getY() < this.minSection || pos.getY() > this.maxSection) {
            return null;
        }

        return this.lightQueue.queueSectionChange(pos, newEmptyValue);
    }

    public void forceLoadInChunk(final ChunkAccess chunk, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.forceHandleEmptySectionChanges(this.lightAccess, chunk, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.forceHandleEmptySectionChanges(this.lightAccess, chunk, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void loadInChunk(final int chunkX, final int chunkZ, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.handleEmptySectionChanges(this.lightAccess, chunkX, chunkZ, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.handleEmptySectionChanges(this.lightAccess, chunkX, chunkZ, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void lightChunk(final ChunkAccess chunk, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.light(this.lightAccess, chunk, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.light(this.lightAccess, chunk, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void relightChunks(final Set<ChunkPos> chunks, final Consumer<ChunkPos> chunkLightCallback,
                              final IntConsumer onComplete) {
        this.relightChunks(chunks, chunkLightCallback, onComplete, true);
    }

    /** Explicit repairs deliver a single full packet after both passes and owner validation. */
    public void relightChunks(final Set<ChunkPos> chunks, final Consumer<ChunkPos> chunkLightCallback,
                              final IntConsumer onComplete, final boolean notifySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.relightChunks(this.lightAccess, chunks, blockEngine == null ? chunkLightCallback : null,
                        blockEngine == null ? onComplete : null, notifySections);
            }
            if (blockEngine != null) {
                blockEngine.relightChunks(this.lightAccess, chunks, chunkLightCallback, onComplete, notifySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void checkChunkEdges(final int chunkX, final int chunkZ) {
        this.checkSkyEdges(chunkX, chunkZ);
        this.checkBlockEdges(chunkX, chunkZ);
    }

    public void checkSkyEdges(final int chunkX, final int chunkZ) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
        }
    }

    public void checkBlockEdges(final int chunkX, final int chunkZ) {
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();
        try {
            if (blockEngine != null) {
                blockEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ);
            }
        } finally {
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void propagateChanges() {
        final LightQueue lightQueue = this.lightQueue;
        if (lightQueue instanceof ClientLightQueue clientLightQueue) {
            clientLightQueue.drainTasks();
        } // else: invalid usage, although we won't throw because mods...
    }

    public static abstract class LightQueue {

        protected final StarLightInterface lightInterface;

        public LightQueue(final StarLightInterface lightInterface) {
            this.lightInterface = lightInterface;
        }

        public abstract boolean isEmpty();

        public abstract ChunkTasks queueBlockChange(final BlockPos pos);

        public abstract ChunkTasks queueSectionChange(final SectionPos pos, final boolean newEmptyValue);

        public abstract ChunkTasks queueChunkSkylightEdgeCheck(final SectionPos pos, final ShortCollection sections);

        public abstract ChunkTasks queueChunkBlocklightEdgeCheck(final SectionPos pos, final ShortCollection sections);

        public static abstract class ChunkTasks implements Runnable {

            public final long chunkCoordinate;

            protected final StarLightInterface lightEngine;
            protected final LightQueue queue;
            protected final MultiThreadedQueue<Runnable> onComplete = new MultiThreadedQueue<>();
            protected volatile Throwable youer$failure;
            protected final Set<BlockPos> changedPositions = new HashSet<>();
            protected Boolean[] changedSectionSet;
            protected ChunkAccess coldOwner;
            protected ShortOpenHashSet queuedEdgeChecksSky;
            protected ShortOpenHashSet queuedEdgeChecksBlock;
            protected List<BooleanSupplier> lightTasks;

            public ChunkTasks(final long chunkCoordinate, final StarLightInterface lightEngine, final LightQueue queue) {
                this.chunkCoordinate = chunkCoordinate;
                this.lightEngine = lightEngine;
                this.queue = queue;
            }

            @Override
            public abstract void run();

            public void queueOrRunTask(final Runnable run) {
                if (!this.onComplete.add(run)) {
                    run.run();
                }
            }

            protected void addChangedPosition(final BlockPos pos) {
                this.changedPositions.add(pos.immutable());
            }

            protected void setChangedSection(final int y, final Boolean newEmptyValue) {
                if (this.changedSectionSet == null) {
                    this.changedSectionSet = new Boolean[this.lightEngine.maxSection - this.lightEngine.minSection + 1];
                }
                this.changedSectionSet[y - this.lightEngine.minSection] = newEmptyValue;
            }

            protected void addLightTask(final BooleanSupplier lightTask) {
                if (this.lightTasks == null) {
                    this.lightTasks = new ArrayList<>();
                }
                this.lightTasks.add(lightTask);
            }

            protected void addEdgeChecksSky(final ShortCollection values) {
                if (this.queuedEdgeChecksSky == null) {
                    this.queuedEdgeChecksSky = new ShortOpenHashSet(Math.max(8, values.size()));
                }
                this.queuedEdgeChecksSky.addAll(values);
            }

            protected void addEdgeChecksBlock(final ShortCollection values) {
                if (this.queuedEdgeChecksBlock == null) {
                    this.queuedEdgeChecksBlock = new ShortOpenHashSet(Math.max(8, values.size()));
                }
                this.queuedEdgeChecksBlock.addAll(values);
            }

            protected final void runTasks() {
                Throwable error = null;
                try {
                    this.runLighting();
                } catch (final RuntimeException | Error failure) {
                    error = failure;
                    if (this.lightEngine.world instanceof ServerLevel) {
                        this.lightEngine.youer$invalidateArea(this.chunkCoordinate);
                    }
                    throw failure;
                } finally {
                    this.youer$finish(error);
                }
            }

            protected final void youer$finish(final Throwable failure) {
                this.youer$failure = failure;
                // Includes the work ticket and save invalidations. A single failed
                // notification must never prevent the rest of the queue draining.
                Runnable completion;
                while ((completion = this.onComplete.pollOrBlockAdds()) != null) {
                    try {
                        completion.run();
                    } catch (final Throwable problem) {
                        com.mojang.logging.LogUtils.getLogger().error("Light completion failed at {}",
                                new ChunkPos(this.chunkCoordinate), problem);
                    }
                }
            }

            // An unlit disk owner cannot propagate incremental changes. Its block
            // states and auxiliary sources can still illuminate a resident neighbour.
            // Recompute only published block light in the existing radius-two task.
            private void refreshColdEdges(final BlockStarLightEngine engine, final int x, final int z) {
                ChunkAccess current = this.lightEngine.getAnyChunkNow(x, z);
                if (current instanceof net.minecraft.world.level.chunk.ImposterProtoChunk proxy) current = proxy.getWrapped();
                if (current != this.coldOwner) return;

                final ChunkSystemLevel level = (ChunkSystemLevel)this.lightEngine.world;
                final Set<ChunkPos> targets = new java.util.LinkedHashSet<>();
                // A LIGHT task queued on this same key runs before the edit.
                // A stale neighbour may then have propagated its old light back
                // into the newly lit source. Rebuild both sides from block state.
                if (current.isLightCorrect()) {
                    current.setUnsaved(true);
                    targets.add(current.getPos());
                }
                for (int dz = -1; dz <= 1; ++dz) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        if ((dx | dz) == 0) continue;
                        final ChunkAccess target = level.moonrise$getSpecificChunkIfLoaded(x + dx, z + dz, ChunkStatus.LIGHT);
                        if (target == null || !target.isLightCorrect()) continue;
                        target.setUnsaved(true);
                        targets.add(target.getPos());
                    }
                }
                if (!targets.isEmpty()) engine.relightChunks(this.lightEngine.getLightAccess(), targets, null, null);
            }

            private void runLighting() {
                if (this.lightTasks != null) {
                    for (final BooleanSupplier run : this.lightTasks) {
                        if (run.getAsBoolean()) {
                            break;
                        }
                    }
                }

                // A saved chunk may only have its edges checked by the LIGHT
                // task. Coalesced interior edits still have to propagate.
                if (!this.changedPositions.isEmpty() || this.changedSectionSet != null
                        || this.queuedEdgeChecksSky != null || this.queuedEdgeChecksBlock != null) {
                    final SkyStarLightEngine skyEngine = this.lightEngine.getSkyLightEngine();
                    final BlockStarLightEngine blockEngine = this.lightEngine.getBlockLightEngine();
                    try {
                        final long coordinate = this.chunkCoordinate;
                        final int chunkX = CoordinateUtils.getChunkX(coordinate);
                        final int chunkZ = CoordinateUtils.getChunkZ(coordinate);

                        final Set<BlockPos> positions = this.changedPositions;
                        final Boolean[] sectionChanges = this.changedSectionSet;

                        if (skyEngine != null && (!positions.isEmpty() || sectionChanges != null)) {
                            skyEngine.blocksChangedInChunk(this.lightEngine.getLightAccess(), chunkX, chunkZ, positions, sectionChanges);
                        }
                        if (blockEngine != null && (!positions.isEmpty() || sectionChanges != null)) {
                            blockEngine.blocksChangedInChunk(this.lightEngine.getLightAccess(), chunkX, chunkZ, positions, sectionChanges);
                        }

                        if (blockEngine != null && this.coldOwner != null) {
                            this.refreshColdEdges(blockEngine, chunkX, chunkZ);
                        }

                        if (skyEngine != null && this.queuedEdgeChecksSky != null) {
                            skyEngine.checkChunkEdges(this.lightEngine.getLightAccess(), chunkX, chunkZ, this.queuedEdgeChecksSky);
                        }
                        if (blockEngine != null && this.queuedEdgeChecksBlock != null) {
                            blockEngine.checkChunkEdges(this.lightEngine.getLightAccess(), chunkX, chunkZ, this.queuedEdgeChecksBlock);
                        }
                    } finally {
                        this.lightEngine.releaseSkyLightEngine(skyEngine);
                        this.lightEngine.releaseBlockLightEngine(blockEngine);
                    }
                }
            }
        }
    }

    public static final class ClientLightQueue extends LightQueue {

        private final Long2ObjectLinkedOpenHashMap<ClientChunkTasks> chunkTasks = new Long2ObjectLinkedOpenHashMap<>();

        public ClientLightQueue(final StarLightInterface lightInterface) {
            super(lightInterface);
        }

        @Override
        public synchronized boolean isEmpty() {
            return this.chunkTasks.isEmpty();
        }

        // must hold synchronized lock on this object
        private ClientChunkTasks getOrCreate(final long key) {
            return this.chunkTasks.computeIfAbsent(key, (final long keyInMap) -> {
                return new ClientChunkTasks(keyInMap, ClientLightQueue.this.lightInterface, ClientLightQueue.this);
            });
        }

        @Override
        public synchronized ClientChunkTasks queueBlockChange(final BlockPos pos) {
            final ClientChunkTasks tasks = this.getOrCreate(CoordinateUtils.getChunkKey(pos));
            tasks.addChangedPosition(pos);
            return tasks;
        }

        @Override
        public synchronized ClientChunkTasks queueSectionChange(final SectionPos pos, final boolean newEmptyValue) {
            final ClientChunkTasks tasks = this.getOrCreate(CoordinateUtils.getChunkKey(pos));

            tasks.setChangedSection(pos.getY(), Boolean.valueOf(newEmptyValue));

            return tasks;
        }

        @Override
        public synchronized ClientChunkTasks queueChunkSkylightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ClientChunkTasks tasks = this.getOrCreate(CoordinateUtils.getChunkKey(pos));

            tasks.addEdgeChecksSky(sections);

            return tasks;
        }

        @Override
        public synchronized ClientChunkTasks queueChunkBlocklightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ClientChunkTasks tasks = this.getOrCreate(CoordinateUtils.getChunkKey(pos));

            tasks.addEdgeChecksBlock(sections);

            return tasks;
        }

        public synchronized ClientChunkTasks removeFirstTask() {
            if (this.chunkTasks.isEmpty()) {
                return null;
            }
            return this.chunkTasks.removeFirst();
        }

        public void drainTasks() {
            ClientChunkTasks task;
            while ((task = this.removeFirstTask()) != null) {
                task.runTasks();
            }
        }

        public static final class ClientChunkTasks extends ChunkTasks {

            public ClientChunkTasks(final long chunkCoordinate, final StarLightInterface lightEngine, final ClientLightQueue queue) {
                super(chunkCoordinate, lightEngine, queue);
            }

            @Override
            public void run() {
                this.runTasks();
            }
        }
    }

    public static final class ServerLightQueue extends LightQueue {

        private final ConcurrentLong2ReferenceChainedHashTable<ServerChunkTasks> chunkTasks = new ConcurrentLong2ReferenceChainedHashTable<>();

        private final java.util.concurrent.atomic.AtomicLong workIds = new java.util.concurrent.atomic.AtomicLong();

        public ServerLightQueue(final StarLightInterface lightInterface) {
            super(lightInterface);
        }

        public java.util.concurrent.CompletableFuture<Void> youer$await(final int x, final int z) {
            final var bridge = ((ServerLevel)this.lightInterface.world).getChunkSource().youerRequests;
            final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(x, z));
            if (bridge.isClosed()) return bridge.track();
            final var repair = bridge.waitForRepair(x, z, task != null);
            if (repair != null) {
                if (task != null) task.queueOrRunTask(() -> repair.updateFinished(task.youer$failure));
                return repair;
            }
            if (task == null) return java.util.concurrent.CompletableFuture.completedFuture(null);
            final var result = bridge.<Void>track();
            if (result.isDone()) return result;
            task.queueOrRunTask(() -> {
                // A dependent stage can synchronously wait for another light task in
                // this radius. Never execute it while the worker still owns the radius.
                if (!result.isDone()) java.util.concurrent.CompletableFuture.runAsync(() -> {
                    final Throwable failure = task.youer$failure;
                    if (failure == null) result.complete(null);
                    else result.completeExceptionally(failure);
                });
            });
            return result;
        }

        // Block and sky updates can span an edge. On a concurrent save, write
        // a relightable snapshot and let the next normal save persist the result.
        public boolean youer$canSave(final ChunkAccess chunk) {
            if (this.chunkTasks.isEmpty()) return true;
            final ChunkPos pos = chunk.getPos();
            for (int z = pos.z - 1; z <= pos.z + 1; ++z) {
                for (int x = pos.x - 1; x <= pos.x + 1; ++x) {
                    final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(x, z));
                    if (task != null) {
                        task.queueOrRunTask(() -> chunk.setUnsaved(true));
                        return false;
                    }
                }
            }
            return true;
        }

        public void lowerPriority(final int chunkX, final int chunkZ, final Priority priority) {
            final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            if (task != null) {
                task.lowerPriority(priority);
            }
        }

        public void setPriority(final int chunkX, final int chunkZ, final Priority priority) {
            final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            if (task != null) {
                task.setPriority(priority);
            }
        }

        public void raisePriority(final int chunkX, final int chunkZ, final Priority priority) {
            final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            if (task != null) {
                task.raisePriority(priority);
            }
        }

        public Priority getPriority(final int chunkX, final int chunkZ) {
            final ServerChunkTasks task = this.chunkTasks.get(CoordinateUtils.getChunkKey(chunkX, chunkZ));
            if (task != null) {
                return task.getPriority();
            }

            return Priority.COMPLETING;
        }

        @Override
        public boolean isEmpty() {
            if (!this.chunkTasks.isEmpty()) return false;
            final var source = ((ServerLevel)this.lightInterface.world).getChunkSource();
            return source == null || source.youerRequests == null || !source.youerRequests.hasRepairs();
        }

        @Override
        public ServerChunkTasks queueBlockChange(final BlockPos pos) {
            return queueUpdate(CoordinateUtils.getChunkKey(pos), pos, 0, false, null);
        }

        public void queueColdChange(final ChunkAccess owner, final BlockPos pos) {
            queueUpdate(CoordinateUtils.getChunkKey(owner.getPos()), pos, 0, false, owner);
        }

        @Override
        public ServerChunkTasks queueSectionChange(final SectionPos pos, final boolean newEmptyValue) {
            return queueUpdate(CoordinateUtils.getChunkKey(pos), null, pos.getY(), newEmptyValue, null);
        }

        private ServerChunkTasks queueUpdate(final long key, final BlockPos block, final int section, final boolean empty,
                                             final ChunkAccess coldOwner) {
            final ServerLevel level = (ServerLevel)this.lightInterface.world;
            final var source = level.getChunkSource();
            final var bridge = source.youerRequests;
            final boolean worker = !level.getServer().isSameThread();
            if (worker ? !bridge.enterLightUpdate() : bridge.isClosed()) {
                this.lightInterface.youer$invalidateArea(key);
                return null;
            }
            try {
                final ServerChunkTasks task = this.chunkTasks.compute(key, (position, previous) -> {
                    final ServerChunkTasks current = previous == null || previous.running
                            ? new ServerChunkTasks(position, this.lightInterface, this) : previous;
                    // A valid persisted owner can take incremental changes in
                    // place. It still needs the lower, non-activating ticket.
                    if (coldOwner != null && !coldOwner.isLightCorrect()) current.coldOwner = coldOwner;
                    if (block != null) current.addChangedPosition(block);
                    else current.setChangedSection(section, Boolean.valueOf(empty));
                    return current;
                });
                if (task.markTicketAdded()) {
                    // The submitter that wins the ticket also publishes the task.
                    // Another update may already have joined the same task.
                    final Long id = Long.valueOf(this.workIds.getAndIncrement());
                    final ChunkPos pos = new ChunkPos(key);
                    // LIGHT and FULL have equal ticket levels. A halo-only change
                    // must not activate a saved source or fire a chunk load event.
                    final int radius = coldOwner == null ? REGION_LIGHT_TICKET_LEVEL : COLD_LIGHT_TICKET_LEVEL;
                    source.addRegionTicket(CHUNK_WORK_TICKET, pos, radius, id);
                    task.queueOrRunTask(() -> source.removeRegionTicket(CHUNK_WORK_TICKET, pos, radius, id));
                    task.schedule();
                }
                return task;
            } finally {
                if (worker) bridge.exitLightUpdate();
            }
        }

        public ServerChunkTasks queueChunkLightTask(final ChunkPos pos, final BooleanSupplier lightTask, final Priority priority) {
            final ServerChunkTasks ret = this.chunkTasks.compute(CoordinateUtils.getChunkKey(pos), (final long keyInMap, ServerChunkTasks valueInMap) -> {
                if (valueInMap == null || valueInMap.running) {
                    valueInMap = new ServerChunkTasks(
                            keyInMap, ServerLightQueue.this.lightInterface, ServerLightQueue.this, priority
                    );
                }

                valueInMap.addLightTask(lightTask);

                return valueInMap;
            });

            ret.schedule();

            return ret;
        }

        @Override
        public ServerChunkTasks queueChunkSkylightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ServerChunkTasks ret = this.chunkTasks.compute(CoordinateUtils.getChunkKey(pos), (final long keyInMap, ServerChunkTasks valueInMap) -> {
                if (valueInMap == null || valueInMap.running) {
                    valueInMap = new ServerChunkTasks(
                            keyInMap, ServerLightQueue.this.lightInterface, ServerLightQueue.this
                    );
                }

                valueInMap.addEdgeChecksSky(sections);

                return valueInMap;
            });

            ret.schedule();

            return ret;
        }

        @Override
        public ServerChunkTasks queueChunkBlocklightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ServerChunkTasks ret = this.chunkTasks.compute(CoordinateUtils.getChunkKey(pos), (final long keyInMap, ServerChunkTasks valueInMap) -> {
                if (valueInMap == null || valueInMap.running) {
                    valueInMap = new ServerChunkTasks(
                            keyInMap, ServerLightQueue.this.lightInterface, ServerLightQueue.this
                    );
                }

                valueInMap.addEdgeChecksBlock(sections);

                return valueInMap;
            });

            ret.schedule();

            return ret;
        }

        public static final class ServerChunkTasks extends ChunkTasks {

            // Written and read inside the per-key compute. Once claimed, incoming
            // changes go to a successor on the same radius-serialised queue.
            private boolean running;
            private final AtomicBoolean ticketAdded = new AtomicBoolean();
            private final PrioritisedExecutor.PrioritisedTask task;

            public ServerChunkTasks(final long chunkCoordinate, final StarLightInterface lightEngine,
                                    final ServerLightQueue queue) {
                this(chunkCoordinate, lightEngine, queue, Priority.NORMAL);
            }

            public ServerChunkTasks(final long chunkCoordinate, final StarLightInterface lightEngine,
                                    final ServerLightQueue queue, final Priority priority) {
                super(chunkCoordinate, lightEngine, queue);
                this.task = ((ChunkSystemServerLevel)(ServerLevel)lightEngine.getWorld()).moonrise$getChunkTaskScheduler().radiusAwareScheduler.createTask(
                        CoordinateUtils.getChunkX(chunkCoordinate), CoordinateUtils.getChunkZ(chunkCoordinate),
                        ((ChunkSystemChunkStatus)ChunkStatus.LIGHT).moonrise$getWriteRadius(), this, priority
                );
            }

            public boolean markTicketAdded() {
                return !this.ticketAdded.get() && !this.ticketAdded.getAndSet(true);
            }

            public void schedule() {
                this.task.queue();
            }

            public boolean cancel() {
                return this.task.cancel();
            }

            public Priority getPriority() {
                return this.task.getPriority();
            }

            public void lowerPriority(final Priority priority) {
                this.task.lowerPriority(priority);
            }

            public void setPriority(final Priority priority) {
                this.task.setPriority(priority);
            }

            public void raisePriority(final Priority priority) {
                this.task.raisePriority(priority);
            }

            @Override
            public void run() {
                final ServerLightQueue queue = (ServerLightQueue)this.queue;
                queue.chunkTasks.compute(this.chunkCoordinate, (key, current) -> {
                    if (current != this) throw new IllegalStateException("Lost queued light task at " + key);
                    this.running = true;
                    return this;
                });
                try {
                    this.runTasks();
                } finally {
                    queue.chunkTasks.remove(this.chunkCoordinate, this);
                }
            }
        }
    }
}
