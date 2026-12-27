// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.patches.starlight.util;

import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import com.mojang.logging.LogUtils;
import net.minecraft.nbt.CompoundTag;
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
    public static void saveLightMetadata(final CompoundTag tag, final ChunkAccess chunk,
                                         final long revision, final boolean trusted) {
        if (revision != 0L) tag.putLong(REVISION, revision);
        if (!trusted) return;

        // Only record what the last completed light computation observed.
        // Looking up the live neighbours here would sign stale corner data.
        final long[] seen = chunk.youer$seenLight;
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
        final int minSection = WorldUtil.getMinLightSection(world);
        final int maxSection = WorldUtil.getMaxLightSection(world);

        into.setLightCorrect(false); // mark as unlit in case we fail parsing
        into.youer$lightRevision = tag.getLong(REVISION);
        into.youer$seenLight = null;

        SWMRNibbleArray[] blockNibbles = StarLightEngine.getFilledEmptyLight(world);
        SWMRNibbleArray[] skyNibbles = StarLightEngine.getFilledEmptyLight(world);


        // start copy from the original method
        boolean lit = tag.get("isLightOn") != null && tag.getInt(STARLIGHT_VERSION_TAG) == STARLIGHT_LIGHT_VERSION;
        boolean canReadSky = world.dimensionType().hasSkyLight();
        ChunkStatus status = ChunkStatus.byName(tag.getString("Status"));
        lit &= status != null && status.isOrAfter(ChunkStatus.LIGHT);
        if (tag.contains(REVISION) && !tag.contains(REVISION, 4)) {
            into.youer$changeLightRevision();
            lit = false;
        }
        if (lit && tag.contains(OBSERVED)) {
            final long[] seen = tag.getLongArray(OBSERVED);
            if (seen.length != 8) lit = false;
            else into.youer$seenLight = seen.clone();
        }
        if (lit) {
            ListTag sections = tag.getList("sections", 10);

            for (int i = 0; i < sections.size(); ++i) {
                CompoundTag sectionData = sections.getCompound(i);
                int y = sectionData.getByte("Y");

                if (sectionData.contains("BlockLight", 7)) {
                    // this is where our diff is
                    blockNibbles[y - minSection] = new SWMRNibbleArray(sectionData.getByteArray("BlockLight").clone(), sectionData.getInt(BLOCKLIGHT_STATE_TAG)); // clone for data safety
                } else {
                    blockNibbles[y - minSection] = new SWMRNibbleArray(null, sectionData.getInt(BLOCKLIGHT_STATE_TAG));
                }

                if (canReadSky) {
                    if (sectionData.contains("SkyLight", 7)) {
                        // we store under the same key so mod programs editing nbt
                        // can still read the data, hopefully.
                        // however, for compatibility we store chunks as unlit so vanilla
                        // is forced to re-light them if it encounters our data. It's too much of a burden
                        // to try and maintain compatibility with a broken and inferior skylight management system.
                        skyNibbles[y - minSection] = new SWMRNibbleArray(sectionData.getByteArray("SkyLight").clone(), sectionData.getInt(SKYLIGHT_STATE_TAG)); // clone for data safety
                    } else {
                        skyNibbles[y - minSection] = new SWMRNibbleArray(null, sectionData.getInt(SKYLIGHT_STATE_TAG));
                    }
                }
            }
        }
        // end copy from vanilla

        ((StarlightChunk)into).starlight$setBlockNibbles(blockNibbles);
        ((StarlightChunk)into).starlight$setSkyNibbles(skyNibbles);
        into.setLightCorrect(lit); // now we set lit here, only after we've correctly parsed data
    }

    private SaveUtil() {}
}
