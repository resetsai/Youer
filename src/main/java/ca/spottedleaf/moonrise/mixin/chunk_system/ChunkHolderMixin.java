// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.chunk_system;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.player.ChunkSystemServerPlayer;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader.PlayerChunkLoaderData;
import net.minecraft.server.network.PlayerChunkSender;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Mixin(ChunkHolder.class)
abstract class ChunkHolderMixin extends GenerationChunkHolder implements ChunkSystemChunkHolder {

    @Shadow
    @Final
    private ChunkHolder.PlayerProvider playerProvider;

    public ChunkHolderMixin(ChunkPos chunkPos) {
        super(chunkPos);
    }

    @Unique
    private NewChunkHolder newChunkHolder;

    @Unique
    private final ReferenceList<ServerPlayer> playersSentChunkTo = new ReferenceList<>(EMPTY_PLAYER_ARRAY);

    @Unique
    private boolean isMarkedDirtyForPlayers;

    @Unique
    private ChunkMap getChunkMap() {
        return (ChunkMap)this.playerProvider;
    }

    @Override
    public final NewChunkHolder moonrise$getRealChunkHolder() {
        return this.newChunkHolder;
    }

    @Override
    public final void moonrise$setRealChunkHolder(final NewChunkHolder newChunkHolder) {
        this.newChunkHolder = newChunkHolder;
    }

    @Override
    public final void moonrise$addReceivedChunk(final ServerPlayer player) {
        if (!this.playersSentChunkTo.add(player)) {
            throw new IllegalStateException("Already sent chunk " + this.pos + " in world '" + WorldUtil.getWorldName(this.getChunkMap().level) + "' to player " + player);
        }
    }

    @Override
    public final void moonrise$removeReceivedChunk(final ServerPlayer player) {
        if (!this.playersSentChunkTo.remove(player)) {
            throw new IllegalStateException("Already sent chunk " + this.pos + " in world '" + WorldUtil.getWorldName(this.getChunkMap().level) + "' to player " + player);
        }
    }

    @Override
    public final boolean moonrise$hasChunkBeenSent() {
        return this.playersSentChunkTo.size() != 0;
    }

    @Override
    public final boolean moonrise$hasChunkBeenSent(final ServerPlayer to) {
        return this.playersSentChunkTo.contains(to);
    }

    @Override
    public final void youer$refresh(final LevelChunk chunk) {
        final int count = this.playersSentChunkTo.size();
        if (count == 0) return;
        // Capture loader identities before any getUpdateTag hook. Such hooks can synchronously
        // change both the recipient list and the player's world, even twice in a single call.
        final ServerPlayer[] players = this.playersSentChunkTo.getRawDataUnchecked();
        final PlayerChunkLoaderData first = ((ChunkSystemServerPlayer)players[0]).moonrise$getChunkLoader();
        final PlayerChunkLoaderData[] others = count == 1 ? null : new PlayerChunkLoaderData[count - 1];
        for (int i = 1; i < count; ++i) {
            others[i - 1] = ((ChunkSystemServerPlayer)players[i]).moonrise$getChunkLoader();
        }
        final var packet = PlayerChunkSender.youer$prepareChunk(this.getChunkMap().level, chunk);
        if (first != null) first.youer$sendRefresh(this, chunk, packet);
        for (int i = 1; i < count; ++i) {
            final PlayerChunkLoaderData viewer = others[i - 1];
            if (viewer != null) viewer.youer$sendRefresh(this, chunk, packet);
        }
    }

    @Override
    public final List<ServerPlayer> moonrise$getPlayers(final boolean onlyOnWatchDistanceEdge) {
        final List<ServerPlayer> ret = new ArrayList<>(this.playersSentChunkTo.size());
        final ServerPlayer[] raw = this.playersSentChunkTo.getRawDataUnchecked();
        for (int i = 0, len = this.playersSentChunkTo.size(); i < len; ++i) {
            final ServerPlayer player = raw[i];
            if (onlyOnWatchDistanceEdge && !((ChunkSystemServerLevel)this.getChunkMap().level).moonrise$getPlayerChunkLoader().isChunkSent(player, this.pos.x, this.pos.z, onlyOnWatchDistanceEdge)) {
                continue;
            }
            ret.add(player);
        }

        return ret;
    }

    @Override
    public final boolean moonrise$isMarkedDirtyForPlayers() {
        return this.isMarkedDirtyForPlayers;
    }

    @Override
    public final void moonrise$markDirtyForPlayers(final boolean value) {
        this.isMarkedDirtyForPlayers = value;
    }

    @Unique
    private static final ServerPlayer[] EMPTY_PLAYER_ARRAY = new ServerPlayer[0];

    @Unique
    private static final CompletableFuture<ChunkResult<LevelChunk>> youer$UNLOADED =
            com.mohistmc.youer.chunk.MoonriseBridge.completed(ChunkHolder.UNLOADED_LEVEL_CHUNK);

    @Shadow
    private volatile CompletableFuture<ChunkResult<LevelChunk>> fullChunkFuture;

    @Override
    public final void youer$forgetReadyChunk() {
        this.fullChunkFuture = null;
        this.sendSync = null;
    }

