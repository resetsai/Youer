// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.ticks;

public interface ChunkSystemLevelChunkTicks {

    public boolean moonrise$isDirty(final long tick);

    public void moonrise$clearDirty();

}
