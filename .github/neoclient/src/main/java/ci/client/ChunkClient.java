package ci.client;

import java.net.InetSocketAddress;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

@Mod(value = "youer_client_probe", dist = Dist.CLIENT)
public final class ChunkClient {
    private static final BlockPos LOG = new BlockPos(-1, -56, -1);
    private static final BlockPos LIT = new BlockPos(0, -56, 0);
    private static final ResourceLocation FIR = ResourceLocation.parse("biomesoplenty:fir_log");
    private static final ResourceLocation BIOME = ResourceLocation.parse("biomesoplenty:scrubland");
    private static final ResourceLocation BOAT = ResourceLocation.parse("biomesoplenty:boat");
    private static final ResourceLocation PINE = ResourceLocation.parse("biomesoplenty:pine_boat");
    private static final boolean CANCELLED = Boolean.parseBoolean(System.getenv("PROBE_CANCEL_MOUNT"));
    private boolean joined;
    private int age;
    private int stable;

    public ChunkClient() {
        NeoForge.EVENT_BUS.addListener(this::login);
        NeoForge.EVENT_BUS.addListener(this::tick);
    }

    private void login(ClientPlayerNetworkEvent.LoggingIn event) {
        var connection = event.getConnection();
        if (joined || connection.isMemoryConnection() || !(connection.getRemoteAddress() instanceof InetSocketAddress address)
                || address.isUnresolved() || !address.getAddress().isLoopbackAddress()
                || address.getPort() != Integer.getInteger("probe.port", -1)
                || !event.getPlayer().connection.getConnectionType().isNeoForge()
                || !NetworkRegistry.hasChannel(connection, null, ResourceLocation.parse("glitchcore:sync_config"))) {
            throw new IllegalStateException("Expected a remote NeoForge session with GlitchCore");
        }
        joined = true;
        System.out.println("NEOCLIENT LOGIN");
    }

    private void tick(ClientTickEvent.Post event) {
        Minecraft client = Minecraft.getInstance();
        if (++age > 2400) {
            System.err.println("NEOCLIENT TIMEOUT " + client.screen);
            client.stop();
            return;
        }
        var world = client.level;
        if (!joined || world == null || client.player == null || !world.hasChunkAt(LOG) || !world.hasChunkAt(LIT)
                || !world.hasChunkAt(LIT.west()) || !world.hasChunkAt(LIT.north())) {
            stable = 0;
            return;
        }
        var block = world.getBlockState(LOG);
        var name = BuiltInRegistries.BLOCK.getKey(block.getBlock());
        var biome = world.getChunkAt(LOG).getNoiseBiome(-1, -14, -1).unwrapKey().orElseThrow().location();
        int light = world.getBrightness(LightLayer.BLOCK, LIT);
        var vehicle = client.player.getVehicle();
        boolean mounted = vehicle instanceof net.minecraft.world.entity.vehicle.Boat boat
                && BOAT.equals(BuiltInRegistries.ENTITY_TYPE.getKey(boat.getType()))
                && PINE.equals(BuiltInRegistries.ITEM.getKey(boat.getDropItem()));
        boolean matches = FIR.equals(name) && block.getValue(RotatedPillarBlock.AXIS) == Direction.Axis.X
                && BIOME.equals(biome) && light == 14 && client.player.distanceToSqr(8.5, -60, 8.5) <= 4
                && (CANCELLED ? vehicle == null : mounted);
        if (age % 200 == 0) System.out.println("NEOCLIENT SAMPLE " + client.player.blockPosition() + " " + block + " " + biome + " " + light + " vehicle=" + vehicle);
        stable = matches ? stable + 1 : 0;
        if (stable == 20) {
            System.out.println("NEOCLIENT SESSION " + client.player.getUUID() + " " + (vehicle == null ? "none" : vehicle.getUUID()));
            System.out.println("NEOCLIENT VERIFIED " + name + " " + biome + " light=" + light);
            client.stop();
        }
    }
}
