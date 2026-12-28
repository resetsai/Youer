package com.mohistmc.youer.bukkit.block;

import com.mohistmc.youer.bukkit.inventory.YouerIItemHandlerInventory;
import io.papermc.paper.adventure.PaperAdventure;
import java.util.BitSet;
import net.minecraft.world.LockCode;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Container;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.craftbukkit.util.CraftChatMessage;
import org.bukkit.inventory.Inventory;

/**
 * Container state for block entities that have no dedicated CraftBukkit state.
 *
 * <p>Modded storage blocks register their own {@link BlockEntityType}, so {@code getState()}
 * returned a plain {@code CraftBlockState} and plugins could not see the contents at all.
 *
 * <p>Used only when the block entity has no dedicated state and either implements
 * {@link net.minecraft.world.Container} or exposes an item handler capability.
 *
 * @author Mgazul
 */
public class CraftModdedContainer extends CraftBlockEntityState<BlockEntity> implements Container {

    private final IItemHandler itemHandler;
    /**
     * Detached copy of the contents of an item handler backed block entity.
     * {@code null} for block entities that are a {@link net.minecraft.world.Container}.
     */
    private final HandlerSnapshot snapshotItems;

    public CraftModdedContainer(World world, BlockEntity tileEntity) {
        this(world, tileEntity, (tileEntity instanceof net.minecraft.world.Container) ? null : findItemHandler(tileEntity));
    }

    public CraftModdedContainer(World world, BlockEntity tileEntity, IItemHandler itemHandler) {
        super(world, tileEntity);

        this.itemHandler = itemHandler;
        this.snapshotItems = itemHandler == null || !this.isSnapshot() ? null : capture(itemHandler);
    }

    protected CraftModdedContainer(CraftModdedContainer state, Location location) {
        super(state, location);

        // a copy must not keep using the source block's live handler (#624)
        this.itemHandler = null;
        this.snapshotItems = state.snapshotItems != null ? state.snapshotItems.copy()
                : state.itemHandler == null ? null : capture(state.itemHandler);
    }

    /**
     * Creates the container state, or returns null if the block entity cannot be exposed.
     */
    public static CraftModdedContainer create(World world, BlockEntity tileEntity) {
        try {
            if (tileEntity instanceof net.minecraft.world.Container) {
                return new CraftModdedContainer(world, tileEntity);
            }

            IItemHandler itemHandler = findItemHandler(tileEntity);
            if (itemHandler != null) {
                return new CraftModdedContainer(world, tileEntity, itemHandler);
            }
        } catch (Throwable throwable) {
            if (throwable instanceof ThreadDeath) {
                throw (ThreadDeath) throwable;
            }
            // a broken mod must not break block state creation
            return null;
        }

        return null;
    }

    private static IItemHandler findItemHandler(BlockEntity tileEntity) {
        try {
            Level level = tileEntity.getLevel();
            if (level == null) {
                return null;
            }

            return level.getCapability(Capabilities.ItemHandler.BLOCK, tileEntity.getBlockPos(), tileEntity.getBlockState(), tileEntity, null);
        } catch (Throwable throwable) {
            if (throwable instanceof ThreadDeath) {
                throw (ThreadDeath) throwable;
            }
            return null;
        }
    }

    private record HandlerSnapshot(SimpleContainer slots, BitSet unreadable) {
        HandlerSnapshot copy() {
            int count = slots.getContainerSize();
            SimpleContainer clone = new SimpleContainer(count);
            for (int i = 0; i < count; ++i) clone.getContents().set(i, slots.getItem(i).copy());
            return new HandlerSnapshot(clone, unreadable == null ? null : (BitSet)unreadable.clone());
        }
    }

    private static HandlerSnapshot capture(IItemHandler handler) {
        int count;
        try {
            count = handler.getSlots();
        } catch (RuntimeException unavailable) {
            return new HandlerSnapshot(new SimpleContainer(0), null);
        }
        SimpleContainer slots = new SimpleContainer(count);
        BitSet unreadable = null;
        for (int i = 0; i < count; ++i) {
            try {
                // SimpleContainer.setItem clamps large modded stacks to a vanilla stack limit.
                slots.getContents().set(i, handler.getStackInSlot(i).copy());
            } catch (RuntimeException unavailable) {
                if (unreadable == null) unreadable = new BitSet(count);
                unreadable.set(i);
            }
        }
        return new HandlerSnapshot(slots, unreadable);
    }

    @Override
    public Inventory getInventory() {
        // a copied state has no live handler, its inventory is the captured snapshot
        if (!this.isPlaced() || (this.snapshotItems != null && this.itemHandler == null)) {
            return this.getSnapshotInventory();
        }

        if (this.itemHandler != null) {
            return this.createItemHandlerInventory(this.getTileEntity());
        }

        return this.createInventory(this.getTileEntity());
    }

