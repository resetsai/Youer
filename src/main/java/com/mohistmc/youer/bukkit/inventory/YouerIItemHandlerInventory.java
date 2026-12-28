package com.mohistmc.youer.bukkit.inventory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import org.apache.commons.lang3.tuple.Pair;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftHumanEntity;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.craftbukkit.util.CraftLocation;
import org.bukkit.entity.HumanEntity;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.Nullable;

/**
 * @author Mgazul
 * @date 2025/11/30 01:30
 */
public class YouerIItemHandlerInventory implements Container {

    private final IItemHandler delegate;

    @Nullable
    private final Container original;

    @Nullable
    private final Object nmsOwner;

    private final List<HumanEntity> transaction = new ArrayList<>();

    public YouerIItemHandlerInventory(IItemHandler delegate, @Nullable Object nmsOwner) {
        this(delegate, nmsOwner, InventoryOwner.getContainer(delegate));
    }

    public YouerIItemHandlerInventory(IItemHandler delegate, @Nullable Object nmsOwner, @Nullable Container original) {
        this.nmsOwner = nmsOwner;
        this.delegate = delegate;
        this.original = original;
    }

    public YouerIItemHandlerInventory(Pair<IItemHandler, Object> input) {
        this(input.getLeft(), input.getRight());
    }

    private boolean detached() {
        return nmsOwner instanceof BlockEntity block && block.isRemoved()
                || nmsOwner instanceof Entity entity && entity.isRemoved();
    }

    @Override
    public int getContainerSize() {
        return detached() ? 0 : delegate.getSlots();
    }

    @Override
    public List<ItemStack> getContents() {
        int count = getContainerSize();
        List<ItemStack> contents = new ArrayList<>(count);
        for (int slot = 0; slot < count; ++slot) contents.add(getItem(slot));
        return contents;
    }

    @Override
    public boolean isEmpty() {
        for (int i = 0, count = getContainerSize(); i < count; ++i) {
            if (!delegate.getStackInSlot(i).isEmpty()) return false;
        }
        return true;
    }

    @Override
    public ItemStack getItem(int slot) {
        return detached() ? ItemStack.EMPTY : delegate.getStackInSlot(slot).copy();
    }

    @Override
    public ItemStack removeItem(int slot, int amount) {
        if (detached()) return ItemStack.EMPTY;
        ItemStack taken = delegate.extractItem(slot, amount, false);
        if (!taken.isEmpty()) setChanged();
        return taken;
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        return detached() ? ItemStack.EMPTY : delegate.extractItem(slot, Integer.MAX_VALUE, false);
    }

    @Override
    public void setItem(int slot, ItemStack value) {
        if (!detached() && replace(delegate, slot, value)) setChanged();
    }

    /** Return true when the handler was mutated. Never extract and then try an unrelated insertion. */
    public static boolean replace(IItemHandler handler, int slot, ItemStack value) {
        ItemStack old = handler.getStackInSlot(slot);
        if (ItemStack.matches(old, value)) return false;
        boolean same = !old.isEmpty() && !value.isEmpty() && ItemStack.isSameItemSameComponents(old, value);
        int delta = value.getCount() - old.getCount();
        if (!value.isEmpty() && (!same || delta > 0)
                && (!handler.isItemValid(slot, value) || value.getCount() > handler.getSlotLimit(slot))) return false;
        if (handler instanceof IItemHandlerModifiable writable) {
            writable.setStackInSlot(slot, value.copy());
            return true;
        }

        // Without an explicit setter, swapping item types is not atomic.
        // For quantity changes, simulate the requested delta before committing it.
        if (!old.isEmpty() && !value.isEmpty() && !same) return false;
        if (delta < 0) {
            ItemStack simulated = handler.extractItem(slot, -delta, true);
            if (simulated.getCount() != -delta || !ItemStack.isSameItemSameComponents(old, simulated)) return false;
            return !handler.extractItem(slot, -delta, false).isEmpty();
        }
        if (delta == 0) return false;
        ItemStack add = value.copyWithCount(delta);
        if (!handler.insertItem(slot, add, true).isEmpty()) return false;
        return handler.insertItem(slot, add, false).getCount() < delta;
    }

