// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.server;

public interface ChunkSystemMinecraftServer {

    public void moonrise$setChunkSystemCrash(final Throwable throwable);

    public void moonrise$executeMidTickTasks();

}
