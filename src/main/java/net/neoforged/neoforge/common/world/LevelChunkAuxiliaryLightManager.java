/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.common.world;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LightEngine;
import net.neoforged.neoforge.common.util.INBTSerializable;
import net.neoforged.neoforge.network.payload.AuxiliaryLightDataPayload;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class LevelChunkAuxiliaryLightManager implements AuxiliaryLightManager, INBTSerializable<ListTag> {
    public static final String LIGHT_NBT_KEY = "neoforge:aux_lights";

    private final LevelChunk owner;
    private final Map<BlockPos, Byte> lights = new ConcurrentHashMap<>();

    public LevelChunkAuxiliaryLightManager(LevelChunk owner) {
        this.owner = owner;
    }

    @Override
    public void setLightAt(BlockPos pos, int value) {
        pos = pos.immutable();
        value = Mth.clamp(value, 0, LightEngine.MAX_LEVEL);

        Byte oldValue;
        if (value > 0) {
            oldValue = lights.put(pos, (byte) value);
        } else {
            oldValue = lights.remove(pos);
        }
        if (Objects.requireNonNullElse(oldValue, (byte) 0) != value) {
            var level = owner.getLevel();
            var engine = level.getChunkSource().getLightEngine();
            if (level instanceof net.minecraft.server.level.ServerLevel) {
                // A saved diagonal may outlive both this owner and the two
                // intervening neighbours. Keep the stamp even for the last removal.
                owner.youer$changeLightRevision();
                var lighting = ((ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider) (Object) engine)
                        .starlight$getLightEngine();
                // Read the active stage and ownership together. Persisted FULL
                // data may still be serving only as a neighbour's lighting halo.
                var holder = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel) level)
                        .moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(owner.getPos().x, owner.getPos().z);
                var ready = holder == null ? null : holder.getLastChunkCompletion();
                var current = ready == null ? null : ready.chunk();
                if (current instanceof net.minecraft.world.level.chunk.ImposterProtoChunk proxy) current = proxy.getWrapped();
                if (current != owner) owner.setLightCorrect(false);
                else if (!ready.genStatus().isOrAfter(net.minecraft.world.level.chunk.status.ChunkStatus.LIGHT) || !owner.isLightCorrect()) {
                    lighting.getServerLightQueue().queueColdChange(owner, pos);
                } else engine.checkBlock(pos);
            } else {
                engine.checkBlock(pos);
            }
            owner.setUnsaved(true);
        }
    }

    @Override
    public int getLightAt(BlockPos pos) {
        return lights.getOrDefault(pos, (byte) 0);
    }

    @Nullable
    @Override
    public ListTag serializeNBT(HolderLookup.Provider provider) {
        if (lights.isEmpty()) {
            return null;
        }

        ListTag list = new ListTag();
        lights.forEach((pos, light) -> {
            CompoundTag tag = new CompoundTag();
            tag.putLong("pos", pos.asLong());
            tag.putByte("level", light);
            list.add(tag);
        });
        return list;
    }

    @Override
    public void deserializeNBT(HolderLookup.Provider provider, ListTag list) {
        for (int i = 0; i < list.size(); i++) {
            CompoundTag tag = list.getCompound(i);
            lights.put(BlockPos.of(tag.getLong("pos")), tag.getByte("level"));
        }
    }

    public Packet<?> sendLightDataTo(ClientboundLevelChunkWithLightPacket chunkPacket) {
        return new ClientboundBundlePacket(List.of(chunkPacket, new ClientboundCustomPayloadPacket(
                new AuxiliaryLightDataPayload(owner.getPos(), Map.copyOf(lights)))));
    }

    public void handleLightDataSync(Map<BlockPos, Byte> lights) {
        this.lights.clear();
        this.lights.putAll(lights);
    }
}
