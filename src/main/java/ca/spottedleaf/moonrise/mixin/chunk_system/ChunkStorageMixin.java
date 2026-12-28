// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.chunk_system;

import ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemChunkStorage;
import com.mohistmc.youer.chunk.ChunkMapWorker;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.levelgen.structure.LegacyStructureDataHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import java.nio.file.Path;

@Mixin(ChunkStorage.class)
abstract class ChunkStorageMixin implements ChunkSystemChunkStorage {
    @Shadow
    @Final
    public IOWorker worker;

    // Construct exactly one owner for each directory. A standalone mod store retains vanilla I/O.
    @Redirect(method = "<init>", at = @At(value = "NEW", target = "net/minecraft/world/level/chunk/storage/IOWorker"))
    private IOWorker youer$createWorker(final RegionStorageInfo info, final Path path, final boolean sync) {
        return (Object)this instanceof ChunkMap map ? new ChunkMapWorker(map, info, path, sync) : new IOWorker(info, path, sync);
    }

    @Override
    public final RegionFileStorage moonrise$getRegionStorage() {
        return this.worker.storage;
    }

    /**
     * @reason Legacy data is accessed by multiple threads, and so it should be synchronised correctly.
     *         The initialisation code is oddly initialised correctly, but not the actual accesses after.
     * @author Spottedleaf
     */
    @Redirect(
            method = "upgradeChunkTagCB",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/structure/LegacyStructureDataHandler;updateFromLegacy(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private CompoundTag synchroniseLegacyDataUpgrade(final LegacyStructureDataHandler instance, final CompoundTag compoundTag) {
        synchronized (instance) {
            return instance.updateFromLegacy(compoundTag);
        }
    }

    /**
     * @reason Legacy data is accessed by multiple threads, and so it should be synchronised correctly.
     *         The initialisation code is oddly initialised correctly, but not the actual accesses after.
     * @author Spottedleaf
     */
    @Redirect(
            method = "handleLegacyStructureIndex",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/structure/LegacyStructureDataHandler;removeIndex(J)V"
            )
    )
    private void synchroniseLegacyDataWrite(final LegacyStructureDataHandler instance,
                                            final long pos) {
        synchronized (instance) {
            instance.removeIndex(pos);
        }
    }
}
