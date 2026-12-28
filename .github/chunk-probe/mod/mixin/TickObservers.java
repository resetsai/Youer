package ci.modprobe.mixin;

import ci.modprobe.TickSnapshotTest;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// These observers ship only in the integration test mod. Trigger the move
// at a real spawn callback without relying on a random successful mob spawn.
@Mixin(NaturalSpawner.class)
abstract class SpawnObserver {
    @Inject(method = "spawnForChunk", at = @At("RETURN"))
    private static void afterSpawn(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                   boolean friendly, boolean hostile, boolean persistent, CallbackInfo ci) {
        TickSnapshotTest.afterSpawn(chunk);
    }
}

@Mixin(ServerLevel.class)
abstract class BlockTickObserver {
    @Inject(method = "tickChunk", at = @At("HEAD"))
    private void beforeBlockTicks(LevelChunk chunk, int speed, CallbackInfo ci) {
        TickSnapshotTest.beforeBlockTicks(chunk);
    }
}
