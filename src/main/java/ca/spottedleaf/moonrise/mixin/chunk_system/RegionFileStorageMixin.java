// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.chunk_system;

import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile;
import ca.spottedleaf.moonrise.patches.chunk_system.util.stream.ExternalChunkStreamMarker;
import com.mohistmc.youer.chunk.RegionFileCache;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.ExceptionCollector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import java.io.DataInputStream;
import java.io.IOException;

@Mixin(RegionFileStorage.class)
abstract class RegionFileStorageMixin implements ChunkSystemRegionFileStorage, AutoCloseable {

    @Shadow
    @Final
    private Long2ObjectLinkedOpenHashMap<RegionFile> regionCache;

    @Shadow
    @Final
    private RegionFileCache youer$regionFiles;

    @Override
    public final boolean moonrise$doesRegionFileNotExistNoIO(final int chunkX, final int chunkZ) {
        return this.youer$regionFiles.missing(chunkX, chunkZ);
    }

    @Override
    public final RegionFile moonrise$getRegionFileIfLoaded(final int chunkX, final int chunkZ) {
        return this.youer$regionFiles.loaded(chunkX, chunkZ);
    }

    @Override
    public final RegionFile moonrise$getRegionFileIfExists(final int chunkX, final int chunkZ) throws IOException {
        return this.youer$regionFiles.open(chunkX, chunkZ, false);
    }

    @Override
    public final MoonriseRegionFileIO.RegionDataController.WriteData moonrise$startWrite(
            final int chunkX, final int chunkZ, final CompoundTag compound
    ) throws IOException {
        if (compound == null) {
            return new MoonriseRegionFileIO.RegionDataController.WriteData(
                    compound, MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE,
                    null, null
            );
        }

        final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        final RegionFile regionFile = this.youer$regionFiles.open(chunkX, chunkZ, true);

        // note: not required to keep regionfile loaded after this call, as the write param takes a regionfile as input
        // (and, the regionfile parameter is unused for writing until the write call)
        final MoonriseRegionFileIO.RegionDataController.WriteData writeData = ((ChunkSystemRegionFile)regionFile).moonrise$startWrite(compound, pos);

        try {
            NbtIo.write(compound, writeData.output());
        } finally {
            writeData.output().close();
        }

        return writeData;
    }

    @Override
    public final void moonrise$finishWrite(
            final int chunkX, final int chunkZ, final MoonriseRegionFileIO.RegionDataController.WriteData writeData
    ) throws IOException {
        final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        final boolean delete = writeData.result() == MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE;
        final RegionFile regionFile = this.youer$regionFiles.acquire(chunkX, chunkZ, !delete);
        if (regionFile == null) return;
        try {
            if (delete) regionFile.clear(pos);
            else writeData.write().run(regionFile);
        } finally {
            this.youer$regionFiles.release(regionFile);
        }
    }

    @Override
    public final MoonriseRegionFileIO.RegionDataController.ReadData moonrise$readData(
            final int chunkX, final int chunkZ
    ) throws IOException {
        final RegionFile regionFile = this.youer$regionFiles.acquire(chunkX, chunkZ, false);
        final DataInputStream input;
        if (regionFile == null) {
            input = null;
        } else {
            // Internal reads return detached buffers. External reads own a separate file stream.
            final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
            try {
                input = regionFile.getChunkDataInputStream(pos);
                if (input == null && regionFile.hasChunk(pos)) {
                    throw new IOException("Unreadable allocated chunk " + pos);
                }
            } finally {
                this.youer$regionFiles.release(regionFile);
            }
        }
        if (input == null) {
            return new MoonriseRegionFileIO.RegionDataController.ReadData(
                    MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.NO_DATA, null, null
            );
        }

        final MoonriseRegionFileIO.RegionDataController.ReadData ret = new MoonriseRegionFileIO.RegionDataController.ReadData(
                MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA, input, null
        );

        if (!(input instanceof ExternalChunkStreamMarker)) {
            // internal stream, which is fully read
            return ret;
        }

        final CompoundTag syncRead = this.moonrise$finishRead(chunkX, chunkZ, ret);

        if (syncRead == null) {
            throw new IOException("Unreadable external chunk " + new ChunkPos(chunkX, chunkZ));
        }

        return new MoonriseRegionFileIO.RegionDataController.ReadData(
                MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.SYNC_READ, null, syncRead
        );
    }

    @Override
    public final CompoundTag moonrise$finishRead(
            final int chunkX, final int chunkZ, final MoonriseRegionFileIO.RegionDataController.ReadData readData
    ) throws IOException {
        try {
            return NbtIo.read(readData.input());
        } finally {
            readData.input().close();
        }
    }

    /**
     * @reason Make this method thread-safe
     * @author Spottedleaf
     */
    @Override
    @Overwrite
    public void close() throws IOException {
        synchronized (this) {
            final ExceptionCollector<IOException> exceptionCollector = new ExceptionCollector<>();
            for (final RegionFile regionFile : this.regionCache.values()) {
                try {
                    regionFile.close();
                } catch (final IOException ex) {
                    exceptionCollector.add(ex);
                }
            }

            exceptionCollector.throwIfPresent();
        }
    }

    /**
     * @reason Make this method thread-safe
     * @author Spottedleaf
     */
    @Overwrite
    public void flush() throws IOException {
        synchronized (this) {
            final ExceptionCollector<IOException> exceptionCollector = new ExceptionCollector<>();
            for (final RegionFile regionFile : this.regionCache.values()) {
                try {
                    regionFile.flush();
                } catch (final IOException ex) {
                    exceptionCollector.add(ex);
                }
            }

            exceptionCollector.throwIfPresent();
        }
    }
}
