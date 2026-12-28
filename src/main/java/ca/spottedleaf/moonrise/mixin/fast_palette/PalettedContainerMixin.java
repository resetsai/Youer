// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.fast_palette;

import ca.spottedleaf.moonrise.patches.fast_palette.FastPalette;
import ca.spottedleaf.moonrise.patches.fast_palette.FastPaletteData;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PalettedContainer.class)
abstract class PalettedContainerMixin<T> implements PaletteResize<T>, PalettedContainerRO<T> {

    @Shadow
    public volatile PalettedContainer.Data<T> data;

    @Unique
    private void updateData(final PalettedContainer.Data<T> data) {
        if (data != null) {
            ((FastPaletteData<T>)(Object)data).moonrise$setPalette(
                    ((FastPalette<T>)data.palette()).moonrise$getRawPalette((FastPaletteData<T>)(Object)data)
            );
        }
    }


    /**
     * @reason Hook to update raw palette data on object construction
     * @author Spottedleaf
     */
    @Inject(
            // cannot use `<init>*` due to https://github.com/FabricMC/tiny-remapper/issues/137
            method = {
                "<init>(Lnet/minecraft/core/IdMap;Lnet/minecraft/world/level/chunk/PalettedContainer$Strategy;Lnet/minecraft/world/level/chunk/PalettedContainer$Configuration;Lnet/minecraft/util/BitStorage;Ljava/util/List;)V",
                "<init>(Lnet/minecraft/core/IdMap;Lnet/minecraft/world/level/chunk/PalettedContainer$Strategy;Lnet/minecraft/world/level/chunk/PalettedContainer$Data;)V",
                "<init>(Lnet/minecraft/core/IdMap;Ljava/lang/Object;Lnet/minecraft/world/level/chunk/PalettedContainer$Strategy;)V"
            },
            at = @At(
                    value = "RETURN"
            ),
            require = 3 // Require matching all 3 constructors
    )
    private void constructorHook(final CallbackInfo ci) {
        this.updateData(this.data);
    }

    /**
     * @reason Hook to update raw palette data on palette resize
     * @author Spottedleaf
     */
    @Inject(
            method = "onResize",
            at = @At(
                    value = "RETURN"
            )
    )
    private void resizeHook(final CallbackInfoReturnable<Integer> cir) {
        this.updateData(this.data);
    }

    /**
     * @reason Hook to update raw palette data on clientside read
     * @author Spottedleaf
     */
    @Inject(
            method = "read",
            at = @At(
                    value = "RETURN"
            )
    )
    private void readHook(final CallbackInfo ci) {
        this.updateData(this.data);
    }

    @Unique
    private T readPaletteSlow(final PalettedContainer.Data<T> data, final int paletteIdx) {
        return data.palette().valueFor(paletteIdx);
    }

    @Unique
    private T readPalette(final PalettedContainer.Data<T> data, final int paletteIdx) {
        final T[] palette = ((FastPaletteData<T>)(Object)data).moonrise$getPalette();
        if (palette == null) {
            return this.readPaletteSlow(data, paletteIdx);
        }

        final T ret = palette[paletteIdx];
        if (ret == null) {
            throw new IllegalArgumentException("Palette index out of bounds");
        }
        return ret;
    }

    /**
     * @reason Replace palette read with optimised version
     * @author Spottedleaf
     */
    @Overwrite
    public T getAndSet(final int index, final T value) {
        final int paletteIdx = this.data.palette().idFor(value);
        final PalettedContainer.Data<T> data = this.data;
        final int prev = data.storage().getAndSet(index, paletteIdx);
        return this.readPalette(data, prev);
    }

    /**
     * @reason Replace palette read with optimised version
     * @author Spottedleaf
     */
    @Overwrite
    public T get(final int index) {
        final PalettedContainer.Data<T> data = this.data;
        final BitStorage storage = data.storage();
        if (storage.getClass() == SimpleBitStorage.class && storage.getBits() == 4
                && index >= 0 && index < storage.getSize()) {
            // Sixteen non-straddling IDs per word. Shifts of longs use only
            // the low six bits. Leave validation and other layouts to BitStorage.
            final long word = storage.getRaw()[index >>> 4];
            return this.readPalette(data, (int)(word >>> (index << 2)) & 15);
        }
        return this.readPalette(data, storage.get(index));
    }
}
