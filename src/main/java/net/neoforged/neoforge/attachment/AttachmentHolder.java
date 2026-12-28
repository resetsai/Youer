/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.attachment;

import com.mojang.logging.LogUtils;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Implementation class for objects that can hold data attachments.
 * For the user-facing methods, see {@link IAttachmentHolder}.
 */
public abstract class AttachmentHolder implements IAttachmentHolder {
    public static final String ATTACHMENTS_NBT_KEY = "neoforge:attachments";
    private static final boolean IN_DEV = !FMLLoader.isProduction();
    private static final Logger LOGGER = LogUtils.getLogger();

    private void validateAttachmentType(AttachmentType<?> type) {
        Objects.requireNonNull(type);
        if (!IN_DEV) return;

        if (!NeoForgeRegistries.ATTACHMENT_TYPES.containsValue(type)) {
            throw new IllegalArgumentException("Data attachment type with default value " + type.defaultValueSupplier.apply(getExposedHolder()) + " must be registered!");
        }
    }

    @Nullable
    Map<AttachmentType<?>, Object> attachments = null;

    // Only holders with unknown or undecodable persistent data pay for a map.
    // These tags never enter the typed API or the network sync path.
    @Nullable
    private CompoundTag youer$unread;

    private void youer$retain(String key, Tag raw) {
        if (youer$unread == null) youer$unread = new CompoundTag();
        youer$unread.put(key, raw.copy());
    }

    private void youer$forget(AttachmentType<?> type) {
        if (youer$unread == null) return;
        var id = NeoForgeRegistries.ATTACHMENT_TYPES.getKey(type);
        if (id != null) youer$unread.remove(id.toString());
        if (youer$unread.isEmpty()) youer$unread = null;
    }

    final void youer$copyUnreadTo(AttachmentHolder target, boolean death) {
        if (youer$unread == null) return;
        for (String key : youer$unread.getAllKeys()) {
            ResourceLocation id = ResourceLocation.tryParse(key);
            var type = id == null ? null : NeoForgeRegistries.ATTACHMENT_TYPES.get(id);
            if (death && (type == null || !type.copyOnDeath)) continue;
            if (type != null && target.hasData(type)) continue;
            target.youer$retain(key, youer$unread.get(key));
        }
    }

    final boolean youer$isUnread(AttachmentType<?> type) {
        return youer$unread != null && youer$unread.contains(NeoForgeRegistries.ATTACHMENT_TYPES.getKey(type).toString());
    }

    /**
     * Create the attachment map if it does not yet exist, or return the current map.
     */
    final Map<AttachmentType<?>, Object> getAttachmentMap() {
        if (attachments == null) {
            attachments = new IdentityHashMap<>(4);
        }
        return attachments;
    }

    /**
     * Returns the attachment holder that is exposed to the user.
     * This is the same as {@code this} for most cases,
     * but when using {@link AsField} it is the field holder.
     */
    IAttachmentHolder getExposedHolder() {
        return this;
    }

    @Override
    public final boolean hasAttachments() {
        return attachments != null && !attachments.isEmpty();
    }

    @Override
    public final boolean hasData(AttachmentType<?> type) {
        validateAttachmentType(type);
        return attachments != null && attachments.containsKey(type);
    }

    @Override
    public final <T> T getData(AttachmentType<T> type) {
        validateAttachmentType(type);
        T ret = (T) getAttachmentMap().get(type);
        if (ret == null) {
            ret = type.defaultValueSupplier.apply(getExposedHolder());
            attachments.put(type, ret);
            syncData(type);
        }
        return ret;
    }

    @Override
    @Nullable
    public <T> T getExistingDataOrNull(AttachmentType<T> type) {
        validateAttachmentType(type);
        if (attachments == null) {
            return null;
        }
        return (T) this.attachments.get(type);
    }

    @Override
    @MustBeInvokedByOverriders
    public <T> @Nullable T setData(AttachmentType<T> type, T data) {
        validateAttachmentType(type);
        Objects.requireNonNull(data);
        youer$forget(type);
        var previousData = (T) getAttachmentMap().put(type, data);
        syncData(type);
        return previousData;
    }

