package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.storage.ChunkSystemSectionStorage;
import com.mojang.serialization.Codec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;

final class SectionStorageTest extends SectionStorage<Integer> {
    private SectionStorageTest(SimpleRegionStorage io, ServerLevel level) {
        super(io, dirty -> Codec.INT, dirty -> 73, level.registryAccess(), level.getServer(), level);
    }

    static void verify(ServerLevel level, boolean write) {
        var pos = new ChunkPos(-3, 4);
        long key = SectionPos.asLong(pos.x, 0, pos.z);
        var io = new SimpleRegionStorage(new RegionStorageInfo("probe", level.dimension(), "section"),
                Path.of("probe-section"), level.getServer().getFixerUpper(), false, DataFixTypes.POI_CHUNK) {
            int closes;
            @Override
            public void close() throws IOException {
                ++closes;
                super.close();
            }
        };
        try (var store = new SectionStorageTest(io, level)) {
            if ((Object) store instanceof ChunkSystemSectionStorage) throw new AssertionError("Unexpected POI hooks");
            var value = store.getOrLoad(key);
            if (write) {
                if (value.isPresent()) throw new AssertionError("Unexpected initial section");
                store.getOrCreate(key);
                store.setDirty(key);
                if (!store.hasWork()) throw new AssertionError("Clean section");
                store.flush(pos);
                io.synchronize(true).orTimeout(10, TimeUnit.SECONDS).join();
                if (store.hasWork()) throw new AssertionError("Dirty after flush");
            } else if (value.orElseThrow() != 73) {
                throw new AssertionError("Lost mod-owned section");
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        if (io.closes != 1) throw new AssertionError("Close count " + io.closes);

        // Check the saved POI before touching the terrain, which could rebuild it from blocks.
        var composter = new BlockPos(-591, 80, 197);
        if (write) {
            level.setBlockAndUpdate(composter, Blocks.COMPOSTER.defaultBlockState());
        } else {
            var poi = level.getPoiManager();
            var data = poi.tryRead(new ChunkPos(composter)).orTimeout(10, TimeUnit.SECONDS).join().orElseThrow();
            var records = data.getCompound("Sections").getCompound("5").getList("Records", Tag.TAG_COMPOUND);
            if (records.size() != 1 || !"minecraft:farmer".equals(records.getCompound(0).getString("type"))
                    || !poi.getType(composter).orElseThrow().is(PoiTypes.FARMER)
                    || !level.getBlockState(composter).is(Blocks.COMPOSTER)) {
                throw new AssertionError("POI storage disagrees with terrain " + data);
            }
        }
    }
}
