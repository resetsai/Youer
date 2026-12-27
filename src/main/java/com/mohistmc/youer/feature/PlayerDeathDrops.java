package com.mohistmc.youer.feature;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.neoforged.neoforge.common.CommonHooks;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.event.entity.PlayerDeathEvent;

/** One Bukkit decision for inventory, player loot tables and plugin-added drops.
 * Keep actual modded item entities until NeoForge has seen the final list. */
public final class PlayerDeathDrops {
    private final IdentityHashMap<org.bukkit.inventory.ItemStack, ItemEntity> originals = new IdentityHashMap<>();
    private final List<org.bukkit.inventory.ItemStack> drops = new ArrayList<>();
    private final List<ItemEntity> entities = new ArrayList<>();

    public PlayerDeathDrops(ServerPlayer player, boolean keepInventory) {
        if (keepInventory) return;
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); ++slot) {
            ItemStack item = inventory.getItem(slot);
            if (canDrop(item)) drops.add(CraftItemStack.asCraftMirror(item.copy()).markForInventoryDrop());
        }
    }

    private static boolean canDrop(ItemStack item) {
        return !item.isEmpty() && !EnchantmentHelper.has(item, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP);
    }

    public List<ItemEntity> capture() {
        return entities;
    }

    public List<org.bukkit.inventory.ItemStack> prepare() {
        for (ItemEntity entity : entities) {
            var stack = CraftItemStack.asCraftMirror(entity.getItem());
            originals.put(stack, entity);
            drops.add(stack);
        }
        entities.clear();
        return drops;
    }

    private static void retain(ServerPlayer player, PlayerDeathEvent event) {
        var inventory = player.getInventory();
        // Keep equal stacks one for one, in their original slots (including armour
        // and offhand). Unmatched entries are new grants supplied by a plugin.
        var remaining = event.getItemsToKeep();
        for (int slot = 0; slot < inventory.getContainerSize(); ++slot) {
            ItemStack item = inventory.getItem(slot);
            if (item.isEmpty()) continue;
            if (!remaining.isEmpty() && canDrop(item) && remaining.remove(CraftItemStack.asCraftMirror(item))) continue;
            inventory.setItem(slot, ItemStack.EMPTY);
        }
        for (var extra : remaining) {
            if (extra == null || extra.isEmpty()) continue;
            for (var overflow : event.getEntity().getInventory().addItem(extra.clone()).values()) {
                // Capture excess grants alongside ordinary drops for the same NeoForge event.
                player.drop(CraftItemStack.asNMSCopy(overflow), true, false, false);
            }
        }
    }

    public void finish(ServerPlayer player, DamageSource source, PlayerDeathEvent event, boolean recentlyHit) {
        var parent = player.captureDrops(entities);
        try {
            for (var stack : event.getDrops()) {
                if (stack == null || stack.isEmpty()) continue;
                var original = originals.remove(stack);
                if (original != null) {
                    original.setItem(CraftItemStack.asNMSCopy(stack));
                    entities.add(original);
                } else {
                    // Independent copies also cover plugins retaining an item and
                    // explicitly leaving a copy in the drops list.
                    player.drop(CraftItemStack.asNMSCopy(stack), true, false, false);
                }
            }
            if (!event.getKeepInventory()) retain(player, event);
        } finally {
            player.captureDrops(parent);
        }
        if (!CommonHooks.onLivingDrops(player, source, entities, recentlyHit)) {
            if (parent != null) parent.addAll(entities);
            else for (var item : entities) player.level().addFreshEntity(item);
        }
    }
}
