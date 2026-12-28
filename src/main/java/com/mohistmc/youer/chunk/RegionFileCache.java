package com.mohistmc.youer.chunk;

import io.papermc.paper.configuration.GlobalConfiguration;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import net.minecraft.FileUtil;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/**
 * Shared by synchronous storage and Moonrise I/O. Use the same monitor as
 * storage flush and close, but do not serialize I/O to unrelated regions.
 * Negative lookups follow Moonrise's bounded non-existing region cache.
 */
public final class RegionFileCache {
    private static final int MISSING_LIMIT = 4096;
    private final RegionFileStorage owner;
    private final Long2ObjectLinkedOpenHashMap<RegionFile> files;
    private final LongLinkedOpenHashSet missing = new LongLinkedOpenHashSet();
    private final Reference2IntOpenHashMap<RegionFile> users = new Reference2IntOpenHashMap<>(4);
    private final RegionStorageInfo info;
    private final Path folder;
    private final boolean sync;

    public RegionFileCache(RegionFileStorage owner, Long2ObjectLinkedOpenHashMap<RegionFile> files,
                           RegionStorageInfo info, Path folder, boolean sync) {
        this.owner = owner;
        this.files = files;
        this.info = info;
        this.folder = folder;
        this.sync = sync;
    }

    private static int limit() {
        GlobalConfiguration config = GlobalConfiguration.get();
        var misc = config == null ? null : config.misc;
        return misc == null ? 256 : Math.max(4, misc.regionFileCacheSize);
    }

    private static long key(int x, int z) {
        return ChunkPos.asLong(x >> 5, z >> 5);
    }

    public boolean missing(int x, int z) {
        long key = key(x, z);
        synchronized (missing) {
            if (!missing.contains(key)) return false;
            missing.addAndMoveToFirst(key);
            return true;
        }
    }

    public RegionFile loaded(int x, int z) {
        synchronized (owner) {
            return files.getAndMoveToFirst(key(x, z));
        }
    }

    // Never close a channel in use. If all older regions are busy, permit
    // temporary excess and trim again as soon as the first operation leaves.
    private void trim(int maximum, RegionFile keep) throws IOException {
        int left = files.size();
        while (files.size() > maximum && left-- > 0) {
            long key = files.lastLongKey();
            RegionFile candidate = files.get(key);
            if (candidate == keep || users.containsKey(candidate)) {
                files.getAndMoveToFirst(key);
            } else {
                files.removeLast().close();
            }
        }
    }


    /** For non-owning lookups and detached writes, with no subsequent channel access. */
    public RegionFile open(int x, int z, boolean create) throws IOException {
        return lookup(x, z, create, false);
    }

    /** Retain the channel through a read, write or delete. Each hit needs a matching release. */
    public RegionFile acquire(int x, int z, boolean create) throws IOException {
        return lookup(x, z, create, true);
    }

    private RegionFile lookup(int x, int z, boolean create, boolean retain) throws IOException {
        long key = key(x, z);
        synchronized (owner) {
            int maximum = limit();
            RegionFile file = files.getAndMoveToFirst(key);
            if (file == null) {
                if (!create && missing(x, z)) return null;
                Path path = folder.resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
                if (!create) {
                    try {
                        Files.readAttributes(path, BasicFileAttributes.class);
                    } catch (NoSuchFileException absent) {
                        synchronized (missing) {
                            missing.addAndMoveToFirst(key);
                            if (missing.size() > MISSING_LIMIT) missing.removeLastLong();
                        }
                        return null;
                    }
                }
                trim(maximum - 1, null);
                if (create) FileUtil.createDirectoriesSafe(folder);
                file = new RegionFile(info, path, folder, sync);
                files.putAndMoveToFirst(key, file);
                synchronized (missing) {
                    missing.remove(key);
                }
            } else if (files.size() > maximum) {
                trim(maximum, file);
            }
            if (retain) users.addTo(file, 1);
            return file;
        }
    }

    public void release(RegionFile file) throws IOException {
        synchronized (owner) {
            int count = users.getInt(file);
            if (count == 1) users.removeInt(file);
            else if (count > 1) users.put(file, count - 1);
            else throw new IllegalStateException("Unbalanced region file release");
            int maximum = limit();
            if (files.size() > maximum) trim(maximum, null);
        }
    }
}
