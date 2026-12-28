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
import org.bukkit.Location;
import org.bukkit.entity.ArmorStand;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Only installed in a new CI world. X=1023/1024 crosses a chunk and a region boundary. */
public final class ChunkProbe extends JavaPlugin implements Listener {
    private final String phase = System.getProperty("youer.probe.phase");
    private final boolean write = "write".equals(phase);
    private final long[] ticks = new long[4096];
    private int count;
    private long last;
    private long start;
    private boolean done;
    private World world;

    private int loads, unloads, entityLoads, entityUnloads, teleports;
    private ArmorStand stand, visible, hidden;
    private int tracked, denied;
    private boolean moved;
    private boolean badThread;
    private boolean joined, reached, firstSent, lastSent, firstDropped, ticking, sawSpawnCheck;

    private World warpWorld;
    private int warpStep, worldChanges, warpTeleports, warpLogins, warpJoins, commandTeleports, entityCommands;
    private org.bukkit.entity.Player unloadingPlayer;
    private java.util.Set<Long> beforeWarp;
    private java.util.Set<Chunk> beforeWarpChunks;

    private void playerView(org.bukkit.entity.Player player) {
        for (int bad : new int[]{-2, 0, 1, 33}) {
            for (java.util.function.IntConsumer setter : new java.util.function.IntConsumer[]{
                    player::setViewDistance, player::setSimulationDistance, player::setSendViewDistance}) {
                try {
                    setter.accept(bad);
                    throw new AssertionError("Invalid distance accepted " + bad);
                } catch (IllegalArgumentException expected) {}
            }
        }
        player.setViewDistance(4);
        player.setSimulationDistance(2);
        player.setSendViewDistance(2);
    }

    private void checkView(org.bukkit.entity.Player player) {
        require(player.getViewDistance() == 4 && player.getSimulationDistance() == 2 && player.getSendViewDistance() == 2,
                "Invalid player radii " + player.getViewDistance() + "/" + player.getSimulationDistance()
                        + "/" + player.getSendViewDistance());
    }

    private void checkViewSnapshot(org.bukkit.entity.Player player) {
        beforeWarp = player.getSentChunkKeys();
        beforeWarpChunks = player.getSentChunks();
        require(beforeWarp.contains(Chunk.getChunkKey(8, 8)) && beforeWarp.size() == beforeWarpChunks.size()
                && beforeWarpChunks.stream().allMatch(c -> c.getWorld() == world && player.isChunkSent(c)
                    && player.isChunkSent(c.getChunkKey()) && beforeWarp.contains(c.getChunkKey())), "Sent snapshots disagree");
        try {
            beforeWarp.clear();
            throw new AssertionError("Mutable key snapshot");
        } catch (UnsupportedOperationException expected) {}
        try {
            beforeWarpChunks.clear();
            throw new AssertionError("Mutable chunk snapshot");
        } catch (UnsupportedOperationException expected) {}
    }
    private int deaths, positions, completedRespawns, movedAfterRespawn, respawnJoins, respawnQuits;
    private org.bukkit.entity.Player sessionPlayer;
    private boolean cancelledDeath;
    private int hardcoreChanges;

    @EventHandler public void mode(org.bukkit.event.player.PlayerGameModeChangeEvent event) {
        if (event.getPlayer().getName().equals("RespawnCI") && event.getCause().name().equals("HARDCORE_DEATH")) {
            require(event.getNewGameMode() == org.bukkit.GameMode.SPECTATOR, "Wrong hardcore mode");
            ++hardcoreChanges;
        }
    }
    private int persistLogins, persistQuits, persistDeaths, persistRestores;

    private void kill(org.bukkit.entity.Player player) {
        require(player == sessionPlayer && player.isOnline(), "Lost player wrapper before death");
        player.setLevel(23);
        player.setTotalExperience(784);
        player.setExp(0.375F);
        player.getInventory().setItem(3, new org.bukkit.inventory.ItemStack(Material.EMERALD, 5));
        player.getInventory().setItemInOffHand(new org.bukkit.inventory.ItemStack(Material.QUARTZ, 2));
        boolean previous = world.getGameRuleValue(org.bukkit.GameRule.KEEP_INVENTORY);
        try {
            world.setGameRule(org.bukkit.GameRule.KEEP_INVENTORY, deaths == 1);
            player.setHealth(0.0);
        } finally {
            world.setGameRule(org.bukkit.GameRule.KEEP_INVENTORY, previous);
        }
    }

    @EventHandler public void died(org.bukkit.event.entity.PlayerDeathEvent event) {
        if (event.getEntity().getName().equals("PersistCI")) {
            require(++persistDeaths <= 2, "Duplicate persisted death");
            event.getDrops().clear();
            event.setDroppedExp(0);
            event.setKeepInventory(false);
            event.setKeepLevel(true);
            event.getItemsToKeep().add(event.getEntity().getInventory().getItemInOffHand().clone());
            if (persistDeaths == 2) {
                for (int i = 0; i < 36; ++i) {
                    event.getItemsToKeep().add(new org.bukkit.inventory.ItemStack(Material.LAPIS_LAZULI, 64));
                }
                event.getItemsToKeep().add(new org.bukkit.inventory.ItemStack(Material.COPPER_INGOT, 7));
                event.getEntity().saveData();
                event.getEntity().kickPlayer("probe-save-in-death");
                require(!event.getEntity().isOnline(), "Kick did not detach the dying player");
            }
            return;
        }
        if (!event.getEntity().getName().equals("RespawnCI")) return;
        if (!cancelledDeath) {
            cancelledDeath = true;
            for (var item : event.getDrops()) if (item.getType() == Material.EMERALD) item.setAmount(1);
            event.getEntity().spigot().respawn();
            event.setCancelled(true);
            event.setReviveHealth(12.0);
            return;
        }
        ++deaths;
        require(event.getKeepInventory() == (deaths == 2) && event.getKeepLevel() == (deaths == 2),
                "Incorrect inventory rule before death " + deaths);
        event.getDrops().clear();
        event.setDroppedExp(5);
        event.setShouldDropExperience(deaths == 1);
        if (deaths <= 2) event.getDrops().add(new org.bukkit.inventory.ItemStack(Material.GOLD_INGOT, 3));
        if (deaths == 2) {
            event.getItemsToKeep().add(event.getEntity().getInventory().getItemInOffHand().clone());
            event.getItemsToKeep().add(new org.bukkit.inventory.ItemStack(Material.SLIME_BALL));
        }
        event.setKeepInventory(deaths == 1);
        event.setKeepLevel(deaths == 2);
        event.setNewLevel(7);
        event.setNewTotalExp(91);
        event.setNewExp(0);
        if (deaths == 2) {
            event.getEntity().setHealth(0.0);
            event.getEntity().spigot().respawn();
            require(positions == 1, "Respawn reentered the death event");
        }
    }

    @EventHandler public void position(org.bukkit.event.player.PlayerRespawnEvent event) {
        if (event.getPlayer().getName().equals("PersistCI")) {
            event.setRespawnLocation(new Location(world, 216.5, -60, 136.5));
            return;
        }
        if (!event.getPlayer().getName().equals("RespawnCI")) return;
        ++positions;
        if (positions <= 3) {
            checkView(event.getPlayer());
            require(event.getPlayer().getSentChunkKeys().isEmpty() && event.getPlayer().getSentChunks().isEmpty(),
                    "Respawning player still has sent chunks");
        }
        require(positions == deaths && event.getPlayer() == sessionPlayer
                && event.getRespawnReason().name().equals(positions == 2 ? "PLUGIN" : "DEATH"),
                "Unexpected respawn " + positions + "/" + deaths + " reason=" + event.getRespawnReason());
        if (positions == 4) {
            sessionPlayer.kickPlayer("probe-callback-stop");
            return;
        }
        // A plugin attempting a nested respawn must not publish a second player.
        sessionPlayer.spigot().respawn();
        event.setRespawnLocation(new Location(world, 136.5 + 16 * positions, -60, 136.5));
    }

    @EventHandler public void afterRespawn(com.destroystokyo.paper.event.player.PlayerPostRespawnEvent event) {
        if (event.getPlayer().getName().equals("PersistCI")) {
            var player = event.getPlayer();
            var hand = player.getInventory().getItemInOffHand();
            require(++persistRestores == persistDeaths && player.isOnline() && player.getLevel() == 31 && player.getExp() == 0.25F
                    && player.getTotalExperience() == 1300 && hand.getType() == Material.AMETHYST_SHARD
                    && hand.getAmount() == 4 && !player.getInventory().contains(Material.COAL)
                    && (persistRestores == 1 || player.getInventory().contains(Material.LAPIS_LAZULI, 36 * 64)),
                    "Lost saved death state " + hand + " level=" + player.getLevel() + "/" + player.getTotalExperience());
            player.sendMessage("CHUNK_PROBE_DEATH_RESTORED");
            if (persistRestores == 1) later(8, () -> {
                player.setGameMode(org.bukkit.GameMode.SURVIVAL);
                player.getInventory().setItem(3, new org.bukkit.inventory.ItemStack(Material.COAL));
                player.setHealth(0.0);
            });
            return;
        }
        if (!event.getPlayer().getName().equals("RespawnCI")) return;
        var player = event.getPlayer();
        ++completedRespawns;
        require(positions == completedRespawns && completedRespawns <= 2 && player == sessionPlayer
                && !player.isDead() && player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player
                && Bukkit.getPlayerExact("RespawnCI") == player && world.getEntity(player.getUniqueId()) == player
                && world.getPlayers().stream().filter(p -> p.getUniqueId().equals(player.getUniqueId())).count() == 1
                && Bukkit.getOnlinePlayers().stream().filter(p -> p.getUniqueId().equals(player.getUniqueId())).count() == 1,
                "Invalid player after respawn " + positions);
        var item = player.getInventory().getItem(3);
        boolean items = item != null && item.getType() == Material.EMERALD && item.getAmount() == 5;
        require(items == (positions == 1) && player.getLevel() == (positions == 1 ? 7 : 23)
                && player.getTotalExperience() == (positions == 1 ? 91 : 784)
                && player.getExp() == (positions == 1 ? 0F : 0.375F),
                "Wrong inventory or XP after respawn " + item + " " + player.getLevel() + "/" + player.getTotalExperience() + "/" + player.getExp());
        require(player.getInventory().getItemInOffHand().getType() == Material.QUARTZ
                && player.getInventory().getItemInOffHand().getAmount() == 2
                && player.getInventory().contains(Material.SLIME_BALL) == (positions == 2), "Lost retained items");
        int gold = 0, xp = 0;
        var origin = new Location(world, positions == 1 ? 136.5 : 153.5, -60, 136.5);
        for (var drop : world.getNearbyEntities(origin, 6, 6, 6)) {
            if (drop instanceof org.bukkit.entity.Item itemDrop) {
                var stack = itemDrop.getItemStack();
                require(stack.getType() == Material.GOLD_INGOT, "Extra player death drop " + stack);
                gold += stack.getAmount();
                drop.remove();
            } else if (drop instanceof org.bukkit.entity.ExperienceOrb orb) {
                xp += orb.getExperience();
                drop.remove();
            }
        }
        require(gold == (positions == 1 ? 4 : 0) && xp == (positions == 1 ? 7 : 0),
                "Wrong final ground drops " + positions + " gold=" + gold + " xp=" + xp);
        player.sendMessage("CHUNK_PROBE_RESPAWN_" + positions);
    }

