package org.bukkit.craftbukkit.util;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.material.FluidState;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.block.CraftBlockState;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.jspecify.annotations.NonNull;

public class TransformerGeneratorAccess extends DelegatedGeneratorAccess {

    private CraftStructureTransformer structureTransformer;

    public void setStructureTransformer(CraftStructureTransformer structureTransformer) {
        this.structureTransformer = structureTransformer;
    }

    public CraftStructureTransformer getStructureTransformer() {
        return this.structureTransformer;
    }

    public boolean canTransformBlocks() {
        return this.structureTransformer != null && this.structureTransformer.canTransformBlocks();
    }

    @Override
    public boolean addFreshEntity(Entity entity) {
        if (this.structureTransformer != null && !this.structureTransformer.transformEntity(entity)) {
            return false;
        }
        return super.addFreshEntity(entity);
    }

    @Override
    public boolean addFreshEntity(Entity arg0, SpawnReason arg1) {
        if (this.structureTransformer != null && !this.structureTransformer.transformEntity(arg0)) {
            return false;
        }
        return super.addFreshEntity(arg0, arg1);
    }

    // Paper start - Don't fire sync event during generation; don't override these methods so all entities are run through addFreshEntity
    // @Override
    // public void addFreshEntityWithPassengers(Entity entity) {
    //     if (this.structureTransformer != null && !this.structureTransformer.transformEntity(entity)) {
    //         return;
    //     }
    //     super.addFreshEntityWithPassengers(entity);
    // }
    //
    // @Override
    // public void addFreshEntityWithPassengers(Entity arg0, SpawnReason arg1) {
    //     if (this.structureTransformer != null && !this.structureTransformer.transformEntity(arg0)) {
    //         return;
    //     }
    //     super.addFreshEntityWithPassengers(arg0, arg1);
    // }
    // Paper end - Don't fire sync event during generation; don't override these methods

    public boolean setCraftBlock(BlockPos position, CraftBlockState craftBlockState, int i, int j) {
        if (this.structureTransformer != null) {
            craftBlockState = this.structureTransformer.transformCraftState(craftBlockState);
        }
        return this.setTransformedBlock(position, craftBlockState, i, j);
    }

    public void transformLootTable(BlockPos position, CraftBlockState proposed, BlockEntity owner) {
        CraftBlockState result = this.structureTransformer.transformCraftState(proposed);
        // A data marker normally changes only the block entity. Replacing the same waterlogged
        // block here would enqueue its post-processing a second time.
        if (result instanceof CraftBlockEntityState<?> entity && this.getBlockState(position) == result.getHandle()
                && this.getBlockEntity(position) == owner) {
            this.applySnapshot(owner, entity);
        } else {
            this.setTransformedBlock(position, result, 3, 512);
        }
    }

    private void applySnapshot(BlockEntity owner, CraftBlockEntityState<?> entity) {
        var tag = entity.getSnapshotNBT();
        // Vanilla's tryLoadLootTable leaves the previous table intact when the tag is absent.
        if (owner instanceof net.minecraft.world.RandomizableContainer loot && !tag.contains("LootTable", 8)) {
            loot.setLootTable(null, 0L);
        }
        owner.loadWithComponents(tag, this.registryAccess());
    }

    private boolean setTransformedBlock(BlockPos position, CraftBlockState craftBlockState, int i, int j) {
        // This code is based on the method 'net.minecraft.world.level.levelgen.structure.StructurePiece#placeBlock'
        // It ensures that any kind of block is updated correctly upon placing it
        BlockState iblockdata = craftBlockState.getHandle();
        boolean result = super.setBlock(position, iblockdata, i, j);
        FluidState fluid = this.getFluidState(position);
        if (!fluid.isEmpty()) {
            this.scheduleTick(position, fluid.getType(), 0);
        }
        if (StructurePiece.SHAPE_CHECK_BLOCKS.contains(iblockdata.getBlock())) {
            this.getChunk(position).markPosForPostprocessing(position);
        }
        BlockEntity tileEntity = this.getBlockEntity(position);
        if (tileEntity != null && craftBlockState instanceof CraftBlockEntityState<?> craftEntityState) {
            this.applySnapshot(tileEntity, craftEntityState);
        }
        return result;
    }

    public boolean setCraftBlock(BlockPos position, CraftBlockState craftBlockState, int i) {
        return this.setCraftBlock(position, craftBlockState, i, 512);
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int maxUpdateDepth) {
        if (!this.canTransformBlocks()) {
            return super.setBlock(pos, state, flags, maxUpdateDepth);
        }
        return this.setCraftBlock(pos, (CraftBlockState) CraftBlockStates.getBlockState(this, pos, state, null), flags, maxUpdateDepth);
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags) {
        return this.setBlock(pos, state, flags, 512);
    }

    @Override
    public @NonNull BlockState getBlockState(BlockPos pos) {
        // Youer start - guard against out-of-bounds chunk access from structure processors during parallel world gen (C2ME)
        if (this.getHandle() instanceof net.minecraft.server.level.WorldGenRegion region) {
            int chunkX = SectionPos.blockToSectionCoord(pos.getX());
            int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
            if (!region.hasChunk(chunkX, chunkZ)) {
                return Blocks.AIR.defaultBlockState();
            }
        }
        // Youer end
        return super.getBlockState(pos);
    }
}
