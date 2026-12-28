// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.starlight.chunk;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelChunk.class)
abstract class LevelChunkMixin implements StarlightChunk {

    /**
     * Copies the nibble data from the protochunk.
     * TODO since this is a constructor inject, check for new constructors on update.
     */
    @Inject(
            method = "<init>(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;)V",
            at = @At("TAIL")
    )
    public void onTransitionToFull(ServerLevel serverLevel, ProtoChunk protoChunk, LevelChunk.PostLoadProcessor postLoadProcessor, CallbackInfo ci) {
        final LevelChunk owner = (LevelChunk)(Object)this;
        owner.youer$deferLightSave = protoChunk.youer$deferLightSave;
        owner.youer$lightRevision = protoChunk.youer$lightRevision;
        owner.youer$seenLight = protoChunk.youer$seenLight;
        this.starlight$setBlockNibbles(((StarlightChunk)protoChunk).starlight$getBlockNibbles());
        this.starlight$setSkyNibbles(((StarlightChunk)protoChunk).starlight$getSkyNibbles());
        this.starlight$setSkyEmptinessMap(((StarlightChunk)protoChunk).starlight$getSkyEmptinessMap());
        this.starlight$setBlockEmptinessMap(((StarlightChunk)protoChunk).starlight$getBlockEmptinessMap());
    }

    /**
     * @reason Maintain an opt-in vanilla sky source view
     * @author Spottedleaf
     */
    @Redirect(
            method = "setBlockState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/ChunkSkyLightSources;update(Lnet/minecraft/world/level/BlockGetter;III)Z"
            )
    )
    private boolean updateExistingSources(final ChunkSkyLightSources instance, final BlockGetter blockGetter,
                                     final int x, final int y, final int z) {
        return instance != null && instance.update(blockGetter, x, y, z);
    }
}
