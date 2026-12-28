package ci.modprobe;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkData;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;

final class IndexTest {
    private static ChunkEntitySlices empty(ServerLevel level) {
        return new ChunkEntitySlices(level, 0, 0, FullChunkStatus.ENTITY_TICKING, new ChunkData(),
                level.getMinSection(), level.getMaxSection() - 1);
    }

    private static void query(ChunkEntitySlices slices, Entity expected) {
        var box = new AABB(0, -64, 0, 16, 320, 16);
        List<Entity> seen = new ArrayList<>();
        boolean found = slices.getEntities(ArmorStand.class, null, box, seen, null, 1);
        var matches = expected == null ? List.of() : List.of(expected);
        if (found != (expected != null) || !matches.equals(seen)) throw new AssertionError("Limited class lookup");
        if (found && (!slices.getEntities(ArmorStand.class, null, box, seen, null, 1)
                || !seen.equals(matches))) throw new AssertionError("Prefilled section result");
        seen.clear();
        slices.getEntities(ArmorStand.class, null, box, seen, null);
        if (!matches.equals(seen)) throw new AssertionError("Class lookup");
        seen.clear();
        slices.getEntities(EntityType.ARMOR_STAND, box, seen, null);
        if (!matches.equals(seen)) throw new AssertionError("Type lookup");
        seen.clear();
        if (slices.getEntities(EntityType.ARMOR_STAND, box, seen, null, 1) != found
                || !matches.equals(seen)) throw new AssertionError("Limited type lookup");
    }

    private static void measure(ServerLevel level, ThreadMXBean bean, boolean report) {
        var server = (ChunkSystemServerLevel)(Object)level;
        int n = 512;
        var holders = new NewChunkHolder[n];
        var slices = new ChunkEntitySlices[n];
        long id = Thread.currentThread().threadId();
        long first = bean.getThreadAllocatedBytes(id);
        for (int i = 0; i < n; ++i) slices[i] = empty(level);
        long second = bean.getThreadAllocatedBytes(id);
        // Detached constructor samples share the same inert coordinate and never
        // enter the scheduler. Balance one chunk-data reference per construction.
        try {
            for (int i = 0; i < n; ++i) {
                holders[i] = new NewChunkHolder(level, -17123, 10240, server.moonrise$getChunkTaskScheduler());
            }
            long third = bean.getThreadAllocatedBytes(id);
            if (report) System.out.println("CHUNK_PROBE INDEX_ALLOCATION slices=" + ((second - first) / n)
                    + " holder=" + ((third - second) / n) + " sections=" + level.getSectionsCount());
        } finally {
            for (var holder : holders) {
                if (holder != null) server.moonrise$releaseChunkData(ChunkPos.asLong(holder.chunkX, holder.chunkZ));
            }
            java.lang.ref.Reference.reachabilityFence(slices);
        }
    }

    private static void activation(ServerLevel level) {
        var slices = empty(level);
        long now = net.minecraft.server.MinecraftServer.currentTick;
        var left = new ArmorStand(level, 2.5, 65, 3.5);
        var right = new ArmorStand(level, 12.5, 65, 3.5);
        var overlap = new ArmorStand(level, 8, 65, 3.5);
        var immune = new ArmorStand(level, 9.5, 65, 3.5);
        for (var stand : List.of(left, right, overlap, immune)) {
            stand.activatedTick = now - 1;
            slices.addEntity(stand, 4);
        }
        immune.activatedTick = now + 17;
        var first = new AABB(1, 64, 0, 10, 70, 8);
        var second = new AABB(6, 64, 0, 16, 70, 8);
        var candidates = new ArrayList<Entity>();
        slices.getEntitiesWithoutDragonParts(null, first, candidates, ChunkEntitySlices.YOUER_NEEDS_ACTIVATION);
        if (!candidates.equals(List.of(left, overlap))) throw new AssertionError("First activation range");
        for (var entity : candidates) entity.activatedTick = now;
        candidates.clear();
        slices.getEntitiesWithoutDragonParts(null, second, candidates, ChunkEntitySlices.YOUER_NEEDS_ACTIVATION);
        if (!candidates.equals(List.of(right)) || immune.activatedTick != now + 17) {
            throw new AssertionError("Overlapping activation ranges");
        }
        candidates.clear();
        slices.getEntitiesWithoutDragonParts(null, second, candidates, entity -> {
            if (entity == left) throw new AssertionError("Custom predicate before bounding box");
            return true;
        });
        if (!candidates.equals(List.of(right, overlap, immune))) throw new AssertionError("Generic entity lookup");
        candidates.clear();
        slices.getEntitiesWithoutDragonParts(null, second, candidates, null, 2);
        if (!candidates.equals(List.of(right, overlap))) throw new AssertionError("Limited entity lookup");
    }