    @Unique
    private CompletableFuture<ChunkResult<LevelChunk>> youer$observe(final FullChunkStatus status) {
        final NewChunkHolder holder = this.newChunkHolder;
        if (holder == null || !holder.youer$canObserve(status)) return youer$UNLOADED;
        final LevelChunk ready = holder.youer$readyChunk(status);
        if (ready == null) return holder.youer$observePending(status);

        // Pollers commonly use getNow once per tick. Cache the completed result
        // alone, never the readiness decision or a mutable outstanding request.
        final CompletableFuture<ChunkResult<LevelChunk>> cached = this.fullChunkFuture;
        if (cached != null && !cached.isCompletedExceptionally()) {
            final ChunkResult<LevelChunk> value = cached.getNow(null);
            if (value != null && value.orElse(null) == ready) return cached;
        }
        final CompletableFuture<ChunkResult<LevelChunk>> result = com.mohistmc.youer.chunk.MoonriseBridge.completed(ChunkResult.of(ready));
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()) this.fullChunkFuture = result;
        return result;
    }

    /**
     * @author Youer
     * @reason Expose BLOCK_TICKING status without scheduling a new load.
     */
    @Overwrite
    public CompletableFuture<ChunkResult<LevelChunk>> getTickingChunkFuture() {
        return this.youer$observe(FullChunkStatus.BLOCK_TICKING);
    }

    /**
     * @author Youer
     * @reason Expose ENTITY_TICKING status without scheduling a new load.
     */
    @Overwrite
    public CompletableFuture<ChunkResult<LevelChunk>> getEntityTickingChunkFuture() {
        return this.youer$observe(FullChunkStatus.ENTITY_TICKING);
    }

    /**
     * @author Youer
     * @reason Expose FULL status without scheduling a new load.
     */
    @Overwrite
    public CompletableFuture<ChunkResult<LevelChunk>> getFullChunkFuture() {
        return this.youer$observe(FullChunkStatus.FULL);
    }

    /**
     * @reason Route to new chunk holder
     * @author Spottedleaf
     */
    @Overwrite
    public LevelChunk getTickingChunk() {
        if (this.newChunkHolder.isTickingReady()) {
            if (this.newChunkHolder.getCurrentChunk() instanceof LevelChunk levelChunk) {
                return levelChunk;
            } // else: race condition: chunk unload
        }
        return null;
    }

    @Shadow
    private volatile CompletableFuture<?> sendSync;

    @Override
    public final boolean youer$canSend() {
        final CompletableFuture<?> dependency = this.sendSync;
        return dependency == null || dependency.isDone();
    }

    /**
     * @reason Keep send dependencies observable without giving the caller control of the shared gate.
     * @author Youer
     */
    @Overwrite
    public CompletableFuture<?> getSendSyncFuture() {
        return this.getChunkMap().level.getChunkSource().youerRequests.sendView(this.sendSync);
    }

    @Unique
    private boolean isRadiusLoaded(final int radius) {
        final ChunkHolderManager manager = ((ChunkSystemServerLevel)this.getChunkMap().level).moonrise$getChunkTaskScheduler()
                .chunkHolderManager;
        final ChunkPos pos = this.pos;
        final int chunkX = pos.x;
        final int chunkZ = pos.z;
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dx = -radius; dx <= radius; ++dx) {
                if ((dx | dz) == 0) {
                    continue;
                }

                final NewChunkHolder holder = manager.getChunkHolder(dx + chunkX, dz + chunkZ);

                if (holder == null || !holder.isFullChunkReady()) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * @reason Chunk sending may now occur for non-ticking chunks, provided that both the 1 radius neighbours are FULL
     *         and post-processing is ran.
     * @author Spottedleaf
     */
    @Overwrite
    public LevelChunk getChunkToSend() {
        return this.youer$canSend() ? this.youer$getBroadcastChunk() : null;
    }

    // Existing viewers must continue receiving block and light changes while
    // an unrelated initial send is waiting for its dependencies.
    @Override
    public final LevelChunk youer$getBroadcastChunk() {
        final LevelChunk ret = this.moonrise$getFullChunk();
        if (ret != null && this.isRadiusLoaded(1)) {
            return ret;
        }
        return null;
    }

    @Override
    public final LevelChunk moonrise$getFullChunk() {
        if (this.newChunkHolder.isFullChunkReady()) {
            if (this.newChunkHolder.getCurrentChunk() instanceof LevelChunk levelChunk) {
                return levelChunk;
            } // else: race condition: chunk unload
        }
        return null;
    }

    /**
     * @reason Chunk system is not built on futures anymore, unloading is now checked via {@link NewChunkHolder#isSafeToUnload()}
     *         while holding chunk system locks.
     * @author Spottedleaf
     */
    @Overwrite
    public CompletableFuture<ChunkAccess> getSaveSyncFuture() {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason Chunk system is not built on futures anymore
     * @author Spottedleaf
     */
    @Overwrite
    public boolean isReadyForSaving() {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason Chunk system is not built on futures anymore
     * @author Spottedleaf
     */
    @Overwrite
    public void addSaveDependency(final CompletableFuture<?> completableFuture) {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason need to reroute getTickingChunk to the broadcast chunk, as we do not bring all sent chunks to ticking
     * @author Spottedleaf
     */
    @Redirect(
            method = "blockChanged",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder;getTickingChunk()Lnet/minecraft/world/level/chunk/LevelChunk;")
    )
    private LevelChunk redirectBlockUpdate(final ChunkHolder instance) {
        if (this.playersSentChunkTo.size() == 0) {
            // no players to sent to, so don't need to update anything
            return null;
        }
        final LevelChunk ret = this.youer$getBroadcastChunk();

        if (ret != null) {
            ((ChunkSystemServerLevel)this.getChunkMap().level).moonrise$addUnsyncedChunk((ChunkHolder)(Object)this);
            return ret;
        }

        return ret;
    }

    /**
     * @reason need to reroute getTickingChunk to the broadcast chunk, as we do not bring all sent chunks to ticking
     * @author Spottedleaf
     */
    @Redirect(
            method = "sectionLightChanged",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder;getTickingChunk()Lnet/minecraft/world/level/chunk/LevelChunk;"
            )
    )
    private LevelChunk redirectLightUpdate(final ChunkHolder instance) {
        if (this.playersSentChunkTo.size() == 0) {
            // no players to sent to, so don't need to update anything
            return null;
        }
        final LevelChunk ret = this.youer$getBroadcastChunk();

        if (ret != null) {
            ((ChunkSystemServerLevel)this.getChunkMap().level).moonrise$addUnsyncedChunk((ChunkHolder)(Object)this);
            return ret;
        }

        return ret;
    }

    /**
     * @reason Redirect player retrieval to the sent player list, as we do not maintain the Vanilla hook
     * @author Spottedleaf
     */
    @Redirect(
            method = "broadcastChanges",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder$PlayerProvider;getPlayers(Lnet/minecraft/world/level/ChunkPos;Z)Ljava/util/List;")
    )
    private List<ServerPlayer> redirectPlayerRetrieval(final ChunkHolder.PlayerProvider instance, final ChunkPos chunkPos,
                                                       final boolean onlyOnWatchDistanceEdge) {
        return this.moonrise$getPlayers(onlyOnWatchDistanceEdge);
    }

    /**
     * @reason Combine dependencies only for chunks that need to wait before their initial send.
     * @author Youer
     */
    @Overwrite
    public void addSendDependency(final CompletableFuture<?> dependency) {
        java.util.Objects.requireNonNull(dependency);
        synchronized (this) {
            final CompletableFuture<?> previous = this.sendSync;
            this.sendSync = previous == null || previous.isDone() ? dependency : CompletableFuture.allOf(previous, dependency);
        }
    }

    /**
     * @reason Route to new chunk holder
     * @author Spottedleaf
     */
    @Overwrite
    public int getTicketLevel() {
        return this.newChunkHolder.getTicketLevel();
    }

    /**
     * @reason NeoForge mailbox messages read a live ticket level when the sorter dequeues them.
     * @author Youer
     */
    @Overwrite
    public int getQueueLevel() {
        final NewChunkHolder holder = this.newChunkHolder;
        return holder == null ? ChunkLevel.MAX_LEVEL + 1 : Math.clamp(holder.getTicketLevel(), 0, ChunkLevel.MAX_LEVEL + 1);
    }

    /**
     * @reason Use ticket system to control ticket levels
     * @author Spottedleaf
     * @see net.minecraft.server.level.ServerChunkCache#addRegionTicket(TicketType, ChunkPos, int, Object)
     */
    @Overwrite
    public void setTicketLevel(int i) {
        // don't throw, this is called during construction of ChunkHolder
    }

    /**
     * @reason Chunk system is not built on futures anymore
     * @author Spottedleaf
     */
    @Overwrite
    public void scheduleFullChunkPromotion(final ChunkMap chunkMap,
                                            final CompletableFuture<ChunkResult<LevelChunk>> completableFuture,
                                            final Executor executor, final FullChunkStatus fullChunkStatus) {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason Chunk system is not built on futures anymore
     * @author Spottedleaf
     */
    @Overwrite
    public void demoteFullChunk(final ChunkMap chunkMap, final FullChunkStatus fullChunkStatus) {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason Chunk system hooks for ticket level updating now in {@link NewChunkHolder#processTicketLevelUpdate(List, List)}
     * @author Spottedleaf
     */
    @Overwrite
    public void updateFutures(final ChunkMap chunkMap, final Executor executor) {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason New chunk system has no equivalent, as chunks should be saved according to their dirty flag to ensure
     *         that all unsaved data is not lost.
     * @author Spottedleaf
     */
    @Overwrite
    public boolean wasAccessibleSinceLastSave() {
        throw new UnsupportedOperationException();
    }

    /**
     * @reason New chunk system has no equivalent, as chunks should be saved according to their dirty flag to ensure
     *         that all unsaved data is not lost.
     * @author Spottedleaf
     */
    @Overwrite
    public void refreshAccessibility() {
        throw new UnsupportedOperationException();
    }
}
