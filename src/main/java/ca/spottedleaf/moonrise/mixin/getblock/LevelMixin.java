// Adapted for Youer on 2026-12-28 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.getblock;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Higher priority to apply after Lithium mixin.world.inline_height.WorldMixin
@Mixin(value = Level.class, priority = 1100)
abstract class LevelMixin implements LevelAccessor, AutoCloseable {

    @Unique
    private int moonrise$height;

    @Unique
    private int moonrise$minBuildHeight;

    @Unique
    private int moonrise$maxBuildHeight;

    @Unique
    private int moonrise$minSection;

    @Unique
    private int moonrise$maxSection;

    @Unique
    private int moonrise$sectionsCount;

    /**
     * @reason Init min/max section
     * @author Spottedleaf
     */
    @Inject(
        method = "<init>",
        at = @At(
            value = "RETURN"
        )
    )
    private void init(final CallbackInfo ci) {
        // Vanilla chunks keep their section array for the lifetime of the level.
        // Custom Level subclasses may implement different or dynamic bounds.
        if (((Object)this).getClass() != ServerLevel.class) return;
        final DimensionType dimType = this.dimensionType();
        this.moonrise$height = dimType.height();
        this.moonrise$minBuildHeight = dimType.minY();
        this.moonrise$maxBuildHeight = this.moonrise$minBuildHeight + this.moonrise$height;
        this.moonrise$minSection = this.moonrise$minBuildHeight >> 4;
        this.moonrise$maxSection = ((this.moonrise$maxBuildHeight - 1) >> 4) + 1;
        this.moonrise$sectionsCount = this.moonrise$maxSection - this.moonrise$minSection;
    }

    @Override
    public int getHeight() {
        return this.moonrise$height == 0 ? this.dimensionType().height() : this.moonrise$height;
    }

    @Override
    public int getMinBuildHeight() {
        return this.moonrise$height == 0 ? this.dimensionType().minY() : this.moonrise$minBuildHeight;
    }

    @Override
    public int getMaxBuildHeight() {
        return this.moonrise$height == 0 ? this.getMinBuildHeight() + this.getHeight() : this.moonrise$maxBuildHeight;
    }

    @Override
    public int getMinSection() {
        return this.moonrise$height == 0 ? this.getMinBuildHeight() >> 4 : this.moonrise$minSection;
    }

    @Override
    public int getMaxSection() {
        return this.moonrise$height == 0 ? ((this.getMaxBuildHeight() - 1) >> 4) + 1 : this.moonrise$maxSection;
    }

    @Override
    public boolean isOutsideBuildHeight(final int y) {
        if (this.moonrise$height == 0) return y < this.getMinBuildHeight() || y >= this.getMaxBuildHeight();
        return y < this.moonrise$minBuildHeight || y >= this.moonrise$maxBuildHeight;
    }

    @Override
    public boolean isOutsideBuildHeight(final BlockPos blockPos) {
        return this.isOutsideBuildHeight(blockPos.getY());
    }

    @Override
    public int getSectionIndex(final int blockY) {
        return this.getSectionIndexFromSectionY(blockY >> 4);
    }

    @Override
    public int getSectionIndexFromSectionY(final int sectionY) {
        return sectionY - this.getMinSection();
    }

    @Override
    public int getSectionYFromSectionIndex(final int sectionIdx) {
        return sectionIdx + this.getMinSection();
    }

    @Override
    public int getSectionsCount() {
        return this.moonrise$height == 0 ? this.getMaxSection() - this.getMinSection() : this.moonrise$sectionsCount;
    }
}
