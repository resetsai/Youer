// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.starlight.util;

import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import com.mojang.logging.LogUtils;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;

public final class SaveUtil {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final int STARLIGHT_LIGHT_VERSION = 9;

    public static int getLightVersion() {
        return STARLIGHT_LIGHT_VERSION;
    }

    private static final String BLOCKLIGHT_STATE_TAG = "starlight.blocklight_state";
    private static final String SKYLIGHT_STATE_TAG = "starlight.skylight_state";
    private static final String STARLIGHT_VERSION_TAG = "starlight.light_version";

    /** Snapshot each visible layer once, into the section already being serialized. */
    public static void saveLightSection(final CompoundTag section, final SWMRNibbleArray block, final SWMRNibbleArray sky) {
        final SWMRNibbleArray.SaveState blockState = block.getSaveState();
        if (blockState != null) {
            if (blockState.data != null) section.putByteArray("BlockLight", blockState.data);
            section.putInt(BLOCKLIGHT_STATE_TAG, blockState.state);
        }

        final SWMRNibbleArray.SaveState skyState = sky.getSaveState();
        if (skyState != null) {
            if (skyState.data != null) section.putByteArray("SkyLight", skyState.data);
            section.putInt(SKYLIGHT_STATE_TAG, skyState.state);
        }
    }

    private static final String REVISION = "youer.light_revision";
    private static final String OBSERVED = "youer.light_neighbours";

    /** Persist the source version even when the light itself has been discarded. */
    public static void saveLightMetadata(final CompoundTag tag, final long[] seen,
                                         final long revision, final boolean trusted) {
        if (revision != 0L) tag.putLong(REVISION, revision);
        if (!trusted) return;

        // Only record what the last completed light computation observed.
        // Looking up the live neighbours here would sign stale corner data.
        if (seen != null) tag.putLongArray(OBSERVED, seen.clone());
        tag.putBoolean("isLightOn", false);
        tag.putInt(STARLIGHT_VERSION_TAG, STARLIGHT_LIGHT_VERSION);
    }

    public static void loadLightHook(final Level world, final ChunkPos pos, final CompoundTag tag, final ChunkAccess into) {
        try {
            loadLightHookReal(world, pos, tag, into);
        } catch (final Throwable ex) {
            // failing to inject is not fatal so we catch anything here. if it fails, then we simply relight. Not a problem, we get correct
            // lighting in both cases.
            LOGGER.warn("Failed to load light for chunk " + pos + ", light will be recalculated", ex);
        }
    }

    private static void loadLightHookReal(final Level world, final ChunkPos pos, final CompoundTag tag, final ChunkAccess into) {
        if (into == null) {
            return;
        }
        // Called once from ChunkSerializer, before publishing a fresh chunk.
        // Untrusted or corrupt input must leave both current layers untouched.
        into.setLightCorrect(false);
        into.youer$lightRevision = tag.getLong(REVISION);
        into.youer$seenLight = null;
        if (tag.contains(REVISION) && !tag.contains(REVISION, 4)) {
            into.youer$changeLightRevision();
            return;
        }
        if (!tag.contains("isLightOn", Tag.TAG_BYTE)
                || !(tag.get(STARLIGHT_VERSION_TAG) instanceof IntTag version) || version.getAsInt() != STARLIGHT_LIGHT_VERSION
                || !(tag.get("sections") instanceof ListTag sections) || sections.isEmpty()) return;
        final ChunkStatus status = ChunkStatus.byName(tag.getString("Status"));
        if (status == null || !status.isOrAfter(ChunkStatus.LIGHT)) return;
        final long[] seen = tag.contains(OBSERVED) ? tag.getLongArray(OBSERVED) : null;
        if (seen != null && seen.length != 8) return;

        final StarlightChunk target = (StarlightChunk)into;
        final int minSection = WorldUtil.getMinLightSection(world);
        final boolean canReadSky = world.dimensionType().hasSkyLight();
        // Decode into private arrays. A malformed final section must not publish
        // earlier entries or force allocation of a full set of empty layers.
        final int count = WorldUtil.getTotalLightSections(world);
        final SWMRNibbleArray[] block = target.youer$copyForLightLoad(false, count);
        final SWMRNibbleArray[] sky = canReadSky ? target.youer$copyForLightLoad(true, count) : null;
        // Use a single register for ordinary dimensions. Modded dimensions
        // wider than 64 sections still need exact duplicate detection.
        long visited = 0L;
        final java.util.BitSet extra = block.length > 64 ? new java.util.BitSet(block.length - 64) : null;
        for (int i = 0; i < sections.size(); ++i) {
            if (!(sections.get(i) instanceof CompoundTag section) || !(section.get("Y") instanceof ByteTag height)) return;
            final int index = height.getAsByte() - minSection;
            if (index < 0 || index >= block.length) return;
            if (index < 64) {
                final long bit = 1L << index;
                if ((visited & bit) != 0L) return;
                visited |= bit;
            } else {
                if (extra.get(index - 64)) return;
                extra.set(index - 64);
            }
            if (!loadLayer(section, BLOCKLIGHT_STATE_TAG, "BlockLight", block, index)
                    || (canReadSky && !loadLayer(section, SKYLIGHT_STATE_TAG, "SkyLight", sky, index))) return;
        }

        for (int i = 0; i < count; ++i) {
            if (block[i] == null) block[i] = new SWMRNibbleArray(null, true);
            if (canReadSky && sky[i] == null) sky[i] = new SWMRNibbleArray(null, true);
        }
        target.starlight$setBlockNibbles(block);
        if (canReadSky) target.starlight$setSkyNibbles(sky);
        if (seen != null) into.youer$seenLight = seen.clone();
        into.setLightCorrect(true);
    }

    private static boolean loadLayer(final CompoundTag section, final String stateKey, final String dataKey,
                                     final SWMRNibbleArray[] layers, final int index) {
        final Tag state = section.get(stateKey);
        final Tag data = section.get(dataKey);
        if (state == null && data == null) return true;
        if (!(state instanceof IntTag number)) return false;
        final int value = number.getAsInt();
        if (data instanceof ByteArrayTag bytes) {
            if (bytes.size() != 2048) return false;
            layers[index] = new SWMRNibbleArray(bytes.getAsByteArray().clone(), value);
        } else if (data != null) {
            return false;
        } else if (value != 0) {
            layers[index] = new SWMRNibbleArray(null, value);
        }
        return true;
    }

    private SaveUtil() {}
}
