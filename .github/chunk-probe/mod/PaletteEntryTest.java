package ci.modprobe;

import com.mohistmc.youer.chunk.SectionPalettes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

final class PaletteEntryTest {
    private static void check(BlockState state, boolean simple) {
        var palette = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, state, PalettedContainer.Strategy.SECTION_STATES);
        var reference = (CompoundTag)ChunkSerializer.BLOCK_STATE_CODEC.encodeStart(NbtOps.INSTANCE, palette).getOrThrow();
        var original = reference.getList("palette", 10).getCompound(0);
        if ((original.size() == 1) != simple) throw new AssertionError("Wrong palette shape for " + state);
        for (int i = 0; i < 3; ++i) {
            var first = SectionPalettes.writeBlocks(palette);
            var second = SectionPalettes.writeBlocks(palette);
            if (!reference.equals(first) || !reference.equals(second)) throw new AssertionError("Encoded " + state);
            var exposed = first.getList("palette", 10).getCompound(0);
            if (SectionPalettes.blocks(first).get(0, 0, 0) != state) throw new AssertionError("Decoded " + state);
            exposed.putInt("extra", i);
            if (SectionPalettes.blocks(first).get(0, 0, 0) != state) throw new AssertionError("Extra key " + state);
            exposed.putString("Name", "missing:mutated");
            if (!simple) exposed.getCompound("Properties").putString("axis", "invalid");
            if (!reference.equals(second) || !reference.equals(SectionPalettes.writeBlocks(palette))
                    || SectionPalettes.blocks(second).get(0, 0, 0) != state) throw new AssertionError("Mutable entry leaked " + state);
        }
    }

    // Independent disk oracle for the first-use ordering below. This does
    // not call pack(), the block codec or SimpleBitStorage.
    private static CompoundTag expected(ListTag entries, int size, int minimumBits) {
        var result = new CompoundTag();
        result.put("palette", entries);
        int count = entries.size();
        if (count > 1) {
            int bits = Math.max(minimumBits, Integer.SIZE - Integer.numberOfLeadingZeros(count - 1));
            int values = 64 / bits;
            long[] words = new long[(size + values - 1) / values];
            for (int i = 0; i < size; ++i) {
                words[i / values] |= (long)(i % count) << ((i % values) * bits);
            }
            result.putLongArray("data", words);
        }
        return result;
    }

    private static void globalSections(ServerLevel level) {
        var ids = Block.BLOCK_STATE_REGISTRY;
        var blocks = new PalettedContainer<>(ids, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        // Keep global storage after returning to a small local or single-value output.
        for (int count : new int[]{4096, 257, 256, 2, 1}) {
            var entries = new ListTag();
            for (int i = 0; i < 4096; ++i) {
                var state = ids.byId(ids.size() - 1 - i % count);
                blocks.getAndSet(i & 15, i >>> 8, i >>> 4 & 15, state);
                if (i < count) entries.add(NbtUtils.writeBlockState(state));
            }
            if (!expected(entries, 4096, 4).equals(SectionPalettes.writeBlocks(blocks))) {
                throw new AssertionError("Global block section, distinct states " + count);
            }
        }
        var registry = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        var holders = registry.asHolderIdMap();
        var biomes = new PalettedContainer<>(holders, holders.byId(0), PalettedContainer.Strategy.SECTION_BIOMES);
        for (int count : new int[]{Math.min(64, holders.size()), 9, 3, 1}) {
            var entries = new ListTag();
            for (int i = 0; i < 64; ++i) {
                var holder = holders.byId(holders.size() - 1 - i % count);
                biomes.getAndSet(i & 3, i >>> 4, i >>> 2 & 3, holder);
                if (i < count) entries.add(StringTag.valueOf(holder.unwrapKey().orElseThrow().location().toString()));
            }
            if (!expected(entries, 64, 1).equals(SectionPalettes.writeBiomes(registry, biomes))) {
                throw new AssertionError("Global biome section, distinct biomes " + count);
            }
        }
        System.out.println("CHUNK_PROBE GLOBAL_PALETTE blocks=4096 biomes=" + Math.min(64, holders.size()));
    }

    static void verify(ServerLevel level) {
        globalSections(level);
        check(Blocks.AIR.defaultBlockState(), true);
        check(Blocks.STONE.defaultBlockState(), true);
        // Both names map to the same primary slot. Exercise displacement and return.
        check(Blocks.COAL_BLOCK.defaultBlockState(), true);
        check(Blocks.REDSTONE_BLOCK.defaultBlockState(), true);
        check(Blocks.COAL_BLOCK.defaultBlockState(), true);
        for (var axis : net.minecraft.core.Direction.Axis.values()) {
            check(Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, axis), false);
        }
        check(Blocks.OAK_LEAVES.defaultBlockState().setValue(BlockStateProperties.PERSISTENT, true), false);
    }
}
