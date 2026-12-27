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

/**
 * Read the common local-palette representation. Null delegates to the original codec,
 * including its partial-result diagnostics, missing registry entries and global remapping.
 */
public final class SectionPalettes {
    private static final int SLOTS = 256;
    private static final ThreadLocal<SectionPalettes> LOCAL = ThreadLocal.withInitial(SectionPalettes::new);
    private final CompoundTag[] names = new CompoundTag[SLOTS];
    private final BlockState[] states = new BlockState[SLOTS];

    private SectionPalettes() {}

    @Nullable
    private BlockState decode(CompoundTag entry) {
        String name = entry.getString("Name");
        if (!name.startsWith("minecraft:")) return null;
        int hash = name.hashCode();
        int slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
        // No input NBT is retained: mod load events can mutate it after this method returns.
        if (names[slot] != null && names[slot].equals(entry)) return states[slot];
        BlockState state = BlockState.CODEC.parse(NbtOps.INSTANCE, entry).result().orElse(null);
        if (state != null) {
            names[slot] = NbtUtils.writeBlockState(state);
            states[slot] = state;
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

    @Nullable
    public static PalettedContainer<Holder<Biome>> biomes(Registry<Biome> registry, CompoundTag tag) {
        ListTag entries = tag.getList("palette", Tag.TAG_STRING);
        int size = entries.size();
        if (size == 0 || size > 8) return null;
        // Holders are world-specific. Resolve them against the active registry on every read.
        List<Holder<Biome>> values = size > 1 ? new ArrayList<>(size) : null;
        for (int i = 0; i < size; ++i) {
            ResourceLocation key = ResourceLocation.tryParse(entries.getString(i));
            if (key == null) return null;
            Holder<Biome> holder = registry.getHolder(key).orElse(null);
            if (holder == null) return null;
            if (size == 1) return new PalettedContainer<>(registry.asHolderIdMap(), holder,
                PalettedContainer.Strategy.SECTION_BIOMES);
            values.add(holder);
        }
        if (!tag.contains("data", Tag.TAG_LONG_ARRAY)) return null;
        return PalettedContainer.youer$unpackLocal(registry.asHolderIdMap(),
            PalettedContainer.Strategy.SECTION_BIOMES, values, tag.getLongArray("data"));
    }
}