    private static void radius(ServerLevel level, ChunkPos source) {
        double x = source.getMaxBlockX() + 0.875, y = 127.875, z = source.getMinBlockZ() + 0.125;
        var stand = new ArmorStand(level, x, y, z);
        if (!level.addFreshEntity(stand)) throw new AssertionError("Missing wide entity");
        try {
            // Its feet are in the section below the query. Vanilla scans four
            // blocks downwards even before any mod registers a larger radius.
            stand.setBoundingBox(new AABB(x - 0.5, y, z - 0.5, x + 0.5, y + 2.7, z + 0.5));
            var top = new AABB(x, y + 2.3, z, x + 0.1, y + 2.5, z + 0.1);
            boolean tall = level.getEntities((Entity)null, top, e -> e == stand).equals(List.of(stand));

            double radius = 6.25;
            level.increaseMaxEntityRadius(radius);
            stand.setBoundingBox(new AABB(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius));
            // All three faces cross a section boundary. Rounding the radius
            // down before expanding the query must not lose this entity.
            var corner = new AABB(x + 6.15, y + 6.15, z - 6.2, x + 6.2, y + 6.2, z - 6.15);
            boolean wide = level.getEntities((Entity)null, corner, e -> e == stand).equals(List.of(stand));
            System.out.println("CHUNK_PROBE ENTITY_RADIUS tall=" + tall + " wide=" + wide);
            if (!tall || !wide || !level.getEntitiesOfClass(ArmorStand.class, corner, e -> e == stand).equals(List.of(stand))) {
                throw new AssertionError("Lost entity across section boundary");
            }
            List<ArmorStand> result = new ArrayList<>();
            level.getEntities(EntityType.ARMOR_STAND, corner, e -> e == stand, result, 0);
            if (!result.isEmpty()) throw new AssertionError("Zero query limit");
            level.getEntities(EntityType.ARMOR_STAND, corner, e -> e == stand, result, 1);
            level.getEntities(EntityType.ARMOR_STAND, corner, e -> e == stand, result, 1);
            if (!result.equals(List.of(stand))) throw new AssertionError("Bounded type query");
            if (!level.getEntities(stand, corner, e -> e == stand).isEmpty()
                    || !level.getEntities((Entity)null, corner.move(0.25, 0, 0), e -> e == stand).isEmpty()) {
                throw new AssertionError("Broad phase leaked into exact intersection");
            }
        } finally {
            stand.discard();
        }
    }

    private static void order(ServerLevel level, List<ArmorStand> expected, AABB box) {
        var lookup = ((ChunkSystemServerLevel)(Object)level).moonrise$getEntityLookup();
        List<Entity> seen = new ArrayList<>();
        lookup.getEntitiesWithoutDragonParts(null, box, seen, expected::contains);
        if (!seen.equals(expected)) throw new AssertionError("Wrong region traversal order");
        seen.clear();
        lookup.getEntities((Entity)null, box, seen, expected::contains, 0);
        if (!seen.isEmpty()) throw new AssertionError("Zero lookup limit");
        lookup.getEntities(ArmorStand.class, null, box, seen, expected::contains, 2);
        if (!seen.equals(expected.subList(0, 2))) throw new AssertionError("Wrong class limit");
        lookup.getEntities(EntityType.ARMOR_STAND, box, seen, e -> {
            throw new AssertionError("Evaluated full query");
        }, 2);
        seen.clear();
        lookup.getEntities((Entity)null, box, seen, expected::contains);
        if (!seen.equals(expected)) throw new AssertionError("Unexpected multipart traversal");
        seen.clear();
        lookup.getEntities(EntityType.ARMOR_STAND, box, seen, expected::contains);
        if (!seen.equals(expected)) throw new AssertionError("Wrong type traversal order");
    }

