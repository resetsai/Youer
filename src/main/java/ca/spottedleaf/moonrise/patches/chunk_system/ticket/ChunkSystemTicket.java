// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.ticket;

public interface ChunkSystemTicket<T> {

    public long moonrise$getRemoveDelay();

    public void moonrise$setRemoveDelay(final long removeDelay);

}
