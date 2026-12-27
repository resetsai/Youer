package com.mohistmc.youer.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

/** Tick-thread admission for a player who keeps the same handle across dimensions. */
public final class PlayerTransfer implements AutoCloseable {
    private final ServerPlayer player;
    private final ServerLevel source, destination;
    private final int chunkX, chunkZ;
    private boolean accepted, consumed, attached;

    private PlayerTransfer(ServerPlayer player, ServerLevel destination, Vec3 point) {
        this.player = player;
        this.source = player.serverLevel();
        this.destination = destination;
        this.chunkX = net.minecraft.util.Mth.floor(point.x) >> 4;
        this.chunkZ = net.minecraft.util.Mth.floor(point.z) >> 4;
    }

    /** Dispatch both vetoes while the client and the source indexes are still intact.
     * The event's level is the destination. The player still belongs to the source. */
    public static PlayerTransfer begin(ServerPlayer player, ServerLevel destination, Vec3 point) {
        if (player.youer$transfer != null || player.youer$respawning != null || player.level() == destination) return null;
        if (!destination.getServer().isSameThread()) throw new IllegalStateException("Off-thread player transfer");
        var transfer = new PlayerTransfer(player, destination, point);
        player.youer$transfer = transfer;
        ++transfer.source.youer$transfers;
        ++destination.youer$transfers;
        try {
            if (!transfer.ready() || !CommonHooks.onTravelToDimension(player, destination.dimension())
                    || !transfer.ready() || NeoForge.EVENT_BUS.post(new EntityJoinLevelEvent(player, destination)).isCanceled()
                    || !transfer.ready()) return null;
            transfer.accepted = true;
            return transfer;
        } finally {
            if (!transfer.accepted) transfer.close();
        }
    }

    private boolean ready() {
        var server = source.getServer();
        if (player.serverLevel() != source || player.isRemoved() || player.connection == null
                || player.connection.isDisconnected() || player.connection.player != player
                || source.youer$unloaded || destination.youer$unloaded
                || destination.getServer() != server || server.getLevel(destination.dimension()) != destination
                || source.getEntity(player.getUUID()) != player) return false;
        return ((ChunkSystemLevel)(Object)source).moonrise$getEntityLookup().canRemoveEntity(player)
                && ((ChunkSystemLevel)(Object)destination).moonrise$getEntityLookup().youer$canAdmit(player, chunkX, chunkZ);
    }

    /** Dismount, wake-up and inventory callbacks can change the player's state. */
    public boolean ready(ServerPlayer player, ServerLevel target) {
        return this.player == player && player.youer$transfer == this && destination == target
                && accepted && !consumed && ready();
    }

    public boolean consume(ServerLevel target) {
        if (!accepted || consumed || player.level() != destination || target != destination || player.isRemoved()) return false;
        consumed = true;
        return true;
    }

    public void attached(ServerLevel target) {
        if (!consumed || target != destination || target.getEntity(player.getUUID()) != player) {
            throw new IllegalStateException("Unexpected player transfer target " + player.getUUID());
        }
        attached = true;
        close();
    }

    public boolean succeeded() {
        return attached;
    }

    @Override public void close() {
        if (player.youer$transfer != this) return;
        player.youer$transfer = null;
        --source.youer$transfers;
        --destination.youer$transfers;
        if (accepted && !attached && source.getEntity(player.getUUID()) != player
                && player.connection.player == player) player.connection.youer$abortAdmission(true);
    }

    /** Death replaces the handle, unlike travel. Keep both worlds open while
     * callbacks run and bind both packet listeners before the clone event. */
    public static final class Respawn implements AutoCloseable {
        private final ServerPlayer original;
        private final ServerLevel source;
        private ServerPlayer current;
        private ServerLevel target;
        private boolean approved, registered;

        public Respawn(ServerPlayer player) {
            original = current = player;
            source = player.serverLevel();
            player.youer$respawning = this;
            ++source.youer$transfers;
        }

        public boolean reserve(ServerLevel level) {
            if (level.youer$unloaded || source.getServer().getLevel(level.dimension()) != level
                    || original.connection.isDisconnected() || original.connection.player != original) return false;
            target = level;
            ++target.youer$transfers;
            return true;
        }

        public void bind(ServerPlayer player) {
            current = player;
            player.youer$respawning = this;
            player.joining = false;
            player.sentListPacket = original.sentListPacket;
            player.connection.setPlayer(player);
        }

        private boolean ready() {
            if (current.isRemoved() || current.level() != target || current.connection.player != current
                    || current.connection.isDisconnected() || target.youer$unloaded) return false;
            var pos = current.chunkPosition();
            return ((ChunkSystemLevel)(Object)target).moonrise$getEntityLookup().youer$canAdmit(current, pos.x, pos.z);
        }

        public boolean approve() {
            approved = ready() && !NeoForge.EVENT_BUS.post(new EntityJoinLevelEvent(current, target)).isCanceled() && ready();
            return approved;
        }

        public boolean consume(ServerPlayer player, ServerLevel level) {
            if (!approved || player != current || level != target || !ready()) return false;
            approved = false;
            return true;
        }

        public boolean register() {
            if (!target.youer$hasPlayer(current) || current.connection.isDisconnected()
                    || current.connection.player != current) return false;
            // Post-respawn hooks may teleport this live player to another dimension.
            current.youer$respawning = null;
            registered = true;
            return true;
        }

        @Override public void close() {
            original.respawn$reason = null;
            original.respawn$location = null;
            original.youer$respawning = null;
            if (current.youer$respawning == this) current.youer$respawning = null;
            --source.youer$transfers;
            if (target != null) --target.youer$transfers;
            if (!registered && current.connection.player == current) current.connection.youer$abortAdmission(true);
        }
    }
}
