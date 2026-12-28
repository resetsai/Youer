// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.neoforge;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import io.papermc.paper.configuration.GlobalConfiguration;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.entity.PartEntity;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.ChunkDataEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import java.util.List;
import java.util.function.Predicate;

public final class NeoForgeHooks implements PlatformHooks {

    @Override
    public String getBrand() {
        return "Youer";
    }

    @Override
    public boolean isModLoaded(final String modId) {
        final ModList modList = ModList.get();
        if (modList == null) {
            return LoadingModList.get().getModFileById(modId) != null;
        }
        return modList.isLoaded(modId);
    }

    @Override
    public int getLightEmission(final BlockState blockState, final BlockGetter world, final BlockPos pos) {
        return blockState.getLightEmission(world, pos);
    }

    @Override
    public Predicate<BlockState> maybeHasLightEmission() {
        return (final BlockState state) -> {
            return state.hasDynamicLightEmission() || state.getLightEmission(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) != 0;
        };
    }

    @Override
    public void onExplosion(final Level world, final Explosion explosion, final List<Entity> possiblyAffecting, final double diameter) {
        EventHooks.onExplosionDetonate(world, explosion, possiblyAffecting, diameter);
    }

    @Override
    public Vec3 modifyExplosionKnockback(final Level world, final Explosion explosion, final Entity entity, final Vec3 original) {
        return EventHooks.getExplosionKnockback(world, explosion, entity, original);
    }

    @Override
    public boolean hasCurrentlyLoadingChunk() {
        return true;
    }

    @Override
    public LevelChunk getCurrentlyLoadingChunk(final GenerationChunkHolder holder) {
        return holder.currentlyLoading;
    }

    @Override
    public void setCurrentlyLoading(final GenerationChunkHolder holder, final LevelChunk levelChunk) {
        holder.currentlyLoading = levelChunk;
    }

    @Override
    public void chunkFullStatusComplete(final LevelChunk newChunk, final ProtoChunk original) {
        NeoForge.EVENT_BUS.post(new ChunkEvent.Load(newChunk, !(original instanceof ImposterProtoChunk)));
    }

    @Override
    public boolean allowAsyncTicketUpdates() {
        return false;
    }

    @Override
    public void onChunkHolderTicketChange(final ServerLevel world, final NewChunkHolder holder, final int oldLevel, final int newLevel) {
        EventHooks.fireChunkTicketLevelUpdated(
            world, CoordinateUtils.getChunkKey(holder.chunkX, holder.chunkZ),
            oldLevel, newLevel, holder.vanillaChunkHolder
        );
    }

    @Override
    public void chunkUnloadFromWorld(final LevelChunk chunk) {
        NeoForge.EVENT_BUS.post(new ChunkEvent.Unload(chunk));
    }

    @Override
    public CompoundTag chunkSyncSave(final ServerLevel world, final ChunkAccess chunk, final CompoundTag data) {
        return ChunkDataEvent.Save.postAndSnapshot(chunk, world, data);
    }

    @Override
    public void onChunkWatch(final ServerLevel world, final LevelChunk chunk, final ServerPlayer player) {
        EventHooks.fireChunkWatch(player, chunk, world);
    }

    @Override
    public void onChunkUnWatch(final ServerLevel world, final ChunkPos chunk, final ServerPlayer player) {
        EventHooks.fireChunkUnWatch(player, chunk, world);
    }

    private static ServerLevel partIndex(final Level world) {
        // Respect custom level implementations. Only the tick thread owns the cache.
        return world.getClass() == ServerLevel.class && ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()
                ? (ServerLevel)world : null;
    }

    private static boolean tracked(final ServerLevel server, final Level world, final List<PartEntity<?>> snapshot,
                                   final PartEntity<?> part) {
        if (server != null) {
            return server.youer$snapshotParts() == snapshot || server.getEntityOrPart(part.getId()) == part;
        }
        for (final PartEntity<?> live : world.getPartEntities()) {
            if (live == part) return true;
        }
        return false;
    }

