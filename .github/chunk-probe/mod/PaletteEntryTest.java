package ci.modprobe;

import com.mohistmc.youer.chunk.SectionPalettes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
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

    static void verify() {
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
