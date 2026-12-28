package ci.modprobe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.EnderDragonPart;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.entity.PartEntity;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;

final class MultipartTest {
    private static final class Part extends PartEntity<Owner> {
        Part(Owner parent) { super(parent); }
        @Override protected void defineSynchedData(SynchedEntityData.Builder data) {}
        @Override protected void readAdditionalSaveData(CompoundTag data) {}
        @Override protected void addAdditionalSaveData(CompoundTag data) {}
    }

    private static final class Owner extends ArmorStand {
        final Part[] parts = {new Part(this), new Part(this)};
        Owner(ServerLevel level) { super(level, 1019.5, 194.0, 1030.5); }
        @Override public boolean isMultipartEntity() { return true; }
        @Override public Part[] getParts() { return parts; }
    }

    private static void exactly(List<? extends Entity> actual, Set<Entity> expected, String query) {
        if (actual.size() != expected.size() || !actual.containsAll(expected)) {
            throw new AssertionError(query + " returned " + actual.size() + " expected " + expected.size());
        }
    }

    private static void mutateParts(ServerLevel level, AABB box, boolean typed) {
        var owner = new Owner(level);
        if (!level.addFreshEntity(owner, SpawnReason.CUSTOM)) throw new AssertionError("Missing mutable part owner");
        try {
            for (var part : owner.parts) part.setPos(1018.5, 194, 1030.5);
            EntityTypeTest<Entity, Part> type = EntityTypeTest.forClass(Part.class);
            var result = new ArrayList<Part>();
            for (boolean accept : new boolean[]{true, false}) {
                result.clear();
                level.getEntities(type, box, part -> {
                    if (!result.isEmpty()) throw new AssertionError("Predicate after limit");
                    level.getEntities(type, box, candidate -> candidate == owner.parts[1], result, 1);
                    return accept;
                }, result, 1);
                if (!result.equals(List.of(owner.parts[1]))) throw new AssertionError("Nested part result limit");
            }
            result.clear();
            var selector = new EntityTypeTest<Entity, Part>() {
                @Override public Class<? extends Entity> getBaseClass() { return Part.class; }
                @Override public Part tryCast(Entity entity) {
                    if (!(entity instanceof Part part)) return null;
                    result.add(part);
                    return part;
                }
            };
            level.getEntities(selector, box, part -> {
                throw new AssertionError("Predicate after selector filled result");
            }, result, 1);
            if (result.size() != 1) throw new AssertionError("Selector result limit");
            result.clear();
            int[] calls = {0};
            Predicate<Entity> discard = entity -> {
                if (!(entity instanceof Part)) return false;
                ++calls[0];
                owner.discard();
                return typed;
            };
            if (typed) {
                level.getEntities(type, box, discard, result, 2);
            } else if (!level.getEntities((Entity)null, box, discard).isEmpty()) {
                throw new AssertionError("Unexpected untyped part");
            }
            if (calls[0] != 1 || !result.isEmpty() || level.getPartEntities().stream().anyMatch(part -> part.getParent() == owner)) {
                throw new AssertionError("Removed parts visible during nested mutation " + typed);
            }
        } finally {
            if (!owner.isRemoved()) owner.discard();
        }
    }

    static void verify(ServerLevel level) {
        var dragon = new EnderDragon(EntityType.ENDER_DRAGON, level);
        var owner = new Owner(level);
        var spectator = new ArmorStand(level, 1017.5, 194.0, 1030.5);
        var local = new AABB(1010, 190, 1024, 1024, 201, 1036);
        var remote = new AABB(1056, 190, 1024, 1066, 201, 1036);
        dragon.setPos(1018.5, 194.0, 1030.5);
        var parts = dragon.getParts();
        var near = Collections.newSetFromMap(new IdentityHashMap<Entity, Boolean>());
        near.addAll(List.of(owner, dragon, spectator, owner.parts[0]));
        var far = Set.<Entity>of(owner.parts[1], parts[0]);
        try {
            for (var entity : List.<Entity>of(dragon, owner, spectator)) {
                if (!level.addFreshEntity(entity, SpawnReason.CUSTOM)) throw new AssertionError("Multipart spawn " + entity);
            }
            owner.parts[0].setPos(1018.5, 194, 1030.5);
            owner.parts[1].setPos(1061.5, 194, 1030.5);
            parts[0].setPos(1060.5, 194, 1030.5);
            for (int i = 1; i < parts.length; ++i) {
                parts[i].setPos(1018.5, 194, 1030.5);
                near.add(parts[i]);
            }
            var seen = Collections.newSetFromMap(new IdentityHashMap<Entity, Boolean>());
            Predicate<Entity> once = entity -> {
                if (!seen.add(entity)) throw new AssertionError("Repeated predicate for " + entity);
                return true;
            };
            exactly(level.getEntities((Entity)null, local, once), near, "untyped");
            exactly(level.getEntities((Entity)null, remote, e -> true), far, "remote");
            seen.clear();
            exactly(level.getEntitiesOfClass(Entity.class, local, once), near, "base");
            exactly(level.getEntitiesOfClass(Part.class, remote, e -> true), Set.of(owner.parts[1]), "custom");
            exactly(level.getEntitiesOfClass(EnderDragonPart.class, remote, e -> true), Set.of(parts[0]), "head");
            for (Entity except : List.<Entity>of(dragon, parts[1], owner, owner.parts[0])) {
                near.remove(except);
                exactly(level.getEntities(except, local, e -> true), near, "exclude");
                near.add(except);
            }
            var selected = new EntityTypeTest<Entity, Entity>() {
                @Override public Class<? extends Entity> getBaseClass() { return Entity.class; }
                @Override public Entity tryCast(Entity entity) { return entity instanceof PartEntity<?> ? entity : null; }
            };
            var result = new ArrayList<Entity>();
            var type = EntityTypeTest.forClass(Entity.class);
            seen.clear();
            level.getEntities(type, local, once, result, 0);
            if (!result.isEmpty() || !seen.isEmpty()) throw new AssertionError("Limit zero");
            level.getEntities(selected, local, once, result, 1);
            if (result.size() != 1 || seen.size() != 1) throw new AssertionError("Part limit one");
            level.getEntities(type, local, once, result, 1);
            if (result.size() != 1 || seen.size() != 1) throw new AssertionError("Already full");
            seen.clear();
            result.clear();
            level.getEntities(type, local, once, result, near.size() + 1);
            exactly(result, near, "limited");
            result.clear();
            level.getEntities((EntityTypeTest<Entity, Entity>)null, remote, e -> true, result, 3);
            exactly(result, far, "null type");
            var wrappers = level.getWorld().getNearbyEntities(new org.bukkit.util.BoundingBox(1010, 190, 1024, 1024, 201, 1036));
            if (wrappers.size() != near.size() || !near.stream().allMatch(e -> wrappers.contains(e.getBukkitEntity()))) {
                throw new AssertionError("Multipart Bukkit view " + wrappers.size());
            }
        } finally {
            spectator.discard();
            owner.discard();
            dragon.discard();
        }
        if (!level.getEntities((Entity)null, remote, e -> true).isEmpty()
                || !level.getEntities((Entity)null, local, e -> true).isEmpty()) throw new AssertionError("Dangling parts");
        mutateParts(level, local, false);
        mutateParts(level, local, true);
        System.out.println("CHUNK_PROBE PART_REENTRY");
    }
}
