package ci.benchmark;

import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/** Compiled once, same bytecode on the original fork, Youer, Paper and Purpur. */
public final class BukkitBenchmark extends JavaPlugin {
    private static final class StructureListener implements org.bukkit.event.Listener {
        private final org.bukkit.NamespacedKey key;

        StructureListener(JavaPlugin plugin) {
            key = new org.bukkit.NamespacedKey(plugin, "wreck");
        }

        @org.bukkit.event.EventHandler
        public void generate(org.bukkit.event.world.AsyncStructureGenerateEvent event) {
            if (event.getChunkX() != -256 || (event.getChunkZ() != -255 && event.getChunkZ() != -254)) return;
            event.setBlockTransformer(key, (region, x, y, z, current, previous) -> {
                if (current instanceof org.bukkit.block.Chest chest && chest.getLootTable() != null
                        && chest.getBlockData() instanceof org.bukkit.block.data.Waterlogged fluid && fluid.isWaterlogged()) {
                    chest.setCustomName("wreck-" + x + "-" + z);
                }
                return current;
            });
        }
    }

    @Override public void onEnable() {
        if (Boolean.getBoolean("bench.transform")) {
            Bukkit.getPluginManager().registerEvents(new StructureListener(this), this);
            return;
        }
        World world = Bukkit.getWorlds().get(0);
        if ("stream".equals(System.getProperty("bench.phase"))) {
            StreamWorkload workload = new StreamWorkload(this, world);
            Bukkit.getPluginManager().registerEvents(workload, this);
            Bukkit.getScheduler().runTaskTimer(this, workload::tick, 1, 1);
            return;
        }
        if (Boolean.getBoolean("bench.players")) {
            PlayerWorkload workload = new PlayerWorkload() {
                private final org.bukkit.entity.Player[] players = new org.bukkit.entity.Player[CLIENTS];
                private final org.bukkit.Location check = new org.bukkit.Location(world, 0, 0, 0);

                @Override protected void pin(int x, int z) {
                    world.setChunkForceLoaded(x, z, true);
                    world.getChunkAt(x, z);
                }
                @Override protected java.util.UUID stand(double x, double z) {
                    var stand = world.spawn(new org.bukkit.Location(world, x, -60, z), org.bukkit.entity.ArmorStand.class);
                    stand.setGravity(false);
                    stand.setInvulnerable(true);
                    return stand.getUniqueId();
                }
                @Override protected boolean online(int index) {
                    return (players[index] = Bukkit.getPlayerExact(name(index))) != null;
                }
                @Override protected void teleport(int index, double x, double z) {
                    if (!players[index].teleport(new org.bukkit.Location(world, x, -60, z))) {
                        throw new AssertionError("Teleport failed " + index);
                    }
                }
                @Override protected void signal(int index, String message) { players[index].sendMessage(message); }
                @Override protected double position(int index, double z) {
                    var player = players[index];
                    if (!player.isOnline() || player.getWorld() != world) return Double.NaN;
                    player.getLocation(check);
                    return check.getZ() == z && check.getY() == -60 ? check.getX() : Double.NaN;
                }
                @Override protected long[] tickTimes() { return Bukkit.getServer().getTickTimes(); }
                @Override protected void stop() { Bukkit.shutdown(); }
            };
            Bukkit.getScheduler().runTaskTimer(this, workload::tick, 1, 1);
            return;
        }
        ChunkWorkload workload = new ChunkWorkload() {
            @Override protected void request(int x, int z, boolean urgent, Consumer<Boolean> completion) {
                world.getChunkAtAsync(x, z, true, urgent).whenComplete((chunk, error) -> {
                    boolean valid = error == null && chunk != null && chunk.getX() == x && chunk.getZ() == z
                            && Bukkit.isPrimaryThread();
                    String rejection = valid ? null : "null=" + (chunk == null) + " primary=" + Bukkit.isPrimaryThread() + " cause=" + error;
                    try {
                        // Bukkit does not promise to keep a chunk resident after its callback returns.
                        if (valid && reading) {
                            if (!chunk.isLoaded()) {
                                valid = false;
                                rejection = "not loaded";
                            } else {
                                Material actual = chunk.getBlock(markerX(x), markerY(x, z), markerZ(z)).getType();
                                valid = actual == Material.EMERALD_BLOCK;
                                if (!valid) rejection = "marker=" + actual;
                            }
                        }
                        if (valid && !direct && !urgent) {
                            valid = world.addPluginChunkTicket(x, z, BukkitBenchmark.this);
                            if (!valid) rejection = "duplicate ticket";
                        }
                    } catch (RuntimeException failure) {
                        valid = false;
                        rejection = failure.toString();
                    }
                    if (!valid) System.out.println("CHUNK_BENCH rejected phase=" + System.getProperty("bench.phase") + " x=" + x
                            + " z=" + z + " urgent=" + urgent + " reason=" + rejection);
                    completion.accept(valid);
                });
            }
            @Override protected boolean release(int x, int z) {
                if (direct && !world.isChunkLoaded(x, z)) return true;
                boolean removed = direct || world.removePluginChunkTicket(x, z, BukkitBenchmark.this);
                return world.unloadChunkRequest(x, z) && removed;
            }
            @Override protected void ensureFull(int x, int z) { world.getChunkAt(x, z); }
            @Override protected boolean loaded(int x, int z) { return world.isChunkLoaded(x, z); }
            @Override protected boolean entityTicking(int x, int z) {
                return world.isChunkLoaded(x, z) && world.getChunkAt(x, z).getLoadLevel() == org.bukkit.Chunk.LoadLevel.ENTITY_TICKING;
            }
            @Override protected boolean hot(int x, int z) {
                var chunk = world.getChunkAtAsync(x, z, true, false).getNow(null);
                return chunk != null && chunk.getX() == x && chunk.getZ() == z;
            }
            @Override protected boolean marker(int x, int z, boolean write) {
                var block = world.getBlockAt(x * 16 + markerX(x), markerY(x, z), z * 16 + markerZ(z));
                if (write) block.setType(Material.EMERALD_BLOCK, false);
                return block.getType() == Material.EMERALD_BLOCK;
            }
            @Override protected void pin(int x, int z, boolean forced) { world.setChunkForceLoaded(x, z, forced); }
            @Override protected long[] tickTimes() { return Bukkit.getServer().getTickTimes(); }
            @Override protected void shutdown() { Bukkit.shutdown(); }
        };
        if (workload.support) {
            Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                @org.bukkit.event.EventHandler
                public void loaded(org.bukkit.event.world.ChunkLoadEvent event) {
                    if (event.getWorld() == world) {
                        workload.onLoad(event.getChunk().getX(), event.getChunk().getZ(), event.isNewChunk());
                    }
                }
            }, this);
        }
        Bukkit.getScheduler().runTaskTimer(this, workload::tick, 1, 1);
    }
}
