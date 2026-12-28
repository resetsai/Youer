package ci.structure;

import org.bukkit.NamespacedKey;
import org.bukkit.block.Chest;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.AsyncStructureGenerateEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Loaded alongside the native terrain probe, with no shared driver classes. */
public final class ShipwreckProbe extends JavaPlugin implements Listener {
    private NamespacedKey key;

    @Override public void onEnable() {
        key = new NamespacedKey(this, "wreck");
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler public void generate(AsyncStructureGenerateEvent event) {
        if (event.getChunkX() != -256 || (event.getChunkZ() != -255 && event.getChunkZ() != -254)) return;
        event.setBlockTransformer(key, (region, x, y, z, current, previous) -> {
            if (current instanceof Chest chest && chest.getLootTable() != null) {
                if (!(chest.getBlockData() instanceof Waterlogged fluid) || !fluid.isWaterlogged()) {
                    throw new AssertionError("Dry chest passed to transformer at " + x + "," + y + "," + z);
                }
                if (!(previous.getWorld() instanceof Chest old) || old.getLootTable() != null) {
                    throw new AssertionError("Previous world state already has the marker's loot table");
                }
                if (x == -4093) chest.setLootTable(null);
                if (x == -4090) chest.setSeed(417109L);
                chest.setCustomName("wreck-" + x + "-" + z);
            }
            return current;
        });
    }
}