    @Override
    @MustBeInvokedByOverriders
    public <T> @Nullable T removeData(AttachmentType<T> type) {
        validateAttachmentType(type);
        youer$forget(type);
        if (attachments == null) {
            return null;
        }
        var previousData = (T) attachments.remove(type);
        syncData(type);
        return previousData;
    }

    /**
     * Writes the serializable attachments to a tag.
     * Returns {@code null} if there are no serializable attachments.
     */
    @Nullable
    public final CompoundTag serializeAttachments(HolderLookup.Provider provider) {
        CompoundTag tag = youer$unread == null ? null : youer$unread.copy();
        if (attachments == null) return tag;
        for (var entry : attachments.entrySet()) {
            var type = entry.getKey();
            var key = NeoForgeRegistries.ATTACHMENT_TYPES.getKey(type);
            if (type.serializer != null) {
                // A lazy getData() may have installed a default for a failed decoder.
                // Only an explicit setData/removeData may replace the saved value.
                if (youer$unread != null && youer$unread.contains(key.toString())) continue;
                try {
                    Tag serialized = ((IAttachmentSerializer<?, Object>) type.serializer).write(entry.getValue(), provider);
                    if (serialized != null) {
                        if (tag == null)
                            tag = new CompoundTag();
                        tag.put(key.toString(), serialized.copy());
                    }
                } catch (Exception exception) {
                    if (getExposedHolder() instanceof net.minecraft.world.level.chunk.ChunkAccess chunk) {
                        throw new IllegalStateException("Cannot serialize chunk attachment " + key + " at " + chunk.getPos(), exception);
                    }
                    if (getExposedHolder() instanceof net.minecraft.world.level.block.entity.BlockEntity block) {
                        throw new IllegalStateException("Cannot serialize block entity attachment " + key + " at " + block.getBlockPos(), exception);
                    }
                    if (getExposedHolder() instanceof net.minecraft.world.entity.Entity entity) {
                        throw new IllegalStateException("Cannot serialize entity attachment " + key + " for " + entity.getUUID(), exception);
                    }
                    throw new IllegalStateException("Cannot serialize data attachment " + key, exception);
                }
            }
        }
        return tag;
    }

    /**
     * Reads serializable attachments from a tag previously created via {@link #serializeAttachments(HolderLookup.Provider)}.
     *
     * <p>This does not trigger {@link IAttachmentHolder#syncData syncing} of the deserialized attachments.
     */
    public final void deserializeAttachments(HolderLookup.Provider provider, CompoundTag tag) {
        for (var key : tag.getAllKeys()) {
            ResourceLocation id = ResourceLocation.tryParse(key);
            var type = id == null ? null : NeoForgeRegistries.ATTACHMENT_TYPES.get(id);
            Tag raw = tag.get(key);
            if (type == null || type.serializer == null) {
                youer$retain(key, raw);
                continue;
            }

            try {
                Object value = ((IAttachmentSerializer<Tag, ?>) type.serializer)
                        .read(getExposedHolder(), raw.copy(), provider);
                getAttachmentMap().put(type, Objects.requireNonNull(value, "Null attachment"));
                youer$forget(type);
            } catch (Exception exception) {
                youer$retain(NeoForgeRegistries.ATTACHMENT_TYPES.getKey(type).toString(), raw);
                LOGGER.error("Cannot decode data attachment {}. Preserving its saved value.", key, exception);
            }
        }
    }

    /**
     * Version of the {@link AttachmentHolder} that is suitable for storing in a field.
     * To be used when extending {@link AttachmentHolder} is not possible,
     * for example because the class already has a supertype.
     */
    public static class AsField extends AttachmentHolder {
        private final IAttachmentHolder exposedHolder;

        public AsField(IAttachmentHolder exposedHolder) {
            this.exposedHolder = exposedHolder;
        }

        @Override
        IAttachmentHolder getExposedHolder() {
            return exposedHolder;
        }

        public void deserializeInternal(HolderLookup.Provider provider, CompoundTag tag) {
            deserializeAttachments(provider, tag);
        }

        @Override
        public void syncData(AttachmentType<?> type) {
            exposedHolder.syncData(type);
        }
    }
}
