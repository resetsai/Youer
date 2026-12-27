// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.fast_palette;

public interface FastPaletteData<T> {

    public T[] moonrise$getPalette();

    public void moonrise$setPalette(final T[] palette);

}
