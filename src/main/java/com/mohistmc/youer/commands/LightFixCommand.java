package com.mohistmc.youer.commands;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.mohistmc.youer.chunk.ChunkRelighter;
import com.mohistmc.youer.util.I18n;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.command.defaults.BukkitCommand;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Forces recalculation of light for all loaded chunks and resends them to clients.
 * Use after lighting data corruption.
 *
 * Sub-commands:
 *   /lightfix           — Recalculate light for all loaded chunks
 *   /lightfix <world>   — Recalculate light for a specific world
 *   /lightfix corrupt   — Simulate light corruption (for testing)
 *
 * @author Mgazul
 */
public class LightFixCommand extends BukkitCommand {

    public LightFixCommand(String name) {
        super(name);
        this.description = I18n.as("lightfix.description");
        this.usageMessage = "/lightfix [world|corrupt]";
        this.setPermission("youer.command.lightfix");
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (!testPermission(sender)) return true;
        boolean diagnostic = args.length != 0 && args[0].equalsIgnoreCase("corrupt");
        World target = null;
        if (diagnostic) {
            if (!(sender instanceof org.bukkit.entity.Player player)) {
                sender.sendMessage(I18n.as("lightfix.corrupt.onlyplayer"));
                return true;
            }
            target = player.getWorld();
        } else if (args.length > 0) {
            target = Bukkit.getWorld(args[0]);
            if (target == null) {
                sender.sendMessage(I18n.as("lightfix.world.notfound", args[0]));
                return true;
            }
        }

        List<CompletableFuture<ChunkRelighter.Result>> jobs = new ArrayList<>();
        int count = 0;
        for (World world : Bukkit.getWorlds()) {
            if (target != null && !target.equals(world)) continue;
            var level = ((CraftWorld)world).getHandle();
            List<ChunkPos> positions = new ArrayList<>();
            if (diagnostic) {
                var location = ((org.bukkit.entity.Player)sender).getLocation();
                int cx = location.getBlockX() >> 4;
                int cz = location.getBlockZ() >> 4;
                for (int x = cx - 1; x <= cx + 1; ++x) {
                    for (int z = cz - 1; z <= cz + 1; ++z) {
                        var chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                        if (chunk != null) positions.add(chunk.getPos());
                    }
                }
            } else {
                var loaded = ((ChunkSystemServerLevel)(Object)level).moonrise$getLoadedChunks();
                for (int i = 0; i < loaded.size(); ++i) positions.add(loaded.getUnchecked(i).chunk().getPos());
                sender.sendMessage(I18n.as("lightfix.queued", positions.size(), world.getName()));
            }
            if (positions.isEmpty()) continue;
            count += positions.size();
            jobs.add(ChunkRelighter.run(level, positions, diagnostic));
        }
        if (jobs.isEmpty()) {
            sender.sendMessage(I18n.as("lightfix.nochunks"));
            return true;
        }
        sender.sendMessage(I18n.as(diagnostic ? "lightfix.corrupt.start" : "lightfix.start", count));
        CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).whenComplete((ignored, failure) -> {
            if (failure != null) {
                Bukkit.getLogger().log(java.util.logging.Level.WARNING, "Light repair failed", failure);
                sender.sendMessage(I18n.as("lightfix.failed"));
                return;
            }
            int chunks = 0;
            int sent = 0;
            for (var job : jobs) {
                var result = job.join();
                chunks += result.chunks();
                sent += result.packets();
            }
            sender.sendMessage(I18n.as(diagnostic ? "lightfix.corrupt.done" : "lightfix.done", chunks, sent));
            if (!diagnostic) sender.sendMessage(I18n.as("lightfix.save"));
        });
        return true;
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
        if (args.length == 1) {
            List<String> suggestions = new ArrayList<>();
            String prefix = args[0].toLowerCase();
            if ("corrupt".startsWith(prefix)) suggestions.add("corrupt");
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase().startsWith(prefix)) {
                    suggestions.add(world.getName());
                }
            }
            return suggestions;
        }
        return List.of();
    }
}
