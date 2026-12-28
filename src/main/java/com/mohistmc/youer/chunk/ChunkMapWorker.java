package com.mohistmc.youer.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.Util;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.jetbrains.annotations.Nullable;

/** The public worker and the region scheduler share one set of channels and one write queue. */
public final class ChunkMapWorker extends IOWorker {
    private final ChunkMap map;

    public ChunkMapWorker(ChunkMap map, RegionStorageInfo info, Path folder, boolean sync) {
        super(info, folder, sync);
        this.map = map;
    }

    @Override
    public boolean isOldChunkAround(ChunkPos pos, int radius) {
        // Moonrise can check the resident blending data without scanning neighboring region files.
        return true;
    }

    @Override
    public CompletableFuture<Optional<CompoundTag>> loadAsync(ChunkPos pos) {
        return map.read(pos);
    }

    @Override
    public CompletableFuture<Void> store(ChunkPos pos, @Nullable CompoundTag tag) {
        return map.write(pos, tag);
    }

    @Override
    public CompletableFuture<Void> scanChunk(ChunkPos pos, StreamTagVisitor visitor) {
        return loadAsync(pos).thenAccept(data -> data.ifPresent(tag -> tag.acceptAsRoot(visitor)));
    }

    private void flush(boolean sync) throws IOException {
        MoonriseRegionFileIO.flush(map.level, RegionFileType.CHUNK_DATA);
        if (sync) storage.flush();
    }

    @Override
    public CompletableFuture<Void> synchronize(boolean sync) {
        return CompletableFuture.runAsync(() -> {
            try {
                flush(sync);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }, Util.ioPool());
    }

    @Override
    public void close() throws IOException {
        // A caller can release its view, but only the world's shutdown path closes the shared files.
        if (!((ChunkSystemServerLevel)map.level).moonrise$getChunkTaskScheduler().hasShutdown()) flush(true);
    }
}
