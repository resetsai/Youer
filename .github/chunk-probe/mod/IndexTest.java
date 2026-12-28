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
        removeOnMove(level, source);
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
