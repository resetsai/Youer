package com.mohistmc.youer.chunk;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * Encode ordinary NBT palettes and read the local-palette representation.
 * A null result delegates to the registry codec, including its diagnostics.
 */
public final class SectionPalettes {
    private static final int SLOTS = 256;
    private static final ThreadLocal<SectionPalettes> LOCAL = ThreadLocal.withInitial(SectionPalettes::new);
    private final CompoundTag[] names = new CompoundTag[SLOTS];
    private final BlockState[] states = new BlockState[SLOTS];
    // Multiple property sets can share one block name. This bounded second
    // level owns its canonical tags, never the NBT received by load events.
    private record Decoded(CompoundTag tag, BlockState state) {}
    private final java.util.HashMap<CompoundTag, Decoded> variants = new java.util.HashMap<>();


    private final BlockState[] encodedStates = new BlockState[SLOTS];
    private final CompoundTag[] encodedTags = new CompoundTag[SLOTS];

    private SectionPalettes() {}

    // The existing worker that upgrades the root tag owns the input until
    // publication. Only primitive palette data crosses this boundary. Block
    // lookup, modded isEmpty/ticking checks and all load hooks stay on main.
    private record Words(long[] source, long[] copy, int bits, int[] counts) {}
    private Prepared active;

    public static final class Prepared implements AutoCloseable {
        private final CompoundTag root;
        private final Words[] sections;
        private int cursor;
        private int size;
        private Words pending;
        private Prepared outer;
        private boolean entered;

        private Prepared(CompoundTag root, int capacity) {
            this.root = root;
            this.sections = capacity == 0 ? null : new Words[capacity];
        }

        public CompoundTag root() {
            return root;
        }

        public Prepared enter() {
            if (entered) throw new IllegalStateException("Prepared chunk already consumed");
            var cache = LOCAL.get();
            outer = cache.active;
            cache.active = this;
            entered = true;
            return this;
        }

        @Override public void close() {
            var cache = LOCAL.get();
            if (cache.active != this) throw new IllegalStateException("Unbalanced palette read");
            cache.active = outer;
            outer = null;
            pending = null;
        }

        // Match by backing-array identity, not section Y or palette name.
        // Another serializer or a nested load can reorder or edit the NBT.
        private long[] acquire(long[] raw, int bits) {
            for (int i = cursor; i < size; ++i) {
                Words candidate = sections[i];
                if (candidate.source != raw) continue;
                cursor = i + 1;
                if (candidate.bits != bits || !java.util.Arrays.equals(raw, candidate.copy)) break;
                pending = candidate;
                return candidate.copy;
            }
            return raw.clone();
        }
    }

