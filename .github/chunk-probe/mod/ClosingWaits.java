package ci.modprobe;

import com.mohistmc.youer.chunk.ChunkRelighter;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;

/** Exercise sibling waits during a live world unload, while the server is still running. */
public final class ClosingWaits implements Listener {
    private final Consumer<String> mark;
    private boolean armed = true;
    private int callbacks;

    private ClosingWaits(Consumer<String> mark) {
        this.mark = mark;
    }

    static void install(Consumer<String> mark) {
        var plugins = Bukkit.getPluginManager();
        plugins.registerEvents(new ClosingWaits(mark), plugins.getPlugin("ChunkProbe"));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unloading(WorldUnloadEvent event) {
        if (!armed || !event.getWorld().getName().equals("probe-extra")) return;
        armed = false;
        var level = ((CraftWorld)event.getWorld()).getHandle();
        level.getChunk(0, 0);
        StatusViewTest.closing(level, mark);
        var bridge = level.getChunkSource().youerRequests;
        var command = ChunkRelighter.run(level, List.of(new ChunkPos(0, 0)), false);
        var a = bridge.waitForRepair(0, 0);
        var b = bridge.waitForRepair(0, 0);
        var recovery = bridge.<Void>track().exceptionallyCompose(error ->
                level.getServer().overworld().getWorld().getChunkAtAsync(-176, -105, true, true).thenAccept(chunk -> {
                    if (chunk == null || chunk.getWorld() == event.getWorld()) throw new AssertionError("Wrong recovery world");
                }));
        if (a == null || b == null || command.isDone() || a.isDone() || b.isDone()) {
            throw new AssertionError("Repairs did not overlap world close");
        }
        a.whenComplete((result, error) -> check(error, b, command, recovery));
        b.whenComplete((result, error) -> check(error, a, command, recovery));
    }

    private void check(Throwable error, CompletableFuture<?> sibling, CompletableFuture<?> command,
                       CompletableFuture<?> recovery) {
        try {
            if (!(error instanceof RejectedExecutionException) || !Bukkit.isPrimaryThread()) {
                throw new AssertionError("Unexpected close callback", error);
            }
            for (var future : List.of(sibling, command)) {
                try {
                    future.orTimeout(5, TimeUnit.SECONDS).join();
                    throw new AssertionError("Accepted a repair after close");
                } catch (CompletionException failure) {
                    if (!(failure.getCause() instanceof RejectedExecutionException)) throw failure;
                }
            }
            recovery.orTimeout(10, TimeUnit.SECONDS).join();
            if (++callbacks == 2) mark.accept("SIBLING_WAITS");
        } catch (Throwable failure) {
            mark.accept("FAIL closing waits " + failure);
        }
    }
}