    private static void checkQueries(ServerLevel level) {
        var stands = new ArrayList<ArmorStand>();
        try {
            for (int z : new int[]{-2, 2}) {
                for (int x : new int[]{-2, 2}) {
                    level.getChunk(x >> 4, z >> 4);
                    var stand = new ArmorStand(level, x, 80, z);
                    if (!level.addFreshEntity(stand)) throw new AssertionError("Cannot place signed region fixture");
                    stands.add(stand);
                }
            }
            var small = new AABB(-4, 78, -4, 4, 84, 4);
            order(level, stands, small);
            order(level, stands, small.inflate(1_000_000, 0, 1_000_000));
            order(level, stands, new AABB(-4, -Double.MAX_VALUE, -4, 4, Double.MAX_VALUE, 4));
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()) {
                var lookup = ((ChunkSystemServerLevel)(Object)level).moonrise$getEntityLookup();
                var result = new ArrayList<Entity>(8);
                long id = Thread.currentThread().threadId();
                for (int pass = 0; pass < 2; ++pass) {
                    long start = bean.getThreadAllocatedBytes(id);
                    for (int i = 0; i < 32768; ++i) {
                        result.clear();
                        lookup.getEntitiesWithoutDragonParts(null, small, result, null);
                    }
                    long bytes = bean.getThreadAllocatedBytes(id) - start;
                    if (pass == 1) System.out.println("CHUNK_PROBE INDEX_QUERY iterations=32768 bytes=" + bytes);
                }
                if (!result.containsAll(stands)) throw new AssertionError("Lost warmed query results");
            }
            level.increaseMaxEntityRadius(8192.5);
            order(level, stands, small);
        } finally {
            stands.forEach(Entity::discard);
        }
    }

    static void sparse(ServerLevel level, Entity entity) {
        // This is a separate disposable world. A huge registered radius must
        // cost at most a traversal of the populated regions.
        checkQueries(level);
        var box = entity.getBoundingBox().inflate(0.1);
        if (!level.getEntities((Entity)null, box, e -> e == entity).equals(List.of(entity))) {
            throw new AssertionError("Missing entity in sparse query");
        }
        List<Entity> seen = new ArrayList<>();
        var lookup = ((ChunkSystemServerLevel)(Object)level).moonrise$getEntityLookup();
        lookup.getEntities(Entity.class, null, box, seen, e -> e == entity, 1);
        if (!seen.equals(List.of(entity))) throw new AssertionError("Sparse query limit");
    }

    private static void reentrant(ServerLevel level) {
        var slices = empty(level);
        var box = new AABB(0, 64, 0, 16, 80, 16);
        var first = new ArmorStand(level, 1, 65, 1);
        var second = new ArmorStand(level, 2, 65, 2);
        var third = new ArmorStand(level, 3, 65, 3);
        var fourth = new ArmorStand(level, 4, 65, 4);
        var fifth = new ArmorStand(level, 5, 65, 5);
        for (var stand : List.of(first, second, third)) slices.addEntity(stand, 4);
        List<Entity> result = new ArrayList<>();
        slices.getEntitiesWithoutDragonParts(null, box, result, e -> {
            if (e != first) return true;
            if (!slices.removeEntity(first, 4)) throw new AssertionError("Missing current entity");
            slices.addEntity(fourth, 4);
            slices.addEntity(fifth, 4); // Grow the list while its original range is being read.
            List<Entity> nested = new ArrayList<>();
            slices.getEntitiesWithoutDragonParts(null, box, nested, inner -> {
                if (inner == third) slices.removeEntity(third, 4);
                return true;
            });
            if (!nested.equals(List.of(second, fourth, fifth))) throw new AssertionError("Nested removal");
            return false;
        });
        if (!result.equals(List.of(second))) throw new AssertionError("Removal skipped next or exposed late append");
        for (boolean accept : new boolean[]{true, false}) {
            result.clear();
            slices.getEntities(ArmorStand.class, null, box, result, e -> {
                if (!result.isEmpty()) throw new AssertionError("Predicate after limit");
                slices.getEntities(EntityType.ARMOR_STAND, box, result, inner -> inner == fifth, 1);
                return accept;
            }, 1);
            if (!result.equals(List.of(fifth))) throw new AssertionError("Nested result limit");
        }
        var stop = new IllegalStateException("Expected query interruption");
        result.clear();
        try {
            slices.getEntities(EntityType.ARMOR_STAND, box, result, e -> {
                if (e != second || !slices.removeEntity(second, 4)) throw new AssertionError("Wrong selection");
                throw stop;
            });
            throw new AssertionError("Missing predicate exception");
        } catch (IllegalStateException expected) {
            if (expected != stop) throw expected;
        }
        slices.getEntities((Entity)null, box, result, e -> true, 1);
        if (!result.equals(List.of(fourth)) || slices.youer$entityCount(4) != 2) throw new AssertionError("Unwound scan");
        System.out.println("CHUNK_PROBE INDEX_REENTRY");
    }

    private static void removeOnMove(ServerLevel level, ChunkPos source) {
        var stand = new ArmorStand(level, source.getMinBlockX() + 3.5, 65, source.getMinBlockZ() + 5.5);
        if (!level.addFreshEntity(stand)) throw new AssertionError("Missing section move fixture");
        long oldKey = SectionPos.asLong(source.x, 4, source.z);
        long newKey = SectionPos.asLong(source.x, 5, source.z);
        int[] counts = new int[3];
        Consumer<EntityEvent.EnteringSection> entered = event -> {
            if (event.getEntity() != stand) return;
            if (event.getPackedOldPos() != oldKey || event.getPackedNewPos() != newKey) {
                throw new AssertionError("Wrong movement keys");
            }
            ++counts[0];
            stand.discard();
        };
        Consumer<EntityLeaveLevelEvent> left = event -> {
            if (event.getEntity() == stand) ++counts[1];
        };
        Listener listener = new Listener() {};
        var plugins = org.bukkit.Bukkit.getPluginManager();
        plugins.registerEvent(EntityRemoveFromWorldEvent.class, listener, EventPriority.MONITOR, (ignored, raw) -> {
            if (((EntityRemoveFromWorldEvent)raw).getEntity().getUniqueId().equals(stand.getUUID())) ++counts[2];
        }, plugins.getPlugin("ChunkProbe"));
        NeoForge.EVENT_BUS.addListener(entered);
        NeoForge.EVENT_BUS.addListener(left);
        try {
            stand.setPos(stand.getX(), 66, stand.getZ());
            if (counts[0] != 0) throw new AssertionError("Spurious same-section movement");
            stand.setPos(stand.getX(), 81, stand.getZ());
            System.out.println("CHUNK_PROBE SECTION_ORDER entered=" + counts[0] + " neo=" + counts[1] + " bukkit=" + counts[2]);
            if (counts[0] != 1 || counts[1] != 1 || counts[2] != 1 || !stand.isRemoved()
                    || level.getEntity(stand.getId()) != null || level.getEntity(stand.getUUID()) != null) {
                throw new AssertionError("Wrong section removal lifecycle");
            }
        } finally {
            NeoForge.EVENT_BUS.unregister(left);
            NeoForge.EVENT_BUS.unregister(entered);
            HandlerList.unregisterAll(listener);
            if (!stand.isRemoved()) stand.discard();
        }
    }

    static void verify(ServerLevel level, ChunkPos source) {
        reentrant(level);
        removeOnMove(level, source);
        radius(level, source);
        activation(level);
        var slices = empty(level);
        var stand = new ArmorStand(level, 5.5, 65.0, 3.5);
        query(slices, null);
        for (int section : new int[] {4, -2, 11}) {
            stand.setPos(5.5, section * 16 + 1, 3.5);
            if (!slices.addEntity(stand, section) || slices.addEntity(stand, section)
                    || slices.youer$entityCount(section) != 1) throw new AssertionError("Duplicate entity");
            query(slices, stand);
            if (!slices.removeEntity(stand, section) || slices.removeEntity(stand, section)
                    || slices.youer$entityCount(section) != 0) throw new AssertionError("Stale entity");
            query(slices, null);
        }
        if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()) {
            measure(level, bean, false);
            measure(level, bean, true);
        }
    }
}
