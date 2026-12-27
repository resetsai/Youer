// From Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.storage;

import net.minecraft.world.level.chunk.storage.RegionFileStorage;

public interface ChunkSystemChunkStorage {

    public RegionFileStorage moonrise$getRegionStorage();

}
