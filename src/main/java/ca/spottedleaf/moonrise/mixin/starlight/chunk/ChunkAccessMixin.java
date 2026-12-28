// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.starlight.chunk;

import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ChunkAccess.class)
abstract class ChunkAccessMixin implements StarlightChunk {

    @Shadow
    @Final
    protected LevelHeightAccessor levelHeightAccessor;

    @Shadow
    protected ChunkSkyLightSources skyLightSources;

    // A promoted chunk or a restored layer normally receives its final array before
    // the first read. Do not populate a throwaway array in the base constructor.
    @Unique
    private final Object youer$lightInit = new Object();

    @Unique
    private volatile SWMRNibbleArray[] blockNibbles;

    @Unique
    private volatile SWMRNibbleArray[] skyNibbles;

    @Unique
    private volatile boolean[] skyEmptinessMap;

    @Unique
    private volatile boolean[] blockEmptinessMap;

    @Unique
    private SWMRNibbleArray[] youer$emptyLayer(final boolean sky) {
        synchronized (this.youer$lightInit) {
            SWMRNibbleArray[] current = sky ? this.skyNibbles : this.blockNibbles;
            if (current == null) {
                current = StarLightEngine.getFilledEmptyLight(this.levelHeightAccessor);
                if (sky) this.skyNibbles = current;
                else this.blockNibbles = current;
            }
            return current;
        }
    }

    @Override
    public SWMRNibbleArray[] youer$copyForLightLoad(final boolean sky, final int count) {
        final SWMRNibbleArray[] current = sky ? this.skyNibbles : this.blockNibbles;
        return current == null ? new SWMRNibbleArray[count] : current.clone();
    }

    @Override
    public SWMRNibbleArray[] starlight$getBlockNibbles() {
        final SWMRNibbleArray[] current = this.blockNibbles;
        return current != null ? current : this.youer$emptyLayer(false);
    }

    @Override
    public void starlight$setBlockNibbles(final SWMRNibbleArray[] nibbles) {
        synchronized (this.youer$lightInit) {
            this.blockNibbles = nibbles;
        }
    }

    @Override
    public SWMRNibbleArray[] starlight$getSkyNibbles() {
        final SWMRNibbleArray[] current = this.skyNibbles;
        return current != null ? current : this.youer$emptyLayer(true);
    }

    @Override
    public void starlight$setSkyNibbles(final SWMRNibbleArray[] nibbles) {
        synchronized (this.youer$lightInit) {
            this.skyNibbles = nibbles;
        }
    }

    @Override
    public boolean[] starlight$getSkyEmptinessMap() {
        return this.skyEmptinessMap;
    }

    @Override
    public void starlight$setSkyEmptinessMap(final boolean[] emptinessMap) {
        this.skyEmptinessMap = emptinessMap;
    }

    @Override
    public boolean[] starlight$getBlockEmptinessMap() {
        return this.blockEmptinessMap;
    }

    @Override
    public void starlight$setBlockEmptinessMap(final boolean[] emptinessMap) {
        this.blockEmptinessMap = emptinessMap;
    }

    /**
     * @author Youer
     * @reason Preserve the public vanilla height view without allocating it for Starlight itself.
     */
    @Overwrite
    public ChunkSkyLightSources getSkyLightSources() {
        synchronized (this.youer$lightInit) {
            if (this.skyLightSources == null) {
                final ChunkSkyLightSources sources = new ChunkSkyLightSources(this.levelHeightAccessor);
                this.skyLightSources = sources;
                try {
                    sources.fillFrom((ChunkAccess)(Object)this);
                } catch (final RuntimeException | Error failure) {
                    this.skyLightSources = null;
                    throw failure;
                }
            }
            return this.skyLightSources;
        }
    }

    /**
     * @reason Refill the compatibility view only if a caller requested it
     * @author Spottedleaf
     */
    @Redirect(
            method = "initializeLightSources",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/ChunkSkyLightSources;fillFrom(Lnet/minecraft/world/level/chunk/ChunkAccess;)V"
            )
    )
    private void fillExistingSources(final ChunkSkyLightSources instance, final ChunkAccess chunkAccess) {
        if (instance != null) instance.fillFrom(chunkAccess);
    }
}