    public static Prepared prepare(CompoundTag root) {
        ListTag sections = root.getList("sections", Tag.TAG_COMPOUND);
        int size = sections.size();
        // Fall back to the normal height-filtering decoder for oversized input.
        if (size > 256) return new Prepared(root, 0);
        Prepared result = new Prepared(root, size);
        for (int i = 0; i < size; ++i) {
            CompoundTag section = sections.getCompound(i);
            if (!section.contains("block_states", Tag.TAG_COMPOUND)) continue;
            CompoundTag data = section.getCompound("block_states");
            if (!data.contains("data", Tag.TAG_LONG_ARRAY)) continue;
            int entries = data.getList("palette", Tag.TAG_COMPOUND).size();
            if (entries < 2 || entries > 256) continue;
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(entries - 1));
            int width = 64 / bits;
            long[] raw = data.getLongArray("data");
            if (raw.length != (4096 + width - 1) / width) continue;
            long[] copy = raw.clone();
            // Count all IDs, including invalid ones. The original palette
            // lookup must report invalid IDs on the same thread as before.
            int[] counts = PaletteCounts.count(copy, bits, 4096);
            result.sections[result.size++] = new Words(raw, copy, bits, counts);
        }
        return result;
    }

    public static long[] copyForLoad(long[] raw, int bits) {
        Prepared prepared = LOCAL.get().active;
        return prepared == null ? raw.clone() : prepared.acquire(raw, bits);
    }

    public static int[] frequencies(long[] words, int bits, int size) {
        if (size == 4096) {
            Prepared active = LOCAL.get().active;
            if (active != null) {
                Words data = active.pending;
                if (data != null && data.copy == words && data.bits == bits) {
                    active.pending = null;
                    if (java.util.Arrays.equals(data.source, words)) return data.counts;
                }
            }
        }
        return PaletteCounts.count(words, bits, size);
    }

    private CompoundTag encode(BlockState state) {
        int hash = System.identityHashCode(state);
        int slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
        // Only canonical built-in states are cached. Never let a save listener
        // change a later chunk or another palette entry through this cache.
        if (encodedStates[slot] == state) return encodedTags[slot].copy();
        CompoundTag tag = (CompoundTag) BlockState.CODEC.encodeStart(NbtOps.INSTANCE, state).getOrThrow();
        if (tag.getString("Name").startsWith("minecraft:")) {
            encodedStates[slot] = state;
            encodedTags[slot] = tag.copy();
        }
        return tag;
    }

    private static CompoundTag write(ListTag entries, long[] data) {
        CompoundTag result = new CompoundTag();
        result.put("palette", entries);
        if (data != null) result.putLongArray("data", data);
        return result;
    }

    @Nullable
    public static CompoundTag writeBlocks(PalettedContainer<BlockState> container) {
        if (container.getClass() != PalettedContainer.class) return null;
        var packed = container.youer$packForSave(Block.BLOCK_STATE_REGISTRY, PalettedContainer.Strategy.SECTION_STATES);
        ListTag entries = new ListTag();
        SectionPalettes cache = LOCAL.get();
        for (int i = 0; i < packed.entries().size(); ++i) {
            entries.add(cache.encode(packed.entries().get(i)));
        }
        return write(entries, packed.data());
    }

    @Nullable
    public static CompoundTag writeBiomes(Registry<Biome> registry, PalettedContainerRO<Holder<Biome>> container) {
        if (container.getClass() != PalettedContainer.class) return null;
        var packed = ((PalettedContainer<Holder<Biome>>)container).youer$packForSave(
                registry.asHolderIdMap(), PalettedContainer.Strategy.SECTION_BIOMES);
        ListTag entries = new ListTag();
        for (int i = 0; i < packed.entries().size(); ++i) {
            Holder<Biome> entry = packed.entries().get(i);
            var key = entry.unwrapKey().orElse(null);
            if (key == null || registry.getHolder(key).orElse(null) != entry) return null;
            entries.add(net.minecraft.nbt.StringTag.valueOf(key.location().toString()));
        }
        return write(entries, packed.data());
    }

    @Nullable
    private BlockState decode(CompoundTag entry) {
        String name = entry.getString("Name");
        if (!name.startsWith("minecraft:")) return null;
        int hash = name.hashCode();
        int slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
        // No input NBT is retained: mod load events can mutate it after this method returns.
        if (names[slot] != null && names[slot].equals(entry)) return states[slot];
        Decoded known = variants.get(entry);
        if (known != null) {
            names[slot] = known.tag();
            states[slot] = known.state();
            return known.state();
        }
        BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, entry).result().orElse(null);
        if (state != null) {
            CompoundTag canonical = NbtUtils.writeBlockState(state);
            if (canonical.equals(entry)) {
                if (variants.size() >= 2048) variants.clear();
                variants.put(canonical, new Decoded(canonical, state));
                names[slot] = canonical;
                states[slot] = state;
            }
        }
        return state;
    }

    @Nullable
    public static PalettedContainer<BlockState> blocks(CompoundTag tag) {
        ListTag entries = tag.getList("palette", Tag.TAG_COMPOUND);
        int size = entries.size();
        if (size == 0 || size > 256) return null;
        SectionPalettes cache = LOCAL.get();
        if (size == 1) {
            BlockState value = cache.decode(entries.getCompound(0));
            return value == null ? null : new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, value,
                PalettedContainer.Strategy.SECTION_STATES);
        }
        if (!tag.contains("data", Tag.TAG_LONG_ARRAY)) return null;
        List<BlockState> values = new ArrayList<>(size);
        for (int i = 0; i < size; ++i) {
            BlockState value = cache.decode(entries.getCompound(i));
            if (value == null) return null;
            values.add(value);
        }
        return PalettedContainer.youer$unpackLocal(Block.BLOCK_STATE_REGISTRY,
            PalettedContainer.Strategy.SECTION_STATES, values, tag.getLongArray("data"));
    }

    /** Scoped to the current chunk and its registry, never retained by worker threads. */
    public static final class BiomeReader {
        private final Registry<Biome> registry;
        private final net.minecraft.core.IdMap<Holder<Biome>> ids;
        private String lastName;
        private Holder<Biome> lastHolder;

        public BiomeReader(Registry<Biome> registry) {
            this.registry = registry;
            this.ids = registry.asHolderIdMap();
        }

        @Nullable
        public PalettedContainer<Holder<Biome>> read(CompoundTag tag) {
            ListTag entries = tag.getList("palette", Tag.TAG_STRING);
            int size = entries.size();
            if (size == 0 || size > 8) return null;
            if (size == 1) {
                String name = entries.getString(0);
                if (!name.equals(lastName)) {
                    Holder<Biome> holder = resolve(name);
                    if (holder == null) return null;
                    lastName = name;
                    lastHolder = holder;
                }
                // A biome edit must never affect another section with the same initial value.
                return new PalettedContainer<>(ids, lastHolder, PalettedContainer.Strategy.SECTION_BIOMES);
            }
            if (!tag.contains("data", Tag.TAG_LONG_ARRAY)) return null;
            List<Holder<Biome>> values = new ArrayList<>(size);
            for (int i = 0; i < size; ++i) {
                Holder<Biome> holder = resolve(entries.getString(i));
                if (holder == null) return null;
                values.add(holder);
            }
            return PalettedContainer.youer$unpackLocal(ids,
                PalettedContainer.Strategy.SECTION_BIOMES, values, tag.getLongArray("data"));
        }

        @Nullable
        private Holder<Biome> resolve(String name) {
            ResourceLocation key = ResourceLocation.tryParse(name);
            return key == null ? null : registry.getHolder(key).orElse(null);
        }
    }
}