    private void movedAlive(org.bukkit.entity.Player player, Location destination) {
        if (completedRespawns <= movedAfterRespawn || destination.getX() < 137.4 + 16 * completedRespawns) return;
        int confirmed = ++movedAfterRespawn;
        later(3, () -> {
            checkView(player);
            require(player == sessionPlayer && Math.abs(player.getLocation().getX() - (137.5 + 16 * confirmed)) < 0.01,
                    "Movement rejected after respawn " + confirmed);
            require(world.isHardcore() && player.getGameMode() == org.bukkit.GameMode.SPECTATOR
                    && hardcoreChanges == confirmed && !world.getGameRuleValue(org.bukkit.GameRule.SPECTATORS_GENERATE_CHUNKS),
                    "Missing hardcore enforcement after respawn " + confirmed);
            player.setGameMode(org.bukkit.GameMode.SURVIVAL);
            world.setGameRule(org.bukkit.GameRule.SPECTATORS_GENERATE_CHUNKS, true);
            if (confirmed == 2) getLogger().info("CHUNK_PROBE HARDCORE client=1 plugin=1");
            kill(player);
        });
    }

    private World guardedWorld;
    private int refusedUnloads;

    private void checkWorldCommands(org.bukkit.entity.Player player) {
        var command = new com.mohistmc.youer.feature.world.WorldsCommands("worlds");
        var config = com.mohistmc.youer.feature.world.WorldConfig.config;
        String name = guardedWorld.getName();
        String key = "worlds." + name;
        config.set(key + ".probe", 1234);
        for (String action : new String[] {"unload", "delete"}) {
            require(!command.execute(player, "worlds", new String[] {action, name})
                    && Bukkit.getWorld(name) == guardedWorld && config.getInt(key + ".probe") == 1234
                    && guardedWorld.getWorldFolder().isDirectory(), "Cancelled " + action + " changed a live world");
        }
        guardedWorld = null;
        require(refusedUnloads == 2 && command.execute(player, "worlds", new String[] {"unload", name})
                && Bukkit.getWorld(name) == null && !config.contains(key), "Wrong world command cleanup");
        getLogger().info("CHUNK_PROBE GUARDED_COMMANDS");
    }

    @EventHandler public void duringUnload(org.bukkit.event.world.WorldUnloadEvent event) {
        if (event.getWorld() == guardedWorld) {
            ++refusedUnloads;
            event.setCancelled(true);
            return;
        }
        if (unloadingPlayer == null || event.getWorld() != warpWorld) return;
        var player = unloadingPlayer;
        unloadingPlayer = null;
        require(!Bukkit.unloadWorld(warpWorld, false), "Recursive unload was admitted");
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:teleport WarpCI 813.5 90 120.5");
        require(commandTeleports == 2 && player.getWorld() == warpWorld, "Approved command redirect failed");
    }

    private void prepareWarp() {
        warpWorld = Bukkit.createWorld(new org.bukkit.WorldCreator("probe-warp").type(org.bukkit.WorldType.FLAT)
                .generateStructures(false).seed(41L)
                .generatorSettings("{\"biome\":\"minecraft:plains\",\"layers\":[{\"block\":\"minecraft:bedrock\",\"height\":1}]}"));
        require(warpWorld != null && warpWorld != world, "Missing transfer world");
        for (int x = 5; x <= 10; ++x) for (int z = 5; z <= 9; ++z) {
            warpWorld.getBlockAt(x, 89, z).setType(Material.STONE, false);
        }
        getLogger().info("CHUNK_PROBE WARP_READY " + warpWorld.getKey());
    }

    private void checkOwner(org.bukkit.entity.Player player, World level, World other) {
        var id = player.getUniqueId();
        require(player.isValid() && player.isOnline() && Bukkit.getPlayer(id) == player
                && player.getWorld() == level && level.getEntity(id) == player && other.getEntity(id) == null
                && level.getPlayers().contains(player) && !other.getPlayers().contains(player)
                && player.getInventory().getItem(3) != null && player.getInventory().getItem(3).getAmount() == 2
                && player.getInventory().getItem(3).getType() == Material.DIAMOND, "Player identity or inventory lost " + warpStep);
    }

    @EventHandler public void warpEvent(org.bukkit.event.player.PlayerTeleportEvent event) {
        if (!event.getPlayer().getName().equals("WarpCI") || event.getTo() == null) return;
        if (event.getCause() == org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.COMMAND) {
            if (++commandTeleports == 1) {
                var flags = event.getRelativeTeleportationFlags();
                require(flags.contains(io.papermc.paper.entity.TeleportFlag.Relative.X)
                        && !flags.contains(io.papermc.paper.entity.TeleportFlag.Relative.Y)
                        && !flags.contains(io.papermc.paper.entity.TeleportFlag.Relative.Z), "Wrong command flags " + flags);
                event.setCancelled(true);
            } else {
                require(commandTeleports == 2 && event.getTo().getWorld() == world && event.getTo().getX() == 814.5,
                        "Wrong command event order or mod edit");
                event.setTo(new Location(warpWorld, 7.5, 90, 7.5));
            }
        }
        if (event.getTo().getWorld() == warpWorld) ++warpTeleports;
    }

    @EventHandler public void changed(org.bukkit.event.player.PlayerChangedWorldEvent event) {
        if (event.getPlayer().getName().equals("WarpCI")) {
            if (event.getFrom() != world || event.getPlayer().getWorld() != warpWorld) badThread = true;
            ++worldChanges;
        }
    }

    private void moveWarp(org.bukkit.entity.Player player, Location destination) {
        if (warpStep == 1 && destination.getWorld() == world && destination.getX() >= 137.4) {
            warpStep = 2;
            later(1, () -> {
                checkOwner(player, world, warpWorld);
                var original = player.getLocation();
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:teleport WarpCI ~1 90 140.5 ~12 5");
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:teleport WarpCI 812.5 90 120.5");
                require(commandTeleports == 1 && player.getLocation().equals(original), "Veto moved player or lost cause");
                require(!player.teleport(new Location(warpWorld, 7.5, 90, 7.5)), "Join veto reported success");
                checkOwner(player, world, warpWorld);
                require(worldChanges == 0 && warpTeleports == 1, "Event on rejected transfer");
                warpStep = 3;
                player.sendMessage("CHUNK_PROBE_WARP_DENIED");
            });
        } else if (warpStep == 3 && destination.getWorld() == world && destination.getX() >= 138.4) {
            warpStep = 4;
            later(1, () -> {
                checkOwner(player, world, warpWorld);
                unloadingPlayer = player;
                require(!Bukkit.unloadWorld(warpWorld, false) && unloadingPlayer == null
                        && Bukkit.getWorld(warpWorld.getUID()) == warpWorld, "World closed under a transfer");
                checkOwner(player, warpWorld, world);
                require(worldChanges == 1 && warpTeleports == 2 && !badThread, "Wrong change event count");
                warpStep = 5;
                player.sendMessage("CHUNK_PROBE_WARP_APPROVED");
            });
        } else if (warpStep == 5 && destination.getWorld() == warpWorld && destination.getX() >= 8.4) {
            warpStep = 6;
            later(2, () -> {
                checkOwner(player, warpWorld, world);
                require(Math.abs(player.getLocation().getX() - 8.5) < 0.01, "Movement rejected after transfer");
                checkView(player);
                require(beforeWarp.contains(Chunk.getChunkKey(8, 8)) && beforeWarpChunks.stream().allMatch(c -> c.getWorld() == world)
                        && !player.isChunkSent(Chunk.getChunkKey(8, 8)) && player.isChunkSent(Chunk.getChunkKey(0, 0))
                        && player.getSentChunks().stream().allMatch(c -> c.getWorld() == warpWorld),
                        "Sent snapshot followed a world transfer");
                player.sendMessage("CHUNK_PROBE_VIEW_RESET");
                player.setSimulationDistance(-1);
                player.setViewDistance(-1);
                player.setSendViewDistance(-1);
                later(5, () -> {
                    require(player.getViewDistance() == warpWorld.getViewDistance()
                            && player.getSimulationDistance() == warpWorld.getSimulationDistance()
                            && player.getSendViewDistance() == warpWorld.getSendViewDistance(), "Player defaults not restored");
                    warpStep = 7;
                    player.sendMessage("CHUNK_PROBE_WARP_DONE");
                });
            });
        }
    }

    private void checkNoWarpPlayer(java.util.UUID id) {
        require(Bukkit.getPlayer(id) == null && Bukkit.getPlayerExact("WarpCI") == null
                && Bukkit.getOnlinePlayers().stream().noneMatch(player -> player.getUniqueId().equals(id))
                && world.getEntity(id) == null && warpWorld.getEntity(id) == null
                && world.getPlayers().stream().noneMatch(player -> player.getUniqueId().equals(id)),
                "Previous rejected player was still registered");
    }

