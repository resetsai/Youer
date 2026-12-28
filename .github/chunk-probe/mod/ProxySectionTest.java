package ci.modprobe;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

final class ProxySectionTest {
    private static final class ModView extends ImposterProtoChunk {
        ModView(LevelChunk owner) {
            super(owner, false);
        }

        void verify() {
            for (LevelChunkSection section : this.sections) {
                if (section == null) throw new AssertionError("Missing protected section in a mod subclass");
            }
        }
    }

    private static long allocated(ThreadMXBean bean, LevelChunk owner, boolean subclass) {
        ImposterProtoChunk[] all = new ImposterProtoChunk[256];
        long id = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(id);
        for (int i = 0; i < all.length; ++i) {
            all[i] = subclass ? new ModView(owner) : new ImposterProtoChunk(owner, false);
        }
        long bytes = bean.getThreadAllocatedBytes(id) - before;
        java.lang.ref.Reference.reachabilityFence(all);
        return bytes / all.length;
    }

    static void verify(LevelChunk owner) {
        new ModView(owner).verify();
        try {
            var field = ChunkAccess.class.getDeclaredField("sections");
            field.setAccessible(true);
            for (boolean writable : new boolean[] {false, true}) {
                var proxy = new ImposterProtoChunk(owner, writable);
                var privateSections = (LevelChunkSection[])field.get(proxy);
                if (privateSections == owner.getSections() || proxy.getSections() != owner.getSections()
                        || privateSections.length != owner.getSectionsCount()) throw new AssertionError("Wrong proxy sections");
                for (int i = 0; i < privateSections.length; ++i) {
                    if (privateSections[i] != null || proxy.getSection(i) != owner.getSection(i)) {
                        throw new AssertionError("Unexpected proxy section " + i);
                    }
                }
                var previous = owner.getNoiseBiome(0, 0, 0);
                var replacement = owner.biomeRegistry.getHolderOrThrow(previous.is(Biomes.DESERT) ? Biomes.PLAINS : Biomes.DESERT);
                proxy.setBiome(0, 0, 0, replacement);
                var edited = privateSections[owner.getSectionIndex(0)];
                if (edited == null || edited.getNoiseBiome(0, 0, 0) != replacement
                        || Arrays.stream(privateSections).filter(java.util.Objects::nonNull).count() != 1
                        || owner.getNoiseBiome(0, 0, 0) != previous || proxy.getNoiseBiome(0, 0, 0) != previous) {
                    throw new AssertionError("Proxy biome edit leaked to the owner");
                }
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError("Missing proxy compatibility field", ex);
        }
        if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()) {
            allocated(bean, owner, true);
            allocated(bean, owner, false);
            long exact = allocated(bean, owner, false);
            long subclass = allocated(bean, owner, true);
            System.out.println("CHUNK_PROBE PROXY_ALLOCATION sections=" + owner.getSectionsCount()
                    + " exact=" + exact + " subclass=" + subclass + " saved=" + (subclass - exact));
        }
    }
}