    @Override
    public Inventory getSnapshotInventory() {
        if (this.snapshotItems != null) {
            return new CraftInventory(this.snapshotItems.slots);
        }

        if (this.itemHandler != null) {
            // snapshots are disabled or could not be captured
            return this.createItemHandlerInventory(this.getTileEntity());
        }

        return this.createInventory(this.getSnapshot());
    }

    private Inventory createItemHandlerInventory(BlockEntity tileEntity) {
        // the handler is backed by the block entity in the world, use it as the owner
        return new CraftInventory(new YouerIItemHandlerInventory(this.itemHandler, tileEntity));
    }

    private Inventory createInventory(BlockEntity tileEntity) {
        if (tileEntity instanceof net.minecraft.world.Container container) {
            return new CraftInventory(container);
        }

        return new CraftInventory(new SimpleContainer(0));
    }

    private BaseContainerBlockEntity getLockableContainer() {
        BlockEntity snapshot = this.getSnapshot();
        if (snapshot instanceof BaseContainerBlockEntity container) {
            return container;
        }

        BlockEntity tileEntity = this.getTileEntity();
        return (tileEntity instanceof BaseContainerBlockEntity container) ? container : null;
    }

    @Override
    public boolean isLocked() {
        BaseContainerBlockEntity container = this.getLockableContainer();

        return container != null && !container.lockKey.key().isEmpty();
    }

    @Override
    public String getLock() {
        BaseContainerBlockEntity container = this.getLockableContainer();

        return container != null ? container.lockKey.key() : "";
    }

    @Override
    public void setLock(String key) {
        BaseContainerBlockEntity container = this.getLockableContainer();
        if (container != null) {
            container.lockKey = (key == null) ? LockCode.NO_LOCK : new LockCode(key);
        }
    }

    @Override
    public String getCustomName() {
        BaseContainerBlockEntity container = this.getLockableContainer();
        if (container == null || container.name == null) {
            return null;
        }

        return CraftChatMessage.fromComponent(container.getCustomName());
    }

    @Override
    public void setCustomName(String name) {
        BaseContainerBlockEntity container = this.getLockableContainer();
        if (container != null) {
            container.name = CraftChatMessage.fromStringOrNull(name);
        }
    }

    @Override
    public net.kyori.adventure.text.Component customName() {
        BaseContainerBlockEntity container = this.getLockableContainer();
        if (container == null || !container.hasCustomName()) {
            return null;
        }

        return PaperAdventure.asAdventure(container.getCustomName());
    }

    @Override
    public void customName(net.kyori.adventure.text.Component customName) {
        BaseContainerBlockEntity container = this.getLockableContainer();
        if (container != null) {
            container.name = (customName != null) ? PaperAdventure.asVanilla(customName) : null;
        }
    }

    @Override
    protected void applyTo(BlockEntity tileEntity) {
        if (this.itemHandler != null || this.snapshotItems != null) {
            if (tileEntity == null || tileEntity == this.getSnapshot() || tileEntity.isRemoved()) return;
            // A mod's private NBT may contain its entire machine, including the slot
            // layout and energy buffers. Replaying it would bypass the capability.
            var source = this.getSnapshot().persistentDataContainer;
            if (source != tileEntity.persistentDataContainer) {
                tileEntity.persistentDataContainer.clear();
                source.copyTo(tileEntity.persistentDataContainer, true);
            }
            if (this.snapshotItems != null) this.applySnapshotItems(tileEntity);
            return;
        }
        super.applyTo(tileEntity);
        if (tileEntity instanceof BaseContainerBlockEntity container
                && this.getSnapshot() instanceof BaseContainerBlockEntity snapshot && snapshot.name == null) {
            container.name = null;
        }
    }

    private void applySnapshotItems(BlockEntity tileEntity) {
        IItemHandler handler = findItemHandler(tileEntity);
        if (handler == null) return;
        int count;
        try {
            count = Math.min(handler.getSlots(), this.snapshotItems.slots.getContainerSize());
        } catch (RuntimeException unavailable) {
            return;
        }
        for (int i = 0; i < count && !tileEntity.isRemoved(); ++i) {
            if (this.snapshotItems.unreadable != null && this.snapshotItems.unreadable.get(i)) continue;
            try {
                YouerIItemHandlerInventory.replace(handler, i, this.snapshotItems.slots.getItem(i));
            } catch (RuntimeException unavailable) {
                // A filtered or newly unavailable slot cannot be written safely.
            }
        }
    }

    @Override
    public CraftModdedContainer copy() {
        return new CraftModdedContainer(this, null);
    }

    @Override
    public CraftModdedContainer copy(Location location) {
        return new CraftModdedContainer(this, location);
    }
}
