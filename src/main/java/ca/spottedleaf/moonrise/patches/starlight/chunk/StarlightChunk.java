// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.starlight.chunk;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;

public interface StarlightChunk {

    // Preserve entries already observed by an early mod callback. A fresh owner
    // can supply unfilled slots that the decoder fills only after full validation.
    default SWMRNibbleArray[] youer$copyForLightLoad(final boolean sky, final int count) {
        return (sky ? this.starlight$getSkyNibbles() : this.starlight$getBlockNibbles()).clone();
    }

    public SWMRNibbleArray[] starlight$getBlockNibbles();
    public void starlight$setBlockNibbles(final SWMRNibbleArray[] nibbles);

    public SWMRNibbleArray[] starlight$getSkyNibbles();
    public void starlight$setSkyNibbles(final SWMRNibbleArray[] nibbles);

    public boolean[] starlight$getSkyEmptinessMap();
    public void starlight$setSkyEmptinessMap(final boolean[] emptinessMap);

    public boolean[] starlight$getBlockEmptinessMap();
    public void starlight$setBlockEmptinessMap(final boolean[] emptinessMap);
}
