package ci.mount;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

/** Server-only. No custom registries, channels or access transformers. */
@Mod("mount_probe")
public final class MountProbe {
    private static final ResourceLocation BOAT = ResourceLocation.parse("biomesoplenty:boat");
    private int attempts;

    public MountProbe() {
        NeoForge.EVENT_BUS.addListener(this::joined);
    }

    private void joined(EntityJoinLevelEvent event) {
        var entity = event.getEntity();
        if (event.getLevel().isClientSide() || !entity.getTags().contains("ci_mount")
                || !BOAT.equals(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()))) return;
        // A second restoration must not bypass a mod's veto on the first attempt.
        if (++attempts == 1 && Boolean.getBoolean("probe.cancelMount")) event.setCanceled(true);
        System.out.println("NEOCLIENT MOUNT " + entity.getUUID() + " cancelled=" + event.isCanceled());
    }
}
