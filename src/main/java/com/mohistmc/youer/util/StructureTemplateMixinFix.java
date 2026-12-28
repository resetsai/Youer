package com.mohistmc.youer.util;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.block.CraftBlockState;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.craftbukkit.block.CraftLootable;
import org.bukkit.craftbukkit.util.CraftStructureTransformer;

/** Each invocation owns both the proposed state and NBT, including recursive structure placement. */
public final class StructureTemplateMixinFix {
    private StructureTemplateMixinFix() {}

    public static StructureTemplate.StructureBlockInfo transformBlock(CraftStructureTransformer transformer,
            ServerLevelAccessor region, StructureTemplate.StructureBlockInfo info, BlockPos position,
            BlockState state, RandomSource random) {
        CraftBlockState proposed = (CraftBlockState) CraftBlockStates.getBlockState(region, position, state, null);
        if (info.nbt() != null && proposed instanceof CraftBlockEntityState<?> entityState) {
            entityState.loadData(info.nbt().copy());
            if (proposed instanceof CraftLootable<?> lootable) lootable.setSeed(random.nextLong());
        }
        CraftBlockState result = transformer.transformCraftState(proposed);
        return new StructureTemplate.StructureBlockInfo(position, result.getHandle(),
            result instanceof CraftBlockEntityState<?> entity ? entity.getSnapshotNBT() : null);
    }
}
