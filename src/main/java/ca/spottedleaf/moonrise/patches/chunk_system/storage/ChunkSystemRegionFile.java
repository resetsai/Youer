// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.chunk_system.storage;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import java.io.IOException;

public interface ChunkSystemRegionFile {

    public MoonriseRegionFileIO.RegionDataController.WriteData moonrise$startWrite(final CompoundTag data, final ChunkPos pos) throws IOException;

    /** Close only finishes compression. The caller commits the buffer after successful encoding. */
    default MoonriseRegionFileIO.RegionDataController.WriteData youer$encode(final CompoundTag data, final ChunkPos pos) throws IOException {
        var encoded = this.moonrise$startWrite(data, pos);
        try (var output = encoded.output()) {
            NbtIo.write(data, output);
        }
        return encoded;
    }
}
