package com.mohistmc.youer.util;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.block.CraftBlockState;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.craftbukkit.util.CraftStructureTransformer;

/** Each invocation owns both the proposed state and NBT, including recursive structure placement. */
public final class StructureTemplateMixinFix {
    private StructureTemplateMixinFix() {}

    public record Placement(StructureTemplate.StructureBlockInfo info, boolean seedAfterPlacement) {}

    public static Placement transformBlock(CraftStructureTransformer transformer, ServerLevelAccessor region,
            StructureTemplate.StructureBlockInfo info, BlockPos position, BlockState state, RandomSource random) {
        CraftBlockState proposed = (CraftBlockState) CraftBlockStates.getBlockState(region, position, state, null);
        var raw = info.nbt() == null ? null : info.nbt().copy();
        boolean seedAfterPlacement = raw != null;
        if (raw != null && proposed instanceof CraftBlockEntityState<?> entityState) {
            // Decorated pots are randomizable even though they are not CraftLootable.
            if (entityState.getTileEntity() instanceof net.minecraft.world.RandomizableContainer) {
                raw.putLong("LootTableSeed", random.nextLong());
                seedAfterPlacement = false;
            }
            entityState.loadData(raw);
        }
        CraftBlockState result = transformer.transformCraftState(proposed);
        if (result instanceof CraftBlockEntityState<?> entity) {
            raw = entity.getSnapshotNBT();
        } else if (!result.getHandle().is(state.getBlock())) {
            // An unregistered machine has no CraftBlockEntityState. Retain its opaque NBT
            // only while the transformed block still owns the same kind of block entity.
            raw = null;
        }
        return new Placement(new StructureTemplate.StructureBlockInfo(position, result.getHandle(), raw), seedAfterPlacement);
    }
}
