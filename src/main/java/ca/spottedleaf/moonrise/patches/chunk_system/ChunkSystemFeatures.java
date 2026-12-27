// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system;

import net.minecraft.world.level.chunk.ChunkAccess;

public final class ChunkSystemFeatures {

    public static boolean forceNoSave(final ChunkAccess chunk) {
        return chunk instanceof net.minecraft.world.level.chunk.LevelChunk level && level.mustNotSave;
    }

    public static boolean supportsAsyncChunkDeserialization() {
        // as it stands, the current problem with supporting this in Moonrise is that we are unsure that any mods
        // hooking into ChunkSerializer#read() are thread-safe to call
        return false;
    }

    private ChunkSystemFeatures() {}
}