    @EventHandler public void spawn(org.spigotmc.event.player.PlayerSpawnLocationEvent event) {
        if (event.getPlayer().getName().equals("WatchCI") || event.getPlayer().getName().equals("RoundCI")
                || event.getPlayer().getName().equals("PacketCI") || event.getPlayer().getName().equals("RefreshCI")
                || event.getPlayer().getName().equals("DelayedCI") || event.getPlayer().getName().startsWith("TrackCI")) {
            event.setSpawnLocation(new Location(world, 136.5, -60, 136.5));
        }
        if (event.getPlayer().getName().equals("PersistCI")) {
            event.setSpawnLocation(new Location(world, 200.5, -60, 136.5));
        }
        if (event.getPlayer().getName().equals("RespawnCI")) {
            event.setSpawnLocation(new Location(world, 136.5, -60, 136.5));
        }
        if (event.getPlayer().getName().equals("WarpCI")) {
            ++warpLogins;
            var id = event.getPlayer().getUniqueId();
            checkNoWarpPlayer(id);
            if (warpLogins == 1) later(1, () -> {
                checkNoWarpPlayer(id);
                require(warpJoins == 0, "Rejected player reached join");
                getLogger().info("CHUNK_PROBE LOGIN_CLEAN");
            });
            event.setSpawnLocation(new Location(world, 136.5, -60, 136.5));
        }
        if (event.getPlayer().getName().equals("ChunkCI")) {
            event.setSpawnLocation(new Location(world, 511.5, -60, 80.5));
        }
    }

    @EventHandler public void track(io.papermc.paper.event.player.PlayerTrackEntityEvent event) {
        if (event.getPlayer().getName().startsWith("TrackCI") && nestedStand == null
                && event.getEntity().getScoreboardTags().contains("probe-tracker-switch")) {
            nestedStand = world.spawn(new Location(world, 141.5, -60, 138.5), ArmorStand.class,
                    org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM, false, entity -> entity.setGravity(false));
            return;
        }
        if (!event.getPlayer().getName().equals("ChunkCI")) return;
        if (event.getEntity().equals(visible)) ++tracked;
        if (event.getEntity().equals(hidden)) {
            ++denied;
            event.setCancelled(true);
        }
    }

    private int virtualClicks;

    private void openVirtual(org.bukkit.entity.Player player) {
        var gui = new com.mohistmc.youer.api.gui.GUI(com.mohistmc.youer.api.gui.GUIType.ONEBYNINE, "ProbeWindow");
        gui.setClickHandler(click -> {
            require(++virtualClicks == 1 && click.player == player && click.slot == 4 && click.button == 0
                    && click.viewSize == 9 && click.clickType.name().equals("LEFT") && Bukkit.isPrimaryThread(),
                    "Incorrect virtual click or stale replay");
        });
        gui.openGUI(player);
    }

    @EventHandler public void join(org.bukkit.event.player.PlayerJoinEvent event) {
        if (event.getPlayer().getName().equals("PersistCI")) {
            var player = event.getPlayer();
            ++persistLogins;
            later(10, () -> {
                if (persistLogins == 1) {
                    player.setLevel(31);
                    player.setExp(0.25F);
                    player.setTotalExperience(1300);
                    player.getInventory().setItem(3, new org.bukkit.inventory.ItemStack(Material.COAL));
                    player.getInventory().setItemInOffHand(new org.bukkit.inventory.ItemStack(Material.AMETHYST_SHARD, 4));
                    player.setHealth(0.0);
                } else {
                    require(player.getHealth() <= 0.0, "Lost death state on login");
                    player.sendMessage("CHUNK_PROBE_REJOIN_DEAD");
                }
            });
            return;
        }
        if (event.getPlayer().getName().equals("RespawnCI")) {
            sessionPlayer = event.getPlayer();
            ++respawnJoins;
            if (respawnJoins == 1) playerView(sessionPlayer);
            later(12, () -> {
                if (respawnJoins == 1) {
                    checkView(sessionPlayer);
                    kill(sessionPlayer);
                    require(cancelledDeath && !sessionPlayer.isDead() && sessionPlayer.getHealth() == 12.0
                            && sessionPlayer.getInventory().getItem(3).getAmount() == 5, "Cancelled death changed player state");
                    later(3, () -> kill(sessionPlayer));
                } else if (respawnJoins == 2) kill(sessionPlayer);
                else sessionPlayer.sendMessage("CHUNK_PROBE_REJOINED");
            });
            return;
        }
        if (event.getPlayer().getName().equals("WarpCI")) {
            require(warpLogins == 2 && ++warpJoins == 1, "Rejected player reached PlayerJoinEvent");
            var player = event.getPlayer();
            player.getInventory().setItem(3, new org.bukkit.inventory.ItemStack(Material.DIAMOND, 2));
            playerView(player);
            later(8, () -> {
                checkView(player);
                player.sendMessage("CHUNK_PROBE_VIEW_LOCK");
                world.setViewDistance(5);
                world.setSimulationDistance(4);
            });
            later(18, () -> {
                checkView(player);
                checkViewSnapshot(player);
                world.setViewDistance(3);
                world.setSimulationDistance(3);
                warpStep = 1;
                player.sendMessage("CHUNK_PROBE_WARP_START");
            });
            return;
        }
        if (!event.getPlayer().getName().equals("ChunkCI")) return;
        joined = true;
        later(3, () -> {
            if (guardedWorld != null) checkWorldCommands(event.getPlayer());
            openVirtual(event.getPlayer());
        });
        Chunk origin = world.getChunkAt(31, 5);
        long before = origin.getInhabitedTime();
        later(25, () -> {
            ticking = origin.getInhabitedTime() > before;
            require(tracked == 1 && denied == 1, "Tracking events visible=" + tracked + " denied=" + denied);
            require(visible.getTrackedBy().contains(event.getPlayer()) && hidden.getTrackedBy().isEmpty(),
                    "Cancelled tracking leaked into the observer set");
            getLogger().info("CHUNK_PROBE TRACKING");
        });
    }

    @EventHandler public void denySpawning(com.destroystokyo.paper.event.entity.PlayerNaturallySpawnCreaturesEvent event) {
        if (!event.getPlayer().getName().equals("ChunkCI")) return;
        sawSpawnCheck = true;
        event.setCancelled(true);
    }

    @EventHandler public void move(org.bukkit.event.player.PlayerMoveEvent event) {
        if (event.getPlayer().getName().equals("RespawnCI") && event.getTo() != null) movedAlive(event.getPlayer(), event.getTo());
        if (event.getPlayer().getName().equals("WarpCI") && event.getTo() != null) moveWarp(event.getPlayer(), event.getTo());
        if (event.getPlayer().getName().equals("ChunkCI") && event.getTo() != null) {
            if (event.getTo().getBlockX() >= 512 && burst == null) {
                require(virtualClicks == 1 && !com.mohistmc.youer.api.gui.VirtualGuiManager.isOpen(event.getPlayer(), 4),
                        "Virtual close did not reach the server");
                getLogger().info("CHUNK_PROBE VIRTUAL_GUI");
                startBurst();
            }
            if (!reached && event.getTo().getBlockX() >= 624) {
                reached = true;
                // Leave a second virtual window open across the disconnect.
                openVirtual(event.getPlayer());
            }
        }
    }

    private final java.util.Set<org.bukkit.entity.Player> observers = new java.util.HashSet<>();
    private int trackerQuits;
    private ArmorStand nestedStand;
    private final java.util.Set<org.bukkit.entity.Player> restoring = new java.util.HashSet<>();

    @EventHandler public void untrack(io.papermc.paper.event.player.PlayerUntrackEntityEvent event) {
        var player = event.getPlayer();
        if (event.getEntity().equals(nestedStand) && restoring.remove(player)) {
            require(!player.canSee(nestedStand) && !nestedStand.getTrackedBy().contains(player),
                    "Untrack still exposed a hidden observer");
            player.showEntity(this, nestedStand);
        }
    }

    private void beginTracking() {
        var stand = world.spawn(new Location(world, trackerQuits == 0 ? 146.5 : 142.5, -60, 138.5), ArmorStand.class,
                org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM, false, entity -> {
                    entity.setGravity(false);
                    entity.addScoreboardTag("probe-tracker-switch");
                });
        require(stand.getTrackedBy().size() == 2, "Lost an initial pairing during a tracking callback "
                + stand.getTrackedBy() + " transferred=" + warpWorld.getPlayers());
        later(8, () -> {
            require(stand.getTrackedBy().size() == 2 && warpWorld.getPlayers().size() == 1, "Tracking set did not stabilise");
            for (var player : observers) {
                require(stand.getTrackedBy().contains(player) == (player.getWorld() == world),
                        "Wrong post-callback membership " + player.getName());
            }
            require(nestedStand != null && nestedStand.isValid() && nestedStand.getTrackedBy().equals(stand.getTrackedBy()),
                    "Nested spawn was not registered with remaining observers");
            restoring.addAll(stand.getTrackedBy());
            for (var player : stand.getTrackedBy()) player.hideEntity(this, nestedStand);
            require(restoring.isEmpty(), "Missing untrack on hide");
            later(3, () -> {
                require(nestedStand.getTrackedBy().equals(stand.getTrackedBy()) && stand.getTrackedBy().size() == 2,
                        "Nested show did not pair the original observers");
                nestedStand.remove();
                nestedStand = null;
                stand.remove();
                for (var player : observers) player.sendMessage("CHUNK_PROBE_TRACKER_DONE");
            });
        });
    }

    private int roundPackets;

    @EventHandler public void send(io.papermc.paper.event.packet.PlayerChunkLoadEvent event) {
        if (event.getPlayer().getName().equals("RoundCI")) {
            var player = event.getPlayer();
            var chunk = event.getChunk();
            require(chunk.getWorld() == world && player.isChunkSent(chunk), "Unexpected round-trip packet");
            if (chunk.getX() == 8 && chunk.getZ() == 8 && ++roundPackets == 1) {
                require(player.teleport(new Location(warpWorld, 7.5, 90.0, 7.5)), "Outbound transfer rejected");
                require(player.teleport(new Location(world, 136.5, -60.0, 136.5)), "Return transfer rejected");
                // The mod advances the new loader from PlayerChangedDimensionEvent.
                // A stale completion cannot be identified by the location alone.
                require(roundPackets == 2 && player.isChunkSent(chunk), "Returned loader did not redeliver the center");
                later(5, () -> {
                    require(roundPackets == 2 && player.getWorld() == world && player.isChunkSent(chunk),
                            "Round-trip callback changed the active loader");
                    player.sendMessage("CHUNK_PROBE_ROUND_OK " + world.getKey());
                });
            }
            return;
        }
        if (event.getPlayer().getName().equals("WarpCI")) {
            require(event.getPlayer().isChunkSent(event.getChunk()), "Chunk missing from send event");
        }
        if (event.getPlayer().getName().startsWith("TrackCI") && event.getChunk().getWorld() == world
                && event.getChunk().getX() == (trackerQuits == 0 ? 9 : 8) && event.getChunk().getZ() == 8
                && observers.add(event.getPlayer()) && observers.size() == 3) {
            later(4, this::beginTracking);
        }
        if (event.getPlayer().getName().equals("WatchCI") || event.getPlayer().getName().equals("PacketCI")
                || event.getPlayer().getName().equals("DelayedCI")) {
            require(event.getChunk().getWorld() == warpWorld, "Bukkit saw a stale chunk from the previous world");
        }
        if (!event.getPlayer().getName().equals("ChunkCI") || event.getChunk().getZ() != 5) return;
        firstSent |= event.getChunk().getX() == 31;
        lastSent |= event.getChunk().getX() == 39;
    }

