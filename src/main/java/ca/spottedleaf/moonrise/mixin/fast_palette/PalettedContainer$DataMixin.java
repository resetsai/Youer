// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.fast_palette;

import ca.spottedleaf.moonrise.patches.fast_palette.FastPaletteData;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(PalettedContainer.Data.class)
abstract class PalettedContainer$DataMixin<T> implements FastPaletteData<T> {

    @Unique
    private T[] moonrise$raw;

    @Override
    public final T[] moonrise$getPalette() {
        return this.moonrise$raw;
    }

    @Override
    public final void moonrise$setPalette(final T[] palette) {
        this.moonrise$raw = palette;
    }
}
