// Adapted for Youer on 2026-12-27 from Tuinity/Moonrise @ 2eae1b1f (GPL-3.0). See LICENCE/Moonrise.md.
package ca.spottedleaf.moonrise.mixin.chunk_system;

import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import java.util.function.UnaryOperator;

@Mixin(ChunkPyramid.class)
abstract class ChunkPyramidMixin {

    /**
     * @reason Read neighbouring persisted sections before trusting light edges. EMPTY
     * only reads existing data and never generates the surrounding terrain.
     * @author Spottedleaf
     */
    @Redirect(
            method = "<clinit>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/status/ChunkPyramid$Builder;step(Lnet/minecraft/world/level/chunk/status/ChunkStatus;Ljava/util/function/UnaryOperator;)Lnet/minecraft/world/level/chunk/status/ChunkPyramid$Builder;",
                    ordinal = 21
            )
    )
    private static ChunkPyramid.Builder readPersistedLightNeighbours(final ChunkPyramid.Builder instance,
                                                                  final ChunkStatus chunkStatus, final UnaryOperator<ChunkStep.Builder> unaryOperator) {
        if (chunkStatus != ChunkStatus.LIGHT) {
            throw new RuntimeException("Redirected wrong target");
        }
        if (ChunkPyramid.GENERATION_PYRAMID == null || ChunkPyramid.LOADING_PYRAMID != null) {
            throw new RuntimeException("Redirected wrong target");
        }
        return instance.step(
                chunkStatus,
                (builder -> {
                    return builder.addRequirement(ChunkStatus.EMPTY, 1).setTask(ChunkStatusTasks::light);
                })
        );
    }

}