    @EventHandler public void drop(io.papermc.paper.event.packet.PlayerChunkUnloadEvent event) {
        if (event.getPlayer().getName().equals("WarpCI")) {
            require(!event.getPlayer().isChunkSent(event.getChunk()), "Chunk survived unsend event");
        }
        if (event.getPlayer().getName().equals("ChunkCI") && event.getChunk().getX() == 31
                && event.getChunk().getZ() == 5) firstDropped = true;
    }

    @EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event) {
        if (event.getPlayer().getName().equals("RoundCI")) {
            require(event.getPlayer().getWorld() == world && roundPackets == 2, "Wrong return dimension or packet count");
            later(6, () -> getLogger().info("CHUNK_PROBE ROUND_CLEAN"));
            return;
        }
        if (event.getPlayer().getName().equals("PacketCI") || event.getPlayer().getName().equals("RefreshCI")
                || event.getPlayer().getName().equals("DelayedCI")) {
            String name = event.getPlayer().getName();
            String type = name.substring(0, name.length() - 2).toUpperCase(java.util.Locale.ROOT);
            require(event.getPlayer().getWorld() == warpWorld, "Packet transfer changed back");
            later(6, () -> getLogger().info("CHUNK_PROBE " + type + "_CLEAN"));
            return;
        }
        if (event.getPlayer().getName().equals("WatchCI")) {
            require(event.getPlayer().getWorld() == warpWorld, "Watch transfer changed back");
            later(6, () -> getLogger().info("CHUNK_PROBE WATCH_CLEAN"));
            return;
        }
        if (event.getPlayer().getName().startsWith("TrackCI")) {
            if (++trackerQuits % 3 == 0) later(6, () -> {
                observers.clear();
                require(warpWorld.getPlayers().isEmpty(), "A transferred observer remained connected");
                if (trackerQuits == 3) {
                    getLogger().info("CHUNK_PROBE TRACKER_NEXT");
                    return;
                }
                System.clearProperty("youer.probe.watchTarget");
                require(Bukkit.unloadWorld(warpWorld, false), "Transfer world retained a player");
                getLogger().info("CHUNK_PROBE TRACKER_CLEAN");
            });
            return;
        }
        if (event.getPlayer().getName().equals("PersistCI")) {
            int session = ++persistQuits;
            later(5, () -> {
                require(session == persistLogins && persistDeaths == Math.min(2, session) && persistRestores == session - 1,
                        "Wrong saved death lifecycle " + session + "/" + persistDeaths + "/" + persistRestores);
                getLogger().info("CHUNK_PROBE PERSIST_CLEAN " + session);
                if (session == 3) complete();
            });
            return;
        }
        if (event.getPlayer().getName().equals("RespawnCI")) {
            int session = ++respawnQuits;
            var id = event.getPlayer().getUniqueId();
            later(5, () -> {
                require(respawnJoins == session && session <= 3 && Bukkit.getPlayer(id) == null
                        && Bukkit.getPlayerExact("RespawnCI") == null && world.getEntity(id) == null
                        && Bukkit.getOnlinePlayers().stream().noneMatch(player -> player.getUniqueId().equals(id))
                        && positions == (session == 1 ? 3 : 4) && completedRespawns == 2 && movedAfterRespawn == 2 && hardcoreChanges == 2,
                        "Respawn cleanup " + session + " " + positions + "/" + completedRespawns + "/" + movedAfterRespawn);
                getLogger().info("CHUNK_PROBE RESPAWN_CLEAN " + session);
            });
            return;
        }
        if (event.getPlayer().getName().equals("WarpCI")) {
            later(10, () -> {
                require(warpStep == 7 && worldChanges == 1 && warpTeleports == 2 && warpWorld.getPlayers().isEmpty(),
                        "Incomplete player transfer " + warpStep + "/" + worldChanges + "/" + warpTeleports);
                System.setProperty("youer.probe.watchTarget", warpWorld.getKey().toString());
                getLogger().info("CHUNK_PROBE WARP_PASS");
            });
            return;
        }
        if (!event.getPlayer().getName().equals("ChunkCI")) return;
        later(10, () -> {
            require(!com.mohistmc.youer.api.gui.VirtualGuiManager.isOpen(event.getPlayer(), 4), "Stale window on quit");
            require(joined && reached && firstSent && lastSent && firstDropped,
                    "Player lifecycle join=" + joined + " reached=" + reached + " packets=" + firstSent + "/" + lastSent + "/" + firstDropped);
            require(sawSpawnCheck && ticking, "Cancelled spawning incorrectly stopped inhabited-time updates");
            require(visible.getTrackedBy().isEmpty() && hidden.getTrackedBy().isEmpty(), "Observer leaked on quit");
            visible.remove();
            hidden.remove();
            world.removePluginChunkTicket(31, 5, this);
            getLogger().info("CHUNK_PROBE PLAYER");
            afterBurst(this::prepareWarp);
        });
    }

    private boolean target(Chunk chunk) {
        if (world == null || !world.equals(chunk.getWorld()) || chunk.getX() != 63 || chunk.getZ() != 64) return false;
        if (!Bukkit.isPrimaryThread()) badThread = true;
        return true;
    }

    private CompletableFuture<Chunk> insideLoad;
    private boolean resolvedInEvent;
    private final java.util.BitSet generated = new java.util.BitSet(25);
    private World transitionWorld;
    private World removableWorld;
    private boolean checkedTransitionLoad, checkedTransitionUnload;

    private boolean transitionChunk(Chunk chunk) {
        return transitionWorld != null && chunk.getWorld() == transitionWorld
                && chunk.getX() == 71 && chunk.getZ() == -49;
    }

    @EventHandler public void loaded(ChunkLoadEvent event) {
        var chunk = event.getChunk();
        if (transitionChunk(chunk)) {
            require(!Bukkit.unloadWorld(transitionWorld, false), "Removed the activating world");
            require(Bukkit.unloadWorld(removableWorld, false), "Blocked an independent world unload");
            checkedTransitionLoad = true;
        }
        if (target(chunk)) ++loads;
        if (cancelInLoad != null && !cancelInLoad.isDone() && chunk.getWorld() == world
                && chunk.getX() == 144 && chunk.getZ() == 144) {
            require(cancelInLoad.cancel(false), "Cannot cancel an admitted burst duplicate");
        }
        if (insideLoad != null && chunk.getWorld().equals(world) && chunk.getX() == -96 && chunk.getZ() == -96) {
            try {
                resolvedInEvent = insideLoad.thenApply(chunk::equals).get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError("Waiting inside ChunkLoadEvent", failure);
            }
        }
        if (chunk.getWorld().equals(world) && chunk.getX() >= 254 && chunk.getX() <= 258
                && chunk.getZ() >= 254 && chunk.getZ() <= 258) {
            generated.set((chunk.getX() - 254) * 5 + chunk.getZ() - 254);
        }
    }
    @EventHandler public void unloaded(ChunkUnloadEvent event) {
        if (target(event.getChunk())) ++unloads;
        if (transitionChunk(event.getChunk())) {
            require(!Bukkit.unloadWorld(transitionWorld, false), "Removed the world during a chunk unload");
            checkedTransitionUnload = true;
        }
    }
    @EventHandler public void loaded(EntitiesLoadEvent event) { if (target(event.getChunk())) ++entityLoads; }
    @EventHandler public void unloaded(EntitiesUnloadEvent event) { if (target(event.getChunk())) ++entityUnloads; }

    @EventHandler public void liquid(org.bukkit.event.block.FluidLevelChangeEvent event) {
        Block block = event.getBlock();
        if (block.getWorld() != world || block.getX() != -177 || block.getZ() != 344 || block.getY() != 131) return;
        if ("deny".equals(System.getProperty("youer.probe.liquid"))) {
            event.setCancelled(true);
            getLogger().info("CHUNK_PROBE FLUID_CANCEL");
        } else if ("edit".equals(System.getProperty("youer.probe.liquid"))) {
            var data = (org.bukkit.block.data.Levelled)Material.WATER.createBlockData();
            data.setLevel(2);
            event.setNewData(data);
            getLogger().info("CHUNK_PROBE FLUID_EDIT");
        }
    }

    @EventHandler public void flow(org.bukkit.event.block.BlockFromToEvent event) {
        Block block = event.getBlock();
        if (block.getWorld() == world && block.getX() == -177 && block.getZ() == 344 && block.getY() == 138
                && "drop".equals(System.getProperty("youer.probe.liquid"))) {
            event.setCancelled(true);
            getLogger().info("CHUNK_PROBE FLOW_CANCEL");
        }
    }

    @EventHandler public void teleported(EntityTeleportEvent event) {
        if (event.getEntity().getScoreboardTags().contains("probe-command-deny")) {
            ++entityCommands;
            event.setCancelled(true);
            return;
        }
        if (!event.getEntity().equals(stand)) return;
        if (!Bukkit.isPrimaryThread()) badThread = true;
        if (++teleports == 1) event.setCancelled(true);
    }

    @Override public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            long now = System.nanoTime();
            if (last != 0 && count < ticks.length) ticks[count++] = now - last;
            last = now;
        }, 1, 1);
        later(10, this::startProbe);
        later(2400, () -> { throw new AssertionError("Timed out waiting for chunk callbacks"); });
    }

    private void checkPersistentTransfers(World extra) {
        var key = new NamespacedKey(this, "crossworld");
        world.loadChunk(8, 8);
        var target = new Location(world, 138.5, 108, 134.5);
        if (write) {
            for (String id : new String[]{"move", "stay"}) {
                var spawn = new Location(extra, id.equals("move") ? 9.5 : 10.5, 108, 9.5);
                extra.spawn(spawn, ArmorStand.class, org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM, false, entity -> {
                    entity.setGravity(false);
                    entity.setPersistent(true);
                    entity.addScoreboardTag("probe-world-" + id);
                    entity.getPersistentDataContainer().set(key, PersistentDataType.STRING, id);
                });
            }
            // Leave a real snapshot of both entities on the source disk before transferring.
            extra.save();
        }
        var original = extra.getChunkAt(0, 0).getEntities();
        var destination = world.getChunkAt(8, 8).getEntities();
        for (String id : new String[]{"move", "stay"}) {
            boolean move = id.equals("move");
            var list = Arrays.stream(!write && move ? destination : original)
                    .filter(e -> id.equals(e.getPersistentDataContainer().get(key, PersistentDataType.STRING))).toList();
            require(list.size() == 1 && list.get(0) instanceof ArmorStand, "Lost transfer PDC for " + id);
            var entity = list.get(0);
            var uuid = entity.getUniqueId();
            if (write) require(entity.teleport(target) == move, "Unexpected transfer result for " + id);
            require((move ? world : extra).getEntity(uuid) == entity && (move ? extra : world).getEntity(uuid) == null
                    && entity.getScoreboardTags().contains("probe-world-" + id)
                    && id.equals(entity.getPersistentDataContainer().get(key, PersistentDataType.STRING)), "Transfer owner " + id);
            getLogger().info("CHUNK_PROBE PERSISTED_" + id + " " + uuid);
        }
    }

    private void checkEntityTasks(World extra) {
        world.loadChunk(8, 8);
        var actor = extra.spawn(new Location(extra, 5.5, 90, 5.5), ArmorStand.class);
        actor.setGravity(false);
        var scheduler = actor.getScheduler();
        int[] ran = new int[4];
        var seen = new java.util.BitSet(64);
        Runnable retired = () -> ++ran[2];
        Runnable failed = () -> ++ran[3];
        int[] first = {-1}, cross = {0}, closed = {0};
        var repeat = scheduler.runAtFixedRate(this, task -> {
            int tick = Bukkit.getServer().getCurrentTick();
            if (first[0] == -1) first[0] = tick;
            if (!Bukkit.isPrimaryThread() || actor.getWorld() != world || tick != first[0] + 2 * ran[0]) ++ran[3];
            if (++ran[0] == 3) task.cancel();
        }, failed, 1, 2);
        scheduler.run(this, ignored -> {
            CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 64; ++i) {
                    int id = i;
                    scheduler.execute(this, () -> {
                        if (!Bukkit.isPrimaryThread() || seen.get(id)
                                || Bukkit.getServer().getCurrentTick() != first[0] + 1 + (id & 3)) ++ran[3];
                        seen.set(id);
                        ++ran[1];
                    }, failed, 1 + (id & 3));
                }
            }).orTimeout(3, java.util.concurrent.TimeUnit.SECONDS).join();
        }, failed);
        var peer = world.spawn(new Location(world, 134.5, 90, 136.5), ArmorStand.class);
        peer.setGravity(false);
        peer.setRemainingAir(173);
        require(peer.getRemainingAir() == 173, "Air update without listener failed");
        var air = new org.bukkit.event.Listener() {
            @EventHandler public void update(org.bukkit.event.entity.EntityAirChangeEvent event) {
                if (event.getEntity() == peer) {
                    if (event.getAmount() == 172) event.setCancelled(true);
                    if (event.getAmount() == 171) event.setAmount(169);
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(air, this);
        try {
            peer.setRemainingAir(172);
            require(peer.getRemainingAir() == 173, "Air cancellation ignored");
            peer.setRemainingAir(171);
            require(peer.getRemainingAir() == 169, "Air edit ignored");
        } finally {
            org.bukkit.event.HandlerList.unregisterAll(air);
        }
        peer.setRemainingAir(171);
        require(peer.getRemainingAir() == 171, "Removed listener received update");
        var other = peer.getScheduler();
        for (boolean reverse : new boolean[]{false, true}) {
            var a = reverse ? other : scheduler;
            var b = reverse ? scheduler : other;
            a.run(this, ignored -> {
                int tick = Bukkit.getServer().getCurrentTick();
                b.execute(this, () -> {
                    if (Bukkit.getServer().getCurrentTick() == tick + 1) ++cross[0];
                    else ++ran[3];
                }, failed, 1);
            }, failed);
        }
        // Once the peer goes idle, it must be able to register again.
        for (int i = 0; i < 128; ++i) other.runDelayed(this, ignored -> failed.run(), failed, 100000L + i).cancel();
        scheduler.execute(this, () -> other.execute(this, () -> ++cross[0], failed, 1), failed, 5);
        var orphan = extra.spawn(new Location(extra, 6.5, 90, 5.5), ArmorStand.class);
        orphan.setPersistent(false);
        var orphanScheduler = orphan.getScheduler();
        orphanScheduler.runDelayed(this, ignored -> failed.run(), () -> ++closed[0], 300);
        scheduler.execute(this, actor::remove, failed, 8);
        scheduler.execute(this, failed, retired, 8);
        scheduler.execute(this, failed, retired, 21);
        var destination = new Location(world, 136.5, 90, 136.5, 72.0F, -24.0F);
        var uuid = actor.getUniqueId();
        for (String tag : new String[]{"probe-deny-travel", "probe-deny-join", "probe-discard-join", "probe-join-twice"}) {
            actor.addScoreboardTag(tag);
            require(!actor.teleport(destination) && actor.isValid() && actor.getWorld() == extra
                    && extra.getEntity(uuid) == actor && world.getEntity(uuid) == null, "Failed veto " + tag);
            if (tag.equals("probe-deny-join")) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:teleport " + uuid + " 136.5 90 136.5");
                require(actor.isValid() && actor.getWorld() == extra && extra.getEntity(uuid) == actor
                        && world.getEntity(uuid) == null, "Command transfer lost the owner");
            }
            actor.removeScoreboardTag(tag);
        }
        actor.addScoreboardTag("probe-command-deny");
        actor.setVelocity(new org.bukkit.util.Vector(0.0, 0.125, 0.0));
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:teleport " + uuid + " 136.5 90 136.5 facing 137 90 137");
        require(entityCommands == 1 && extra.getEntity(uuid) == actor && actor.getVelocity().getY() == 0.125,
                "Canceled command affected the source actor");
        actor.removeScoreboardTag("probe-command-deny");
        actor.setVelocity(new org.bukkit.util.Vector());
        actor.addScoreboardTag("probe-fail-leave");
        require(actor.teleport(destination) && actor.isValid() && world.getEntity(uuid) == actor
                && extra.getEntity(uuid) == null && actor.getLocation().getYaw() == destination.getYaw()
                && actor.getLocation().getPitch() == destination.getPitch(), "Task owner transfer failed");
        actor.removeScoreboardTag("probe-fail-leave");
        var stale = orphan.teleportAsync(new Location(world, write ? -7424.5 : -8456.5, 90, 16384.5));
        require(!stale.isDone(), "Expected an in-flight transfer");
        stale.whenComplete((success, error) -> {
            if (Boolean.FALSE.equals(success) && error == null && world.getEntity(orphan.getUniqueId()) == null) {
                getLogger().info("CHUNK_PROBE STALE_TRANSFER");
            } else getLogger().severe("CHUNK_PROBE FAIL stale transfer " + success + " " + error);
        });
        later(12, () -> {
            require(Arrays.equals(ran, new int[] {3, 64, 2, 0}) && seen.cardinality() == 64,
                    "Bad task counts after transfer " + Arrays.toString(ran));
            require(repeat.getExecutionState() == io.papermc.paper.threadedregions.scheduler.ScheduledTask.ExecutionState.CANCELLED,
                    "Repeating task failed to leave running state");
            require(cross[0] == 3 && closed[0] == 1, "Cross-scheduler timing or unload failure " + cross[0] + "/" + closed[0]);
            require(!orphanScheduler.execute(this, failed, failed, 1), "Unloaded world accepted task");
            require(!scheduler.execute(this, failed, failed, 1), "Retired owner accepted task");
            peer.remove();
            world.unloadChunkRequest(8, 8);
            getLogger().info("CHUNK_PROBE ENTITY_TASKS");
        });
    }

    private void extraWorld() {
        require(Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core"), "Multiverse-Core missing");
        var creator = new org.bukkit.WorldCreator("probe-extra").type(org.bukkit.WorldType.FLAT)
                .generateStructures(false).seed(42L)
                .generatorSettings("{\"biome\":\"minecraft:plains\",\"layers\":[{\"block\":\"minecraft:bedrock\",\"height\":1}]}");
        World extra = Bukkit.createWorld(creator);
        require(extra != null && !extra.equals(world), "Failed to open secondary world");
        removableWorld = Bukkit.createWorld(new org.bukkit.WorldCreator("probe-spare").copy(creator));
        require(removableWorld != null && removableWorld != extra, "Cannot open the independent world");
        transitionWorld = extra;
        require(extra.loadChunk(71, -49, true) && checkedTransitionLoad
                && Bukkit.getWorld("probe-spare") == null, "Missing activation guard");
        require(extra.unloadChunk(71, -49, true) && checkedTransitionUnload, "Missing unload guard");
        transitionWorld = null;
        removableWorld = null;
        getLogger().info("CHUNK_PROBE TRANSITIONS");
        Block marker = extra.getBlockAt(7, 80, 7);
        try {
            var warm = extra.getChunkAtAsync(0, 0, true, false);
            require(warm.isDone(), "Expected an immediate result");
            var cross = warm.thenCompose(a -> extra.getChunkAtAsync(-80, -89, write, true));
            require(cross.get(10, java.util.concurrent.TimeUnit.SECONDS) != null, "Warm to cold chain failed");
            var switched = extra.getChunkAtAsync(-81, -89, write, false)
                    .thenCompose(a -> world.getChunkAtAsync(-176, -105, write, true));
            require(switched.get(10, java.util.concurrent.TimeUnit.SECONDS).getWorld().equals(world),
                    "Cross-world chain failed");
            world.unloadChunkRequest(-176, -105);
            getLogger().info("CHUNK_PROBE COMPOSE");
        } catch (Exception failure) {
            throw new AssertionError("Composed chunk wait", failure);
        }
        checkPersistentTransfers(extra);
        checkEntityTasks(extra);
        if (write) {
            marker.setType(Material.GOLD_BLOCK, false);
            var chest = extra.getBlockAt(8, 80, 7);
            chest.setType(Material.CHEST, false);
            ((org.bukkit.block.Chest) chest.getState()).getBlockInventory().setItem(7,
                    new org.bukkit.inventory.ItemStack(Material.EMERALD, 17));
            System.setProperty("youer.probe.rejectExtraSave", "callback");
            try {
                require(!Bukkit.unloadWorld(extra, true) && Bukkit.getWorld("probe-extra") == extra
                        && extra.getChunkAtAsync(0, 0, false).join() != null, "Failed save detached the live world");
            } finally {
                System.clearProperty("youer.probe.rejectExtraSave");
            }
            // The second save can serialize, but an independent terrain write cannot reach disk.
            var region = extra.getWorldFolder().toPath().resolve("region").resolve("r.40.40.mca");
            try {
                java.nio.file.Files.createDirectories(region.getParent());
                java.nio.file.Files.createDirectory(region);
                System.setProperty("youer.probe.rejectExtraSave", "disk");
                try {
                    require(!Bukkit.unloadWorld(extra, true) && Bukkit.getWorld("probe-extra") == extra
                            && extra.getChunkAtAsync(-80, -89, false).join() != null, "I/O failure closed the scheduler");
                } finally {
                    System.clearProperty("youer.probe.rejectExtraSave");
                    java.nio.file.Files.delete(region);
                }
            } catch (java.io.IOException ex) {
                throw new AssertionError("Cannot prepare the isolated I/O fixture", ex);
            }
            // Retry without editing the inventory or resubmitting the rejected write.
            require(Bukkit.unloadWorld(extra, true), "Cannot save and unload a plugin world");
        } else {
            require(marker.getType() == Material.GOLD_BLOCK, "Lost secondary world marker on restart");
            var chest = (org.bukkit.block.Chest) extra.getBlockAt(8, 80, 7).getState();
            var retained = chest.getBlockInventory().getItem(7);
            require(retained != null && retained.getType() == Material.EMERALD && retained.getAmount() == 17,
                    "Lost inventory after retrying world save");
            getLogger().info("CHUNK_PROBE RETRIED_SAVE");
            marker.setType(Material.AIR, false);
            require(Bukkit.unloadWorld(extra, false), "Cannot discard a plugin world");
            World reopened = Bukkit.createWorld(creator);
            require(reopened != null && reopened.getBlockAt(7, 80, 7).getType() == Material.GOLD_BLOCK,
                    "Unloading without saving persisted the discarded edit");
            require(Bukkit.unloadWorld(reopened, false), "Cannot release reopened world");
        }
        for (int coordinate : new int[]{0, -512}) {
            require(extra.getChunkAtAsync(coordinate, coordinate, true, false).isCompletedExceptionally(),
                    "A closed world accepted a chunk request at " + coordinate);
        }
        getLogger().info("CHUNK_PROBE MULTIVERSE " + phase);
    }

    private void startProbe() {
        world = Bukkit.getWorlds().get(0);
        if ("legacy".equals(phase) || Boolean.getBoolean("youer.probe.migrate")) checkMigration();
        else runMain();
    }

    private void checkMigration() {
        // Old and new processes share only the save. Exercise a separate pair of regions.
        boolean legacy = "legacy".equals(phase);
        // A load-only ticket does not guarantee vanilla light or entity ticks.
        require(world.addPluginChunkTicket(95, 96, this) && world.addPluginChunkTicket(96, 96, this),
                "Cannot pin migration sample");
        later(10, () -> verifyMigration(legacy));
    }

    private void verifyMigration(boolean legacy) {
        var chunk = world.getChunkAt(95, 96);
        var values = chunk.getPersistentDataContainer();
        var key = new NamespacedKey(this, "migration");
        var entityKey = new NamespacedKey(this, "migration_entity");
        var lamp = world.getBlockAt(1535, 100, 1542);
        var neighbour = world.getBlockAt(1536, 100, 1542);
        var marker = world.getBlockAt(1534, 99, 1542);
        if (legacy) {
            var entity = world.spawn(new Location(world, 1534.5, 107, 1542.5), ArmorStand.class);
            entity.setGravity(false);
            entity.setPersistent(true);
            values.set(key, PersistentDataType.INTEGER, 41);
            values.set(entityKey, PersistentDataType.STRING, entity.getUniqueId().toString());
            lamp.setType(Material.SEA_LANTERN);
        }
        later(30, () -> {
            int light = neighbour.getLightFromBlocks();
            getLogger().info("CHUNK_PROBE boundary phase=" + phase + " lamp=" + lamp.getType() + " light=" + light);
            require(lamp.getType() == Material.SEA_LANTERN && light == 14, "Migration lost boundary light " + light);
            String uuid = values.get(entityKey, PersistentDataType.STRING);
            require(uuid != null && Arrays.stream(chunk.getEntities()).filter(e -> e instanceof ArmorStand
                    && e.getUniqueId().toString().equals(uuid)).count() == 1, "Migration lost or duplicated entity");
            require(Integer.valueOf(legacy || write ? 41 : 42).equals(values.get(key, PersistentDataType.INTEGER)),
                    "Migration lost chunk persistent data");
            getLogger().info("CHUNK_PROBE MIGRATION " + phase);
            if (legacy) {
                world.save();
                complete();
                return;
            }
            if (write) {
                values.set(key, PersistentDataType.INTEGER, 42);
                marker.setType(Material.GOLD_BLOCK);
            } else {
                require(marker.getType() == Material.GOLD_BLOCK, "Cannot modify migrated chunk");
            }
            require(world.removePluginChunkTicket(95, 96, this) && world.removePluginChunkTicket(96, 96, this),
                    "Cannot release migration sample");
            world.unloadChunkRequest(95, 96);
            world.unloadChunkRequest(96, 96);
            runMain();
        });
    }

    private static final String MACHINE = "youer.probe.machine";

    private void runMain() {
        System.setProperty(MACHINE, "open");
        later(1, () -> machinePoll(0));
    }

    private void machinePoll(int n) {
        String step = System.getProperty(MACHINE, "");
        require(n < 400, "Machine timed out at " + step);
        if ("done".equals(step)) {
            System.clearProperty(MACHINE);
            getLogger().info("CHUNK_PROBE MACHINE " + phase);
            runAfterMachine();
            return;
        }
        if ("plugin".equals(step) || "verify".equals(step)) {
            Block block = world.getBlockAt(4818, 100, -5006);
            var state = block.getState();
            require(state instanceof org.bukkit.block.Container, "Mod capability missing from Bukkit " + state.getClass());
            var container = (org.bukkit.block.Container) state;
            var key = new NamespacedKey(this, "machine");
            var inv = container.getInventory();
            require(inv.getSize() == 2, "Wrong machine inventory size");
            if (write && "plugin".equals(step)) {
                require(inv.getItem(0).getType() == Material.EMERALD && inv.getItem(0).getAmount() == 2
                        && inv.getItem(1) == null, "Wrong initial machine state");
                inv.setItem(0, new org.bukkit.inventory.ItemStack(Material.EMERALD, 5));
                container = (org.bukkit.block.Container) block.getState();
                container.getSnapshotInventory().setItem(1, new org.bukkit.inventory.ItemStack(Material.DIAMOND, 3));
                require(inv.getItem(1) == null, "Machine snapshot wrote through");
                container.getPersistentDataContainer().set(key, PersistentDataType.INTEGER, 73);
                require(container.update(false, false), "Machine snapshot refused");
            }
            container = (org.bukkit.block.Container) block.getState();
            inv = container.getInventory();
            require(inv.getItem(0).getType() == Material.EMERALD && inv.getItem(0).getAmount() == 5
                    && inv.getItem(1).getType() == Material.DIAMOND && inv.getItem(1).getAmount() == 3
                    && Integer.valueOf(73).equals(container.getPersistentDataContainer().get(key, PersistentDataType.INTEGER)),
                    "Machine data lost");
            System.setProperty(MACHINE, "plugin".equals(step) ? "edited" : "verified");
        }
        later(1, () -> machinePoll(n + 1));
    }

    private static String propertyName(int i) {
        if (i >= 14) return "minecraft:carved_pumpkin[facing=" + (i == 14 ? "west" : "east") + "]";
        if (i >= 12) return "minecraft:oak_log[axis=" + (i == 12 ? "x" : "z") + "]";
        if (i >= 8) return "youer_probe:tone[powered=" + ((i & 1) != 0) + ",tone=" + (i < 10 ? "soft" : "bright") + "]";
        var modes = new String[]{"off", "on", "low", "high"};
        return "youer_probe:" + (i < 4 ? "signal" : "volume") + "[mode=" + modes[i >> 1]
                + ",powered=" + ((i & 1) != 0) + "]";
    }

    private Object[] propertyStates(org.bukkit.plugin.Plugin plugin) throws ReflectiveOperationException {
        var loader = plugin.getClass().getClassLoader();
        var getAdapter = plugin.getClass().getDeclaredMethod("getBukkitImplAdapter");
        require(getAdapter.trySetAccessible(), "Cannot inspect WorldEdit adapter");
        Object adapter = getAdapter.invoke(plugin);
        require(adapter != null, "WorldEdit native adapter missing");
        var data = org.bukkit.block.data.BlockData.class;
        var convert = loader.loadClass("com.sk89q.worldedit.bukkit.BukkitAdapter").getMethod("adapt", data);
        var state = loader.loadClass("com.sk89q.worldedit.world.block.BlockState");
        var id = adapter.getClass().getMethod("getInternalBlockStateId", data);
        var roundTrip = adapter.getClass().getMethod("getInternalBlockStateId", state);
        var ids = new java.util.HashSet<Integer>();
        Object[] states = new Object[16];
        for (int i = 0; i < states.length; ++i) {
            var reference = Bukkit.createBlockData(propertyName(i));
            var input = write ? reference : world.getBlockAt(-514 + (i & 3), 122, -514 + ((i >> 2) * 4)).getBlockData();
            var converted = convert.invoke(null, input);
            var expected = (java.util.OptionalInt)id.invoke(adapter, reference);
            var actual = (java.util.OptionalInt)roundTrip.invoke(adapter, converted);
            require(expected.isPresent() && expected.equals(actual) && ids.add(actual.getAsInt()),
                    "WorldEdit property conversion " + input + " -> " + converted + " ids=" + expected + "/" + actual);
            states[i] = converted;
        }
        return states;
    }

    private void verifyProperties(boolean undone) {
        verifyProperties(undone, false);
    }

    private void verifyProperties(boolean undone, boolean flipped) {
        for (int i = 0; i < 16; ++i) {
            int target = flipped && i < 12 ? i ^ 2 : i;
            var actual = world.getBlockAt(-514 + (i & 3), 122, -514 + ((i >> 2) * 4));
            if (undone) require(actual.getType().isAir(), "WorldEdit left mod block " + i);
            else require(actual.getBlockData().getAsString().equals(Bukkit.createBlockData(propertyName(target)).getAsString()),
                    "Wrong mod properties " + propertyName(target) + " got " + actual.getBlockData());
        }
    }

    // Exercise the plugin's own class loader. The probe must still boot on the
    // migration server, where WorldEdit and the other releases are absent.
    private void checkWorldEdit() {
        var plugin = Bukkit.getPluginManager().getPlugin("WorldEdit");
        require(plugin != null && plugin.isEnabled(), "WorldEdit missing");
        var key = new NamespacedKey(this, "worldedit");
        Chunk[] corners = new Chunk[4];
        for (int i = 0; i < 4; ++i) {
            var chunk = world.getChunkAtAsync(-33 + (i & 1), -33 + (i >> 1), write, false).join();
            require(chunk != null && chunk.isLoaded(), "Missing WorldEdit chunk " + i);
            require(chunk.addPluginChunkTicket(this), "Cannot pin WorldEdit chunk " + i);
            if (write) chunk.getPersistentDataContainer().set(key, PersistentDataType.INTEGER, 41 + i);
            corners[i] = chunk;
        }
        Object[] props;
        try {
            props = propertyStates(plugin);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("WorldEdit property conversion failed during " + phase, failure);
        }
        if (write) {
            var loader = plugin.getClass().getClassLoader();
            try {
                var api = loader.loadClass("com.sk89q.worldedit.WorldEdit");
                var singleton = api.getMethod("getInstance").invoke(null);
                var target = loader.loadClass("com.sk89q.worldedit.bukkit.BukkitAdapter")
                        .getMethod("adapt", World.class).invoke(null, world);
                var session = api.getMethod("newEditSession", loader.loadClass("com.sk89q.worldedit.world.World"));
                var edit = loader.loadClass("com.sk89q.worldedit.EditSession");
                var vec = loader.loadClass("com.sk89q.worldedit.math.BlockVector3");
                var at = vec.getMethod("at", int.class, int.class, int.class);
                var set = edit.getMethod("setBlock", vec, loader.loadClass("com.sk89q.worldedit.world.block.BlockStateHolder"));
                var type = loader.loadClass("com.sk89q.worldedit.world.block.BlockTypes").getField("SEA_LANTERN").get(null);
                var lamp = type.getClass().getMethod("getDefaultState").invoke(type);
                for (int pass = 0; pass < 2; ++pass) {
                    var history = (AutoCloseable)session.invoke(singleton, target);
                    try (history) {
                        for (int i = 0; i < props.length; ++i) {
                            var atBlock = at.invoke(null, -514 + (i & 3), 122, -514 + ((i >> 2) * 4));
                            require(Boolean.TRUE.equals(set.invoke(history, atBlock, props[i])), "Mod property write " + i);
                        }
                        for (int i = 0; i < 4; ++i) {
                            var atCorner = at.invoke(null, -513 + (i & 1), 126, -513 + (i >> 1));
                            require(Boolean.TRUE.equals(set.invoke(history, atCorner, lamp)), "WorldEdit did not change " + i);
                        }
                    }
                    verifyCorners(Material.SEA_LANTERN);
                    if (pass == 0) {
                        try (var undo = (AutoCloseable)session.invoke(singleton, target)) {
                            edit.getMethod("undo", edit).invoke(history, undo);
                        }
                        verifyCorners(Material.AIR);
                    }
                }
                // Change only a non-vanilla value, then require the exact original
                // state and type to be recovered by the plugin's history.
                var change = (AutoCloseable)session.invoke(singleton, target);
                try (change) {
                    for (int i = 0; i < 12; ++i) {
                        var position = at.invoke(null, -514 + (i & 3), 122, -514 + ((i >> 2) * 4));
                        require(Boolean.TRUE.equals(set.invoke(change, position, props[i ^ 2])), "Property-only edit " + i);
                    }
                }
                verifyProperties(false, true);
                try (var undo = (AutoCloseable)session.invoke(singleton, target)) {
                    edit.getMethod("undo", edit).invoke(change, undo);
                }
                verifyProperties(false);
            } catch (Exception failure) {
                throw new AssertionError("WorldEdit API failed", failure);
            }
        }
        verifyCorners(Material.SEA_LANTERN);
        getLogger().info("CHUNK_PROBE MOD_PROPERTIES " + phase);
        awaitCornerLight(corners, key, 0);
    }

    private void verifyCorners(Material expected) {
        verifyProperties(expected == Material.AIR);
        for (int i = 0; i < 4; ++i) {
            require(world.getBlockAt(-513 + (i & 1), 126, -513 + (i >> 1)).getType() == expected,
                    "Unexpected WorldEdit corner " + i + " expected " + expected);
        }
    }

    private void awaitCornerLight(Chunk[] corners, NamespacedKey key, int attempts) {
        for (int i = 0; i < 4; ++i) {
            int light = world.getBlockAt(-513 + (i & 1), 127, -513 + (i >> 1)).getLightFromBlocks();
            if (light != 14) {
                require(attempts < 120, "WorldEdit light " + i + " = " + light);
                later(1, () -> awaitCornerLight(corners, key, attempts + 1));
                return;
            }
        }
        for (int i = 0; i < 4; ++i) {
            require(Integer.valueOf(41 + i).equals(corners[i].getPersistentDataContainer().get(key, PersistentDataType.INTEGER)),
                    "WorldEdit lost PDC " + i);
            require(corners[i].removePluginChunkTicket(this), "WorldEdit ticket lost " + i);
        }
        getLogger().info("CHUNK_PROBE WORLDEDIT " + phase);
        checkReleases();
    }

    private void runAfterMachine() {
        if (!write) {
            Chunk cold = world.getChunkAt(-1, 64, false);
            require(!cold.isEntitiesLoaded(), "Entity test position unexpectedly warm");
            long count = Arrays.stream(cold.getEntities()).filter(entity -> entity.getScoreboardTags().contains("cold-probe")).count();
            require(cold.isEntitiesLoaded() && count == 1, "Cold entity query returned " + count);
            getLogger().info("CHUNK_PROBE COLD_ENTITIES");
        }
        if (!Boolean.getBoolean("youer.probe.releases")) {
            checkQueue();
            return;
        }
        checkWorldEdit();
    }

    private void checkReleases() {
        extraWorld();
        require(Bukkit.getPluginManager().isPluginEnabled("Chunky"), "Chunky missing");
        if (write) {
            for (int i = 0; i < 25; ++i) {
                require(!world.isChunkGenerated(254 + i / 5, 254 + i % 5), "Chunky sample was already generated");
            }
            require(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "chunky start " + world.getName()
                    + " square 4104 4104 32"), "Could not dispatch Chunky");
            awaitChunky(0);
        } else {
            var samples = new ArrayList<CompletableFuture<Chunk>>();
            for (int i = 0; i < 25; ++i) {
                samples.add(world.getChunkAtAsync(254 + i / 5, 254 + i % 5, false, false));
            }
            CompletableFuture.allOf(samples.toArray(CompletableFuture[]::new)).whenComplete((ignored, failure) ->
                    later(1, () -> {
                        if (failure != null) throw new AssertionError(failure);
                        for (int i = 0; i < 25; ++i) {
                            Chunk chunk = samples.get(i).join();
                            require(chunk != null && chunk.getX() == 254 + i / 5 && chunk.getZ() == 254 + i % 5,
                                    "Lost Chunky sample " + i);
                            world.unloadChunkRequest(chunk.getX(), chunk.getZ());
                        }
                        getLogger().info("CHUNK_PROBE CHUNKY read 25");
                        checkQueue();
                    }));
        }
    }

    private void awaitChunky(int attempts) {
        require(attempts < 120, "Chunky did not load the full selection " + generated);
        if (generated.cardinality() < 25) {
            later(5, () -> awaitChunky(attempts + 1));
            return;
        }
        getLogger().info("CHUNK_PROBE CHUNKY write 25");
        checkQueue();
    }

    private void checkQueue() {
        // Queue three requests for one cold holder. Cancel the middle one. The first
        // callback must be able to wait for its sibling without holding up the scheduler.
        var first = world.getChunkAtAsync(-96, -96, write, false);
        insideLoad = first;
        var cancelled = world.getChunkAtAsync(-96, -96, write, false);
        var sibling = world.getChunkAtAsync(-96, -96, write, false);
        require(cancelled.cancel(false), "Cannot cancel queued load");
        var nested = first.thenApply(chunk -> chunk != null && sibling.join() != null && Bukkit.isPrimaryThread());
        require(first.join() != null && nested.join() && cancelled.isCancelled(), "Sibling callback or cancellation");
        insideLoad = null;
        require(resolvedInEvent, "Main-thread wait inside ChunkLoadEvent failed");
        try {
            var other = world.getChunkAtAsync(-130, -97, write, true).thenApply(chunk -> chunk != null && Bukkit.isPrimaryThread());
            require(other.get(10, java.util.concurrent.TimeUnit.SECONDS), "Dependent future did not complete");
            world.unloadChunkRequest(-130, -97);
        } catch (Exception failure) {
            throw new AssertionError("Main thread wait", failure);
        }
        require(world.getChunkAtAsync(-8192, 8192, false, true).join() == null, "Missing request generated terrain");
        world.unloadChunkRequest(-96, -96);
        // A worker must not be able to complete a cold load on the wrong thread.
        CompletableFuture.supplyAsync(() -> world.getChunkAtAsync(-97, -96, write, true)
                .thenApply(chunk -> chunk != null && Bukkit.isPrimaryThread())).thenCompose(f -> f)
                .whenComplete((ok, failure) -> later(1, () -> {
                    if (failure != null) throw new AssertionError(failure);
                    require(Boolean.TRUE.equals(ok), "Worker chunk callback did not run on the server thread");
                    world.unloadChunkRequest(-97, -96);
                    getLogger().info("CHUNK_PROBE QUEUE");
                    if (write) runBatch();
                    else {
                        startBurst();
                        afterBurst(this::runBatch);
                    }
                }));
    }

    private CompletableFuture<Void> burst;
    private CompletableFuture<Chunk> cancelInLoad;

    private CompletableFuture<Void> requestInBurst(int x, int z, boolean urgent) {
        return world.getChunkAtAsync(x, z, write, urgent).thenAccept(chunk -> {
            require(Bukkit.isPrimaryThread() && chunk != null && chunk.getWorld() == world
                    && chunk.getX() == x && chunk.getZ() == z, "Wrong burst callback at " + x + "," + z);
        });
    }

    private void startBurst() {
        List<CompletableFuture<Void>> requests = new ArrayList<>();
        // Cross the 64-request batch and 128-promotion boundaries twice.
        // On write, the client is walking across chunk borders at the same time.
        cancelInLoad = world.getChunkAtAsync(144, 144, write, false);
        for (int x = 144; x <= 160; ++x) {
            for (int z = 144; z < 160; ++z) requests.add(requestInBurst(x, z, false));
            requests.add(requestInBurst(x, 149, false));
            requests.add(requestInBurst(x, 150, true));
            var cancelled = world.getChunkAtAsync(x, 151, write, false);
            require(cancelled.cancel(false) && cancelled.isCancelled(), "Cannot cancel queued burst duplicate");
        }
        burst = CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).thenRun(() -> {
            require(cancelInLoad.isCancelled(), "Missed cancellation in load event");
            getLogger().info("CHUNK_PROBE BURST unique=272 duplicates=34 cancelled=18");
        });
    }

    private void afterBurst(Runnable next) {
        require(burst != null, "Burst was not started");
        burst.whenComplete((unused, failure) -> later(1, () -> {
            if (failure != null) throw new AssertionError("Burst callbacks", failure);
            next.run();
        }));
    }

    private void runBatch() {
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

    private static org.bukkit.plugin.Plugin newTicketOwner(boolean enabled) {
        var type = org.bukkit.plugin.Plugin.class;
        return (org.bukkit.plugin.Plugin)java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[] { type }, (owner, method, args) -> switch (method.getName()) {
                    case "isEnabled" -> enabled;
                    case "hashCode" -> "ProbeOwner".hashCode();
                    case "equals" -> args[0] instanceof org.bukkit.plugin.Plugin other && other.getName().equals("ProbeOwner");
                    case "toString", "getName" -> "ProbeOwner";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private void checkWorld() {
        world.addPluginChunkTicket(63, 64, this);
        world.addPluginChunkTicket(64, 64, this);
        System.setProperty("youer.probe.regionReady", "true");
        Chunk source = world.getChunkAt(63, 64);
        require(world.getPluginChunkTickets(63, 64).contains(this), "Missing plugin ticket");
        require(!world.addPluginChunkTicket(63, 64, this), "Duplicate plugin ticket accepted");
        require(world.getPluginChunkTickets().get(this).size() == 2, "Unexpected plugin ticket count");
        var one = newTicketOwner(true);
        var two = newTicketOwner(true);
        try {
            world.addPluginChunkTicket(64, 64, newTicketOwner(false));
            throw new AssertionError("Disabled plugin accepted");
        } catch (IllegalStateException expected) {}
        require(one.equals(two) && world.addPluginChunkTicket(64, 64, one) && world.addPluginChunkTicket(64, 64, two),
                "Same-name registration failed");
        var owners = world.getPluginChunkTickets();
        require(owners.get(one).size() == 1 && owners.get(two).size() == 1, "Plugin owners merged");
        require(world.removePluginChunkTicket(64, 64, one) && !world.getPluginChunkTickets().containsKey(one)
                && world.getPluginChunkTickets(64, 64).stream().anyMatch(owner -> owner == two)
                && world.removePluginChunkTicket(64, 64, two), "Same-class plugin owners interfered");
        require(Arrays.stream(world.getLoadedChunks()).anyMatch(c -> c.getX() == 63 && c.getZ() == 64), "Loaded chunk missing");
        require(source.isEntitiesLoaded(), "Missing entity snapshot");
        var first = world.getChunkAtAsync(63, 64, false, false);
        require(first.isDone() && first.join() != null, "Warm lookup was deferred");
        first.obtrudeValue(null);
        require(world.getChunkAtAsync(63, 64, false, false).getNow(null) != null, "Shared mutable future");
        // Both (-1,54) and (63,32) occupy the same cache slot as (63,64).
        world.getChunkAt(-1, 54);
        world.getChunkAt(63, 32);
        Chunk alias = world.getChunkAt(-1, 64);
        require(world.loadChunk(-1, 64, false), "Cannot retain generated terrain");
        if (write) {
            var persisted = world.spawn(new Location(world, -7.5, 107, 1030.5), ArmorStand.class);
            persisted.setGravity(false);
            persisted.setPersistent(true);
            persisted.addScoreboardTag("cold-probe");
        }
        require(!world.loadChunk(8192, 8192, false), "Non-generating load created terrain");
        for (int repeat = 0; repeat < 32; ++repeat) {
            require(world.getChunkAtAsync(63, 64, false, false).getNow(null).getX() == 63, "Positive cache alias");
            require(world.getChunkAtAsync(-1, 64, false, false).getNow(null).getX() == -1, "Negative cache alias");
            require(world.getChunkAtAsync(-1, 54, false, false).getNow(null).getX() == -1, "Diagonal cache alias");
            require(world.getChunkAtAsync(63, 32, false, false).getNow(null).getZ() == 32, "Vertical cache alias");
        }
        require(alias.isLoaded(), "Cache collision affected the held chunk");
        NamespacedKey entityKey = new NamespacedKey(this, "entity");
        if (write) {
            stand = world.spawn(new Location(world, 1031.5, 107, 1030.5), ArmorStand.class);
            stand.setGravity(false);
            stand.setPersistent(true);
            source.getPersistentDataContainer().set(entityKey, PersistentDataType.STRING, stand.getUniqueId().toString());
            getLogger().info("CHUNK_PROBE TRANSFER " + stand.getUniqueId());
            Location destination = new Location(world, 1023.75, 107, 1030.5);
            // The first request comes from a worker. Cancellation must leave the stand in place.
            CompletableFuture.supplyAsync(() -> stand.teleportAsync(destination)).thenCompose(value -> value)
                    .whenComplete((ok, failure) -> later(1, () -> {
                        if (failure != null) throw new AssertionError(failure);
                        require(!ok && stand.getLocation().getBlockX() == 1031, "Teleport cancellation ignored");
                        stand.teleportAsync(destination).whenComplete((success, error) -> {
                            boolean primary = Bukkit.isPrimaryThread();
                            later(1, () -> {
                                if (error != null) throw new AssertionError(error);
                                require(primary && success && teleports == 2, "Bad teleport result");
                                require(Arrays.asList(source.getEntities()).contains(stand), "Entity absent after teleport");
                                moved = true;
                            });
                        });
                    }));
        } else {
            String id = source.getPersistentDataContainer().get(entityKey, PersistentDataType.STRING);
            getLogger().info("CHUNK_PROBE TRANSFER " + id);
            var saved = Arrays.stream(source.getEntities())
                    .filter(entity -> entity.getUniqueId().toString().equals(id)).toList();
            require(saved.size() == 1 && saved.get(0) instanceof ArmorStand, "Lost or duplicated entity after restart");
            saved.get(0).remove();
            moved = true;
        }
        world.refreshChunk(63, 64);
        NamespacedKey key = new NamespacedKey(this, "persist");
        Block lamp = world.getBlockAt(1023, 100, 1030);
        Block neighbor = world.getBlockAt(1024, 100, 1030);
        if (write) world.setBiome(1018, 114, 1030, org.bukkit.block.Biome.DESERT);
        require(world.getBiome(1018, 114, 1030) == org.bukkit.block.Biome.DESERT, "Biome write lost");
        require(world.getBiome(1010, 114, 1030) == org.bukkit.block.Biome.PLAINS, "Biome write leaked");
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
        require(moved, "Entity teleport did not complete");
        world.removePluginChunkTickets(this);
        for (int x = 60; x < 68; ++x) {
            for (int z = 60; z < 68; ++z) world.unloadChunkRequest(x, z);
        }
        require(world.getPluginChunkTickets(63, 64).isEmpty(), "Plugin ticket leaked");
        later(100, () -> {
            getLogger().info("CHUNK_PROBE Bukkit loads=" + loads + " unloads=" + unloads
                    + " entityLoads=" + entityLoads + " entityUnloads=" + entityUnloads + " teleports=" + teleports);
            require(world.isChunkLoaded(-1, 64), "Manual load expired");
            require(world.unloadChunk(-1, 64, true) && !world.isChunkLoaded(-1, 64), "Manual load leaked");
            require(world.loadChunk(-1, 64, false), "Cold manual load missed persisted terrain");
            world.unloadChunkRequest(-1, 64);
            require(!badThread, "An event was delivered off the main thread");
            require(!world.isChunkLoaded(63, 64) && world.isChunkGenerated(63, 64), "Stale cache or missing generated chunk");
            require(!world.isChunkGenerated(8192, 8192), "Missing terrain reported as generated");
            require(loads == 1 && unloads == 1 && entityLoads == 1 && entityUnloads == 1, "Unbalanced chunk events");
            if (write) {
                if (Boolean.getBoolean("youer.probe.releases")) {
                    guardedWorld = Bukkit.createWorld(new org.bukkit.WorldCreator("probe-guard")
                            .copy(world));
                    require(guardedWorld != null && guardedWorld != world, "Missing command guard world");
                }
                require(world.addPluginChunkTicket(31, 5, this), "Cannot pin login chunk");
                visible = world.spawn(new Location(world, 508.5, -60, 82.5), ArmorStand.class);
                hidden = world.spawn(new Location(world, 509.5, -60, 82.5), ArmorStand.class);
                visible.setGravity(false);
                hidden.setGravity(false);
                var marker = world.getBlockAt(505, 48, 82);
                marker.setType(Material.SEA_LANTERN);
                later(8, () -> {
                    require(marker.getLightFromBlocks() == 15, "Missing client light marker");
                    getLogger().info("CHUNK_PROBE LOGIN_READY");
                });
            } else complete();
        });
    }

    private void complete() {
        done = true;
        getLogger().info("CHUNK_PROBE PASS " + phase);
        Bukkit.shutdown();
    }

    private static void require(boolean valid, String why) {
        if (!valid) {
            System.err.println("CHUNK_PROBE FAIL " + why);
            throw new AssertionError(why);
        }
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
