package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData;
import io.papermc.paper.configuration.GlobalConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

final class RegionCacheTest {
    private static ChunkPos pos(int index) {
        return new ChunkPos(index * 32 - 1, -33);
    }

    private static CompoundTag value(int index) {
        var tag = new CompoundTag();
        tag.putInt("value", 100 + index);
        return tag;
    }

    static void verify(ServerLevel level) {
        var misc = GlobalConfiguration.get().misc;
        int previous = misc.regionFileCacheSize;
        try (var storage = new RegionFileStorage(new RegionStorageInfo("probe", level.dimension(), "chunk"),
                Files.createTempDirectory(Path.of("."), "cache-"), false)) {
            var cache = (ChunkSystemRegionFileStorage) (Object) storage;
            misc.regionFileCacheSize = 8;
            ChunkPos first = pos(0);
            if (storage.read(first) != null || !cache.moonrise$doesRegionFileNotExistNoIO(first.x, first.z)
                    || !storage.regionCache.isEmpty()) throw new AssertionError("Created a missing region");
            for (int i = 0; i < 8; ++i) storage.write(pos(i), value(i));
            if (cache.moonrise$doesRegionFileNotExistNoIO(first.x, first.z) || storage.regionCache.size() != 8) {
                throw new AssertionError("Stale missing region or wrong initial limit");
            }

            misc.regionFileCacheSize = 4;
            if (storage.getRegionFile(first) != cache.moonrise$getRegionFileIfLoaded(first.x, first.z)
                    || storage.regionCache.size() != 4) throw new AssertionError("Cache did not shrink on access");
            var absent = pos(20);
            storage.write(absent, null);
            if (cache.moonrise$getRegionFileIfExists(absent.x, absent.z) != null || storage.regionCache.size() != 4) {
                throw new AssertionError("A miss evicted a valid region");
            }
            for (int i = 0; i < 8; ++i) {
                var p = pos(i);
                if (cache.moonrise$getRegionFileIfExists(p.x, p.z) == null || storage.regionCache.size() != 4) {
                    throw new AssertionError("Existing read ignored the limit");
                }
            }

            nestedWrite(storage, cache, 0);
            if (storage.regionCache.size() != 4) throw new AssertionError("Released regions stayed pinned");
            for (int i = 0; i < 8; ++i) {
                if (!value(i < 6 ? i + 10 : i).equals(storage.read(pos(i)))) {
                    throw new AssertionError("Lost write to region " + i);
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            misc.regionFileCacheSize = previous;
        }
    }

    static void closing(ServerLevel level) {
        try {
            var info = new RegionStorageInfo("probe", level.dimension(), "close");
            var directory = Files.createTempDirectory(Path.of("."), "close-");
            var pos = pos(0);
            try (var storage = new RegionFileStorage(info, directory, false)) {
                storage.write(pos, value(1));
                var broken = new CompoundTag() {
                    @Override
                    public void write(java.io.DataOutput output) throws IOException {
                        output.writeInt(7);
                        throw new IOException("injected partial encoding");
                    }
                };
                try {
                    storage.write(pos, broken);
                    throw new AssertionError("Partial write reported success");
                } catch (IOException expected) {
                    if (!"injected partial encoding".equals(expected.getMessage())) throw expected;
                }

                var cache = (ChunkSystemRegionFileStorage) (Object) storage;
                var other = pos(1);
                var closed = new CompletableFuture<Void>();
                var data = cache.moonrise$startWrite(other.x, other.z, value(2));
                cache.moonrise$finishWrite(other.x, other.z, new WriteData(data.input(), data.result(), data.output(), file -> {
                    try {
                        storage.close();
                        throw new AssertionError("Closed from inside a write");
                    } catch (IOException expected) {
                        if (!expected.getMessage().contains("reentrant")) throw expected;
                    }
                    closed.completeAsync(() -> {
                        try {
                            storage.close();
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                        return null;
                    });
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    for (;;) {
                        try {
                            storage.getRegionFile(pos);
                        } catch (IOException closing) {
                            if (!closing.getMessage().contains("closed")) throw closing;
                            break;
                        }
                        if (System.nanoTime() >= deadline) throw new AssertionError("Storage did not seal");
                        java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                    }
                    if (closed.isDone()) throw new AssertionError("Closed an active writer");
                    data.write().run(file);
                }));
                closed.orTimeout(10, TimeUnit.SECONDS).join();
                if (!storage.regionCache.isEmpty()) throw new AssertionError("Retained closed files");
                try {
                    storage.read(pos);
                    throw new AssertionError("Reopened a closed region");
                } catch (IOException expected) {
                    if (!expected.getMessage().contains("closed")) throw expected;
                }
            }
            try (var reopened = new RegionFileStorage(info, directory, false)) {
                if (!value(1).equals(reopened.read(pos)) || !value(2).equals(reopened.read(pos(1)))) {
                    throw new AssertionError("Partial encoding or close race damaged the last complete record");
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static void workers(ServerLevel level, boolean write) {
        var map = level.getChunkSource().chunkMap;
        var worker = map.worker;
        var controller = MoonriseRegionFileIO.getControllerFor(level, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA);
        if (worker.storage != controller.getCache() || worker != map.chunkScanner()
                || worker.storageInfo() != map.storageInfo()) throw new AssertionError("Split terrain storage");

        var first = new ChunkPos(-239, -177);
        var second = new ChunkPos(first.x + 1, first.z);
        try (var mod = new ChunkStorage(new RegionStorageInfo("probe", level.dimension(), "private"),
                Path.of("probe-private"), level.getServer().getFixerUpper(), false)) {
            if (mod.worker == null || mod.worker.storage == worker.storage || mod.chunkScanner() != mod.worker) {
                throw new AssertionError("Missing or shared standalone storage");
            }
            if (write) {
                if (worker.storage.read(first) != null || map.read(second).orTimeout(10, TimeUnit.SECONDS).join().isPresent()) {
                    throw new AssertionError("Unexpected region");
                }
                var tag = value(7);
                tag.putInt("xPos", first.x);
                tag.putInt("zPos", first.z);
                tag.putString("Status", "minecraft:empty");
                var save = worker.store(first, tag);
                tag.putInt("value", -1);
                save.orTimeout(10, TimeUnit.SECONDS).join();
                var other = tag.copy();
                other.putInt("xPos", second.x);
                other.putInt("value", 108);
                map.write(second, other).orTimeout(10, TimeUnit.SECONDS).join();
                worker.synchronize(true).orTimeout(10, TimeUnit.SECONDS).join();
                mod.write(first, value(9)).orTimeout(10, TimeUnit.SECONDS).join();
                mod.flushWorker();
            }
            var visitor = new net.minecraft.nbt.visitors.CollectFields(
                    new net.minecraft.nbt.visitors.FieldSelector(net.minecraft.nbt.IntTag.TYPE, "value"));
            worker.scanChunk(first, visitor).orTimeout(10, TimeUnit.SECONDS).join();
            if (!(visitor.getResult() instanceof CompoundTag result) || result.getInt("value") != 107
                    || worker.storage.read(first).getInt("value") != 107
                    || worker.loadAsync(second).orTimeout(10, TimeUnit.SECONDS).join().orElseThrow().getInt("value") != 108
                    || !value(9).equals(mod.read(first).orTimeout(10, TimeUnit.SECONDS).join().orElseThrow())) {
                throw new AssertionError("Inconsistent worker data");
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void nestedWrite(RegionFileStorage storage, ChunkSystemRegionFileStorage cache, int i) throws IOException {
        ChunkPos p = pos(i);
        WriteData data = cache.moonrise$startWrite(p.x, p.z, value(i + 10));
        cache.moonrise$finishWrite(p.x, p.z, new WriteData(data.input(), data.result(), data.output(), file -> {
            if (i < 5) {
                nestedWrite(storage, cache, i + 1);
            } else {
                if (storage.regionCache.size() != 6) throw new AssertionError("Active regions evicted");
                CompletableFuture.runAsync(() -> {
                    try {
                        for (int other = 8; other < 16; ++other) storage.write(pos(other), value(other));
                        if (!value(i).equals(storage.read(p))) throw new AssertionError("Concurrent read failed");
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }).orTimeout(10, TimeUnit.SECONDS).join();
            }
            if (cache.moonrise$getRegionFileIfLoaded(p.x, p.z) != file) throw new AssertionError("Lost active channel");
            data.write().run(file);
        }));
    }
}