    /** Bounded traversal for filtered, output-only and rate-limited slots. */
    public HashMap<Integer, org.bukkit.inventory.ItemStack> transfer(boolean insert, org.bukkit.inventory.ItemStack... requests) {
        HashMap<Integer, org.bukkit.inventory.ItemStack> remaining = new HashMap<>();
        boolean changed = false;
        try {
            for (int i = 0; i < requests.length; ++i) {
                if (requests[i] == null) throw new IllegalArgumentException("ItemStack cannot be null");
                ItemStack wanted = CraftItemStack.asNMSCopy(requests[i]);
                int amount = wanted.getCount();
                // Merge into matching stacks first. Each slot is visited at most once per pass.
                for (int pass = 0; pass < (insert ? 2 : 1) && amount > 0; ++pass) {
                    for (int slot = 0, n = getContainerSize(); slot < n && amount > 0 && !detached(); ++slot) {
                        ItemStack current = delegate.getStackInSlot(slot);
                        if (pass == 0 ? !ItemStack.isSameItemSameComponents(current, wanted) : !current.isEmpty()) continue;
                        int moved;
                        if (insert) {
                            ItemStack rest = delegate.insertItem(slot, wanted.copyWithCount(amount), false);
                            moved = amount - rest.getCount();
                        } else {
                            ItemStack taken = delegate.extractItem(slot, amount, false);
                            moved = taken.getCount();
                        }
                        if (moved < 0 || moved > amount) throw new IllegalStateException("Invalid item transfer " + moved);
                        if (moved != 0) {
                            amount -= moved;
                            changed = true;
                        }
                    }
                }
                if (amount > 0) remaining.put(i, CraftItemStack.asBukkitCopy(wanted.copyWithCount(amount)));
            }
        } finally {
            if (changed) setChanged();
        }
        return remaining;
    }

    @Override
    public int getMaxStackSize() {
        int maxStack = 0;
        for (int i = 0, n = getContainerSize(); i < n; ++i) {
            final int limit = delegate.getSlotLimit(i);
            if (limit > maxStack) {
                maxStack = limit;
            }
        }
        return maxStack;
    }

    @Override
    public void setChanged() {
        if (detached()) return;
        if (original != null) {
            original.setChanged();
        } else if (nmsOwner != null) {
            if (nmsOwner instanceof BlockEntity be) {
                be.setChanged();
            }
        }
    }

    @Override
    public boolean stillValid(Player p_18946_) {
        if (original != null) {
            return original.stillValid(p_18946_);
        } else if (nmsOwner != null) {
            if (nmsOwner instanceof BlockEntity be) {
                return Container.stillValidBlockEntity(be, p_18946_);
            } else if (nmsOwner instanceof Entity entity) {
                return p_18946_.canInteractWithEntity(entity, 4.0F);
            }
        }
        return true;
    }

    @Override
    public boolean canPlaceItem(int i, ItemStack arg) {
        return !detached() && delegate.isItemValid(i, arg);
    }

    @Override
    public void clearContent() {
        boolean changed = false;
        try {
            for (int slot = 0, n = getContainerSize(); slot < n; ++slot) {
                changed |= !removeItemNoUpdate(slot).isEmpty();
            }
        } finally {
            if (changed) setChanged();
        }
    }

    @Override
    public void onOpen(CraftHumanEntity who) {
        transaction.add(who);
    }

    @Override
    public void onClose(CraftHumanEntity who) {
        transaction.remove(who);
    }

    @Override
    public List<HumanEntity> getViewers() {
        return transaction;
    }

    @Override
    public InventoryHolder getOwner() {
        if (original != null) {
            return original.getOwner();
        } else if (nmsOwner != null) {
            if (nmsOwner instanceof BlockEntity be) {
                return be.getOwner(); // BlockEntity
            } else if (nmsOwner instanceof Entity entity) {
                return entity.getBukkitEntity() instanceof InventoryHolder result ? result : null; // Entity
            }
        }
        return null;
    }

    @Override
    public void setMaxStackSize(int size) {
    }

    @Override
    public Location getLocation() {
        if (original != null) {
            return original.getLocation();
        } else if (nmsOwner != null) {
            if (nmsOwner instanceof BlockEntity be) {
                return CraftLocation.toBukkit(be.getBlockPos(), be.getLevel());
            } else if (nmsOwner instanceof Entity entity) {
                return CraftLocation.toBukkit(entity.position(), entity.level().getWorld());
            }
        }
        return null;
    }
}
