package ci.probe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Only installed in a new CI world. X=1023/1024 crosses a chunk and a region boundary. */
public final class ChunkProbe extends JavaPlugin {
    private final String phase = System.getProperty("youer.probe.phase");
    private final boolean write = "write".equals(phase);
    private final long[] ticks = new long[4096];
    private int count;
    private long last;
    private long start;
    private boolean done;
    private World world;

    @Override public void onEnable() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            long now = System.nanoTime();
            if (last != 0 && count < ticks.length) ticks[count++] = now - last;
            last = now;
        }, 1, 1);
        later(10, this::startProbe);
        later(2400, () -> { throw new AssertionError("Timed out waiting for chunk callbacks"); });
    }

    private void startProbe() {
        world = Bukkit.getWorlds().get(0);
        start = System.nanoTime();
        List<CompletableFuture<Chunk>> reads = new ArrayList<>();
        reads.add(world.getChunkAtAsync(8192, 8192, false, false));
        // 64 unique requests and eight urgent duplicates.
        for (int x = 60; x < 68; ++x) {
            for (int z = 60; z < 68; ++z) {
                reads.add(world.getChunkAtAsync(x, z, write, false));
            }
            reads.add(world.getChunkAtAsync(x, 64, write, true));
        }
        CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).whenComplete((unused, failure) -> {
            boolean onMain = Bukkit.isPrimaryThread();
            later(1, () -> {
                if (failure != null) throw new AssertionError(failure);
                require(onMain, "Async chunk completion outside server thread");
                require(reads.get(0).join() == null, "gen=false created a missing chunk");
                int i = 1;
                for (int x = 60; x < 68; ++x) {
                    for (int z = 60; z <= 68; ++z) {
                        Chunk chunk = reads.get(i++).join();
                        require(chunk != null && chunk.getX() == x && chunk.getZ() == (z == 68 ? 64 : z),
                                "Bad chunk result at " + x + " " + z + ", got " + chunk);
                    }
                }
                report();
                checkWorld();
            });
        });
    }

    private void report() {
        long[] samples = Arrays.copyOf(ticks, count);
        Arrays.sort(samples);
        getLogger().info("CHUNK_PROBE phase=" + phase + " unique=64 duplicates=8 durationMs="
                + (System.nanoTime() - start) / 1_000_000 + " tickSamples=" + count
                + " p95TickIntervalMs=" + samples[(count - 1) * 95 / 100] / 1_000_000.0
                + " maxTickIntervalMs=" + samples[count - 1] / 1_000_000.0);
    }

    private void checkWorld() {
        world.addPluginChunkTicket(63, 64, this);
        world.addPluginChunkTicket(64, 64, this);
        System.setProperty("youer.probe.regionReady", "true");
        Chunk source = world.getChunkAt(63, 64);
        require(world.getPluginChunkTickets(63, 64).contains(this), "Missing plugin ticket");
        require(!world.addPluginChunkTicket(63, 64, this), "Duplicate plugin ticket accepted");
        require(world.getPluginChunkTickets().get(this).size() == 2, "Unexpected plugin ticket count");
        require(Arrays.stream(world.getLoadedChunks()).anyMatch(c -> c.getX() == 63 && c.getZ() == 64), "Loaded chunk missing");
        require(source.getEntities() != null, "Missing entity snapshot");
        world.refreshChunk(63, 64);
        NamespacedKey key = new NamespacedKey(this, "persist");
        Block lamp = world.getBlockAt(1023, 100, 1030);
        Block neighbor = world.getBlockAt(1024, 100, 1030);
        if (write) {
            require(neighbor.getLightFromBlocks() == 0, "Unexpected initial block light");
            source.getPersistentDataContainer().set(key, PersistentDataType.INTEGER, 42);
            lamp.setType(Material.SEA_LANTERN);
        } else {
            require(lamp.getType() == Material.SEA_LANTERN, "Lamp not saved");
            require(Integer.valueOf(42).equals(source.getPersistentDataContainer().get(key, PersistentDataType.INTEGER)),
                    "Chunk persistent data not saved");
        }
        later(30, () -> {
            require(neighbor.getLightFromBlocks() == 14, "Light across region boundary: " + neighbor.getLightFromBlocks());
            if (write) {
                finish();
            } else {
                lamp.setType(Material.AIR);
                later(30, () -> {
                    require(neighbor.getLightFromBlocks() == 0, "Block light left behind after removal");
                    finish();
                });
            }
        });
    }

    private void finish() {
        world.removePluginChunkTickets(this);
        require(world.getPluginChunkTickets(63, 64).isEmpty(), "Plugin ticket leaked");
        later(60, () -> {
            done = true;
            getLogger().info("CHUNK_PROBE PASS " + phase);
            Bukkit.shutdown();
        });
    }

    private static void require(boolean valid, String why) {
        if (!valid) throw new AssertionError(why);
    }

    private void later(long delay, Runnable task) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (done) return;
            try {
                task.run();
            } catch (Throwable failure) {
                done = true;
                getLogger().severe("CHUNK_PROBE FAIL " + failure);
                failure.printStackTrace();
                Bukkit.shutdown();
            }
        }, delay);
    }
}
