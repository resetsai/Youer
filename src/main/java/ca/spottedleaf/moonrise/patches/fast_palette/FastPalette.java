// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.fast_palette;

public interface FastPalette<T> {

    public default T[] moonrise$getRawPalette(final FastPaletteData<T> src) {
        return null;
    }

}
