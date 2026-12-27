package ci.benchmark;

import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/** Compiled once, same bytecode on the original fork, Youer, Paper and Purpur. */
public final class BukkitBenchmark extends JavaPlugin {
    @Override public void onEnable() {
        World world = Bukkit.getWorlds().get(0);
        ChunkWorkload workload = new ChunkWorkload() {
            @Override protected void request(int x, int z, boolean urgent, Consumer<Boolean> completion) {
                world.getChunkAtAsync(x, z, true, urgent).whenComplete((chunk, error) -> {
                    boolean valid = error == null && chunk != null && chunk.getX() == x && chunk.getZ() == z
                            && Bukkit.isPrimaryThread();
                    try {
                        // Bukkit does not promise to keep a chunk resident after its callback returns.
                        if (valid && !urgent) valid = world.addPluginChunkTicket(x, z, BukkitBenchmark.this);
                    } catch (RuntimeException failure) {
                        valid = false;
                    }
                    completion.accept(valid);
                });
            }
            @Override protected boolean release(int x, int z) {
                boolean removed = world.removePluginChunkTicket(x, z, BukkitBenchmark.this);
                return world.unloadChunkRequest(x, z) && removed;
            }
            @Override protected boolean loaded(int x, int z) { return world.isChunkLoaded(x, z); }
            @Override protected boolean hot(int x, int z) {
                var chunk = world.getChunkAtAsync(x, z, true, false).getNow(null);
                return chunk != null && chunk.getX() == x && chunk.getZ() == z;
            }
            @Override protected boolean marker(int x, int z, boolean write) {
                var block = world.getBlockAt(x * 16 + 7, 238, z * 16 + 7);
                if (write) block.setType(Material.EMERALD_BLOCK, false);
                return block.getType() == Material.EMERALD_BLOCK;
            }
            @Override protected void pin(int x, int z, boolean forced) { world.setChunkForceLoaded(x, z, forced); }
            @Override protected long[] tickTimes() { return Bukkit.getServer().getTickTimes(); }
            @Override protected void shutdown() { Bukkit.shutdown(); }
        };
        Bukkit.getScheduler().runTaskTimer(this, workload::tick, 1, 1);
    }
}