    @Override
    public void addToGetEntities(final Level world, final Entity entity, final AABB boundingBox, final Predicate<? super Entity> predicate,
                                 final List<Entity> into) {
        final var parts = world.getPartEntities();
        if (parts.isEmpty()) return;
        final ServerLevel server = partIndex(world);
        final List<PartEntity<?>> snapshot = server == null ? List.copyOf(parts) : server.youer$snapshotParts();
        for (int i = 0; i < snapshot.size(); ++i) {
            final PartEntity<?> part = snapshot.get(i);
            if (part != entity && part.getBoundingBox().intersects(boundingBox) && tracked(server, world, snapshot, part)
                    && (predicate == null || predicate.test(part) && tracked(server, world, snapshot, part))) {
                into.add(part);
            }
        }
    }

    @Override
    public <T extends Entity> void addToGetEntities(final Level world, final EntityTypeTest<Entity, T> entityTypeTest, final AABB boundingBox,
                                                    final Predicate<? super T> predicate, final List<? super T> into, final int maxCount) {
        if (into.size() >= maxCount) return;
        final var parts = world.getPartEntities();
        if (parts.isEmpty()) return;
        final ServerLevel server = partIndex(world);
        final List<PartEntity<?>> snapshot = server == null ? List.copyOf(parts) : server.youer$snapshotParts();
        final boolean limited = maxCount != Integer.MAX_VALUE;
        for (int i = 0; i < snapshot.size(); ++i) {
            final PartEntity<?> part = snapshot.get(i);
            if (!tracked(server, world, snapshot, part)) continue;
            final T casted = entityTypeTest == null ? (T)part : entityTypeTest.tryCast(part);
            if (limited && into.size() >= maxCount) return;
            if (casted == null || !casted.getBoundingBox().intersects(boundingBox) || !tracked(server, world, snapshot, part)) continue;
            final boolean accepted = predicate == null || predicate.test(casted);
            if (limited && into.size() >= maxCount) return;
            if (accepted && tracked(server, world, snapshot, part)) {
                into.add(casted);
                if (limited && into.size() >= maxCount) return;
            }
        }
    }

    @Override
    public void entityMove(final Entity entity, final long oldSection, final long newSection) {
        CommonHooks.onEntityEnterSection(entity, oldSection, newSection);
    }

    @Override
    public boolean screenEntity(final ServerLevel world, final Entity entity, final boolean fromDisk, final boolean event) {
        if (event && (com.mohistmc.youer.feature.entitylimits.EntityLimitsConfig.INSTANCE.canSpawn(entity)
                || (!fromDisk && com.mohistmc.youer.feature.entitylimits.EntityLimitsConfig.INSTANCE.canSpawnInChunk(entity))
                || com.mohistmc.youer.feature.ban.bans.BanEntity.check(entity))) return false;
        if (event && NeoForge.EVENT_BUS.post(new EntityJoinLevelEvent(entity, entity.level(), fromDisk)).isCanceled()) {
            return false;
        }
        return true;
    }

    @Override
    public boolean configFixMC224294() {
        return false;
    }

    @Override
    public boolean configAutoConfigSendDistance() {
        return GlobalConfiguration.get().chunkLoadingAdvanced.autoConfigSendDistance;
    }

    @Override
    public double configPlayerMaxLoadRate() {
        return GlobalConfiguration.get().chunkLoadingBasic.playerMaxChunkLoadRate;
    }

    @Override
    public double configPlayerMaxGenRate() {
        return GlobalConfiguration.get().chunkLoadingBasic.playerMaxChunkGenerateRate;
    }

    @Override
    public double configPlayerMaxSendRate() {
        return GlobalConfiguration.get().chunkLoadingBasic.playerMaxChunkSendRate;
    }

    @Override
    public int configPlayerMaxConcurrentLoads() {
        return GlobalConfiguration.get().chunkLoadingAdvanced.playerMaxConcurrentChunkLoads;
    }

    @Override
    public int configPlayerMaxConcurrentGens() {
        return GlobalConfiguration.get().chunkLoadingAdvanced.playerMaxConcurrentChunkGenerates;
    }

    private static final Integer AUTO_SAVE_LIMIT = Integer.getInteger("youer.maxAutoSaveChunksPerTick");

    @Override
    public long configAutoSaveInterval(final ServerLevel world) {
        return world.paperConfig().chunks.autoSaveInterval.value();
    }

    @Override
    public int configMaxAutoSavePerTick(final ServerLevel world) {
        return AUTO_SAVE_LIMIT == null ? world.paperConfig().chunks.maxAutoSaveChunksPerTick : AUTO_SAVE_LIMIT;
    }

    @Override
    public boolean configFixMC159283() {
        return false;
    }
}
