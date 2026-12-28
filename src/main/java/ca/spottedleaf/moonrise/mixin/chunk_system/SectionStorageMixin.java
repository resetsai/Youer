// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.chunk_system;

import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.ChunkSystemPoiManager;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

@Mixin(SectionStorage.class)
abstract class SectionStorageMixin {
    @Shadow
    @Final
    private SimpleRegionStorage simpleRegionStorage;

    // PoiManager inherits this implementation. Mod-owned section stores keep their own worker,
    // error reporter, data fixer and lifetime, without implementing the Moonrise POI contract.
    public final RegionFileStorage moonrise$getRegionStorage() {
        return this.simpleRegionStorage.worker.storage;
    }

    @Redirect(
            method = "tryRead",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/SimpleRegionStorage;read(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;")
    )
    private CompletableFuture<Optional<CompoundTag>> redirectRead(final SimpleRegionStorage instance, final ChunkPos pos) {
        if (!(this instanceof ChunkSystemPoiManager poi)) return instance.read(pos);
        try {
            return CompletableFuture.completedFuture(Optional.ofNullable(poi.moonrise$read(pos.x, pos.z)));
        } catch (final IOException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Inject(
            method = "readColumn(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/resources/RegistryOps;Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At("HEAD")
    )
    private void checkColumnOwner(final CallbackInfo ci) {
        if (this instanceof ChunkSystemPoiManager) {
            throw new IllegalStateException("Only the chunk system can load POI sections");
        }
    }

    @Redirect(
            method = "writeColumn(Lnet/minecraft/world/level/ChunkPos;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/SimpleRegionStorage;write(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Ljava/util/concurrent/CompletableFuture;")
    )
    private CompletableFuture<Void> redirectWrite(final SimpleRegionStorage instance, final ChunkPos pos, final CompoundTag tag) {
        if (!(this instanceof ChunkSystemPoiManager poi)) return instance.write(pos, tag);
        try {
            poi.moonrise$write(pos.x, pos.z, tag);
            return CompletableFuture.completedFuture(null);
        } catch (final IOException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Redirect(
            method = "close",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/SimpleRegionStorage;close()V")
    )
    private void redirectClose(final SimpleRegionStorage instance) throws IOException {
        if (this instanceof ChunkSystemPoiManager poi) poi.moonrise$close();
        else instance.close();
    }
}
