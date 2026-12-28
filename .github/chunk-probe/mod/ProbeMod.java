package ci.modprobe;

import com.mohistmc.youer.chunk.SectionPalettes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import com.mohistmc.youer.chunk.ChunkRelighter;
import com.mojang.serialization.Codec;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.event.entity.living.LivingBreatheEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.level.ChunkDataEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.ChunkTicketLevelUpdatedEvent;
import net.neoforged.neoforge.event.level.block.CreateFluidSourceEvent;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

/** Separate NeoForge mod, loaded alongside (but never linked against) the Bukkit fixture. */
@Mod("youer_probe")
public final class ProbeMod {
    private static final boolean WRITE = "write".equals(System.getProperty("youer.probe.phase"));
    private static final BlockPos POS = new BlockPos(1023, 130, 1030);
    private static final ChunkPos TARGET = new ChunkPos(POS);
    private static final BlockPos LATE = new BlockPos(383, 145, 164);
    private static final ChunkPos LATE_CHUNK = new ChunkPos(LATE);
    private static final ChunkPos REENTRANT = new ChunkPos(-6, 62);
    private static final net.neoforged.neoforge.common.world.chunk.TicketController CONTROLLER =
            new net.neoforged.neoforge.common.world.chunk.TicketController(
                    net.minecraft.resources.ResourceLocation.parse("youer_probe:loading"));
    private boolean controllerReleased;
    private static final BlockPos ISOLATED = new BlockPos(639, 148, 488);
    private static final ChunkPos ISOLATED_CHUNK = new ChunkPos(ISOLATED);
    private static final BlockPos CORNER = new BlockPos(639, 180, 495);
    private static final BlockPos INSET = new BlockPos(626, 180, 483);
    private static final BlockPos OLD_CORNER = new BlockPos(623, 180, 479);
    private int detachStage;
    private int saveStage;
    private CompoundTag retainedTag;
    private boolean shuttingDown;
    private volatile java.util.concurrent.CompletableFuture<?> firstClosingLight, secondClosingLight;
    private int closingCallbacks;
    private int playerLogins, playerTransfers;
    private int clones, respawns, deathDrops;
    private net.minecraft.server.level.ServerPlayer pendingRespawn;
    private static final DeferredRegister<AttachmentType<?>> TYPES =
            DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, "youer_probe");
    static final Supplier<AttachmentType<Integer>> TOKEN = TYPES.register("token",
            () -> AttachmentType.builder(() -> 0).serialize(Codec.INT).build());
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks("youer_probe");
    private static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(net.minecraft.core.registries.Registries.ITEM, "youer_probe");
    private static final Supplier<EquipmentProbe> EQUIPMENT = ITEMS.register("equipment", EquipmentProbe::new);

    private static final class EquipmentProbe extends Item {
        Runnable onLookup;

        EquipmentProbe() { super(new Item.Properties()); }

        @Override public ItemEnchantments getAllEnchantments(ItemStack stack,
                net.minecraft.core.HolderLookup.RegistryLookup<Enchantment> lookup) {
            if (onLookup == null) return ItemEnchantments.EMPTY;
            onLookup.run();
            var effects = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            effects.set(lookup.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.UNBREAKING), 1);
            return effects.toImmutable();
        }
    }

    static final Supplier<AttachmentType<CompoundTag>> MUTABLE = TYPES.register("mutable", () ->
            AttachmentType.builder(() -> new CompoundTag()).serialize(
                    new net.neoforged.neoforge.attachment.IAttachmentSerializer<CompoundTag, CompoundTag>() {
                        public CompoundTag read(net.neoforged.neoforge.attachment.IAttachmentHolder owner, CompoundTag tag,
                                net.minecraft.core.HolderLookup.Provider provider) {
                            if (tag.getBoolean("reject") || (WRITE && tag.getBoolean("nextBoot"))) {
                                tag.remove("payload");
                                throw new IllegalStateException("injected fixture attachment decoder");
                            }
                            if (tag.getBoolean("null")) return null;
                            if (WRITE && tag.getBoolean("editOnRead") && owner instanceof LevelChunk chunk) {
                                if (chunk.getPos().x == 132) {
                                    chunk.setData(TOKEN, 481);
                                } else {
                                    chunk.persistentDataContainer.set(COLD_KEY, org.bukkit.persistence.PersistentDataType.INTEGER, 573);
                                }
                            }
                            return tag;
                        }
                        public CompoundTag write(CompoundTag value, net.minecraft.core.HolderLookup.Provider provider) {
                            if (value.getBoolean("throw")) throw new IllegalStateException("injected fixture failure");
                            if (value.getBoolean("omit")) return null;
                            return value;
                        }
                    }).build());
    private ChunkDataEvent.Save keptEvent;
    private CompoundTag keptData;
    private int snapshotMode;
    private static final Supplier<Block> LAMP = BLOCKS.register("lamp", () ->
            new Block(BlockBehaviour.Properties.of().noOcclusion()) {
                @Override public boolean hasDynamicLightEmission(BlockState state) {
                    return true;
                }
                @Override public int getLightEmission(BlockState state, BlockGetter world, BlockPos pos) {
                    var manager = world.getAuxLightManager(pos);
                    return manager == null ? 0 : manager.getLightAt(pos);
                }
            });
    private static final DeferredRegister<Fluid> FLUIDS =
            DeferredRegister.create(net.minecraft.core.registries.Registries.FLUID, "youer_probe");
    private static final Supplier<WideSource> WIDE = FLUIDS.register("wide", WideSource::new);
    private static final Supplier<Block> VALVE = BLOCKS.register("valve", () ->
            new Block(BlockBehaviour.Properties.of().dynamicShape().noOcclusion()) {
                @Override public FluidState getFluidState(BlockState state) {
                    return WIDE.get().defaultFluidState();
                }

                @Override public VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
                    return level.getBlockState(pos.below()).isAir() ? Shapes.empty() : Shapes.block();
                }
            });

    private static final class WideSource extends WaterFluid.Source {
        int calls;
        int choice;
        @Override protected boolean isRandomlyTicking() { return true; }
        @Override protected void randomTick(Level level, BlockPos pos, FluidState state, net.minecraft.util.RandomSource random) {
            if (recordedTicks != null) recordedTicks.add(pos);
        }
        @Override public Fluid getSource() {
            if (choice == 1) return net.minecraft.world.level.material.Fluids.LAVA;
            if (choice == 2) return this;
            return super.getSource();
        }

        @Override public Fluid getFlowing() {
            return choice == 1 ? net.minecraft.world.level.material.Fluids.FLOWING_LAVA : super.getFlowing();
        }

        Runnable onCheck;

        @Override public net.neoforged.neoforge.fluids.FluidType getFluidType() {
            return net.neoforged.neoforge.common.NeoForgeMod.WATER_TYPE.value();
        }

        @Override public boolean isSame(Fluid other) { return other == this || super.isSame(other); }
        @Override public int getSlopeFindDistance(net.minecraft.world.level.LevelReader world) { return 9; }

        @Override public boolean canConvertToSource(FluidState state, Level level, BlockPos pos) {
            ++calls;
            if (onCheck != null) {
                var action = onCheck;
                onCheck = null;
                action.run();
            }
            return true;
        }

        void check(Level level, BlockPos center, boolean expected, int count) {
            calls = 0;
            boolean source = getNewLiquid(level, center, level.getBlockState(center)).isSource();
            if (source != expected || calls != count) throw new AssertionError("Valve source=" + source + " calls=" + calls);
        }

        void visit(Level level, BlockPos center) {
            getNewLiquid(level, center, level.getBlockState(center));
        }

        void checkSpread(Level level, BlockPos center) {
            if (getSpread(level, center, level.getBlockState(center)).size() != 4) {
                throw new AssertionError("Wide custom flow lost a direction");
            }
        }
    }

    private static Runnable onRandomTick;
    private static java.util.List<BlockPos> recordedTicks;
    private static final Supplier<Block> TICKER = BLOCKS.register("ticker", () ->
            new Block(BlockBehaviour.Properties.of().randomTicks()) {
                @Override public FluidState getFluidState(BlockState state) { return WIDE.get().defaultFluidState(); }
                @Override public void randomTick(BlockState state, ServerLevel level, BlockPos pos, net.minecraft.util.RandomSource random) {
                    if (recordedTicks != null) recordedTicks.add(pos);
                    var action = onRandomTick;
                    onRandomTick = null;
                    if (action != null) action.run();
                }
            });
    private int stage;
    private int forceTick;
    private long inhabited;
    private boolean ticketSeen;
    private static final ChunkPos FAULT_POS = new ChunkPos(-81, 85);
    private boolean faultInjected;

    public ProbeMod(IEventBus modBus) {
        TYPES.register(modBus);
        FLUIDS.register(modBus);
        ITEMS.register(modBus);
        ModProperties.register(BLOCKS);
        MachineTest.register(modBus, BLOCKS);
        BLOCKS.register(modBus);
        modBus.addListener((net.neoforged.neoforge.common.world.chunk.RegisterTicketControllersEvent event) ->
                event.register(CONTROLLER));
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(this::spawners);
        bus.addListener(this::loaded);
        bus.addListener(this::unloaded);
        bus.addListener(this::read);
        bus.addListener(this::save);
        bus.addListener(this::ticket);
        bus.addListener((net.neoforged.neoforge.event.entity.EntityTeleportEvent.TeleportCommand event) -> {
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                    || !player.getGameProfile().getName().equals("WarpCI")) return;
            if (event.getTargetX() == 812.5) {
                event.setCanceled(true);
                mark("COMMAND_DENY");
            } else if (event.getTargetX() == 813.5) {
                event.setTargetX(814.5);
                mark("COMMAND_EDIT");
            }
        });
        bus.addListener((net.neoforged.neoforge.event.entity.EntityTravelToDimensionEvent event) -> {
            if (event.getDimension().equals(Level.OVERWORLD) && event.getEntity().getTags().contains("probe-deny-travel")) {
                event.setCanceled(true);
                mark("DENY_TRAVEL");
            }
        });
        bus.addListener((net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent event) -> {
            if (event.getEntity().getRemovalReason() == net.minecraft.world.entity.Entity.RemovalReason.CHANGED_DIMENSION
                    && event.getEntity().getTags().contains("probe-fail-leave")) {
                mark("LEAVE");
                throw new IllegalStateException("injected fixture leave failure");
            }
        });
        bus.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerChangedDimensionEvent event) -> {
            if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player
                    && player.getGameProfile().getName().equals("RoundCI") && event.getTo().equals(Level.OVERWORLD)) {
                var loader = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)
                        player.serverLevel()).moonrise$getPlayerChunkLoader();
                // Advance the returned loader before the first Bukkit send event unwinds.
                // Allow the normal per-player rate limiter to refill between attempts.
                // The default 100 loads/s must admit the 3x3 neighbourhood
                // (including earlier equal-distance entries), not only the center.
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
                while (!loader.isChunkSent(player, 8, 8) && System.nanoTime() < until) {
                    java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
                    loader.tick();
                }
                if (!loader.isChunkSent(player, 8, 8)) mark("FAIL missing nested delivery "
                        + player.serverLevel().players().contains(player) + "/" + player.getBukkitEntity().getSentChunkKeys().size());
            }
            if (event.getEntity().getGameProfile().getName().equals("WarpCI")) {
                mark(playerTransfers == 2 && event.getFrom().equals(Level.OVERWORLD)
                        && event.getTo().equals(event.getEntity().level().dimension()) ? "PLAYER_CHANGED" : "FAIL player change dimension");
            }
        });
        bus.addListener((net.neoforged.neoforge.event.entity.living.LivingDropsEvent event) -> {
            if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer saved
                    && saved.getGameProfile().getName().equals("PersistCI")) {
                if (!event.getDrops().isEmpty()) {
                    var item = event.getDrops().iterator().next().getItem();
                    mark(event.getDrops().size() == 1 && item.is(net.minecraft.world.item.Items.COPPER_INGOT)
                            && item.getCount() == 7 ? "KEEP_OVERFLOW" : "FAIL excess retained items " + event.getDrops());
                    event.setCanceled(true);
                }
                return;
            }
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                    || !player.getGameProfile().getName().equals("RespawnCI")) return;
            if (++deathDrops <= 2) {
                if (event.getDrops().size() != 1) {
                    mark("FAIL death items " + deathDrops + " " + event.getDrops());
                    return;
                }
                var item = event.getDrops().iterator().next().getItem();
                if (!item.is(net.minecraft.world.item.Items.GOLD_INGOT) || item.getCount() != 3) mark("FAIL death drop " + item);
                if (deathDrops == 1) item.grow(1);
                else event.setCanceled(true);
            } else if (!event.getDrops().isEmpty()) mark("FAIL unwanted loot " + event.getDrops());
            mark("DROPS");
        });
        bus.addListener((net.neoforged.neoforge.event.entity.living.LivingExperienceDropEvent event) -> {
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                    || !player.getGameProfile().getName().equals("RespawnCI")) return;
            mark(event.getOriginalExperience() == 5 && deathDrops == 1 ? "DROP_XP" : "FAIL death reward " + event.getOriginalExperience());
            event.setDroppedExperience(7);
        });
        bus.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.Clone event) -> {
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                    || !player.getGameProfile().getName().equals("RespawnCI")) return;
            var api = player.getBukkitEntity();
            if (api.getViewDistance() != 4 || api.getSimulationDistance() != 2 || api.getSendViewDistance() != 2
                    || !api.getSentChunks().isEmpty() || !api.getSentChunkKeys().isEmpty()) {
                throw new AssertionError("Wrong view while cloning player " + player.getGameProfile());
            }
            pendingRespawn = player;
            ++clones;
            mark(event.isWasDeath() && event.getOriginal() != player && player.connection.player == player
                    && player.connection.getCraftPlayer() == player.getBukkitEntity()
                    && player.getBukkitEntity().getHandle() == player && !player.joining
                    && player.getServer().getPlayerList().getPlayer(player.getUUID()) == player
                    ? "CLONE" : "FAIL respawn clone " + clones);
        });
        bus.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerRespawnEvent event) -> {
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                    || !player.getGameProfile().getName().equals("RespawnCI")) return;
            ++respawns;
            mark(!event.isEndConquered() && clones == respawns && respawns <= 2 && player == pendingRespawn
                    && player.connection.player == player && player.getServer().getPlayerList().getPlayer(player.getUUID()) == player
                    && player.serverLevel().youer$hasPlayer(player) ? "RESPAWN" : "FAIL invalid respawn " + respawns);
            pendingRespawn = null;
        });
        bus.addListener((net.neoforged.neoforge.event.entity.EntityJoinLevelEvent event) -> {
            var owner = event.getEntity();
            if (WRITE && owner instanceof net.minecraft.server.level.ServerPlayer player) sendDependencies.join(player);
            if (!WRITE && event.getLevel() instanceof ServerLevel level
                    && (owner.getUUID().getMostSignificantBits() == 0x2BBCC787EEB045E9L || owner.getTags().contains("cold-probe"))) {
                var pos = owner.chunkPosition();
                var holder = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                        .moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(pos.x, pos.z);
                if (level.youer$activatingChunks == 0 || holder.save(false) != null) {
                    throw new AssertionError("Partial save during join " + pos);
                }
                if (cold(pos)) pendingActivations.add(pos);
                else mark("DEFER_ENTITY_SAVE");
            }
            if (owner == pendingRespawn && clones == 3) {
                pendingRespawn = null;
                event.setCanceled(true);
                mark("RESPAWN_DENY");
            }
            if (owner instanceof net.minecraft.server.level.ServerPlayer player && player.getGameProfile().getName().equals("WarpCI")
                    && event.getLevel().dimension().equals(Level.OVERWORLD)) {
                if (++playerLogins == 1) {
                    event.setCanceled(true);
                    mark("LOGIN_DENY");
                } else mark(playerLogins == 2 ? "LOGIN_ALLOW" : "FAIL duplicate login");
            }
            if (owner instanceof net.minecraft.server.level.ServerPlayer player && player.getGameProfile().getName().equals("WarpCI")
                    && !event.getLevel().dimension().equals(Level.OVERWORLD)) {
                if (player.serverLevel() != probedLevel || probedLevel.getEntity(player.getUUID()) != player) {
                    mark("FAIL source lost before player veto");
                }
                if (++playerTransfers == 1) {
                    event.setCanceled(true);
                    mark("PLAYER_DENY");
                } else mark(playerTransfers == 2 ? "PLAYER_ALLOW" : "FAIL duplicate Join");
            }
            boolean moving = owner.getTags().contains("probe-world-move");
            if (moving || owner.getTags().contains("probe-world-stay")) {
                int token = moving ? 81 : 82;
                if (WRITE && !event.getLevel().dimension().equals(Level.OVERWORLD) && !event.loadedFromDisk()) {
                    owner.setData(TOKEN, token);
                } else if (!Integer.valueOf(token).equals(owner.getExistingDataOrNull(TOKEN))) mark("FAIL transfer attachment");
                if (!moving && event.getLevel().dimension().equals(Level.OVERWORLD)) {
                    mark("REJECT_PERSISTED");
                    event.setCanceled(true);
                }
            }
            if (event.getLevel() instanceof ServerLevel level && level.dimension().equals(Level.OVERWORLD)
                    && event.getEntity().removeTag("probe-join-twice")) {
                mark(level.addFreshEntity(event.getEntity()) ? "FAIL recursive entity add" : "REJOIN");
                event.setCanceled(true);
            }
            if (event.getLevel() instanceof ServerLevel level && level.dimension().equals(Level.OVERWORLD)
                    && event.getEntity().getTags().contains("probe-deny-join")) {
                event.setCanceled(true);
                mark("DENY_JOIN");
            }
            if (event.getLevel() instanceof ServerLevel level && level.dimension().equals(Level.OVERWORLD)
                    && event.getEntity().getTags().contains("probe-discard-join")) {
                event.getEntity().discard();
                mark("DISCARD_JOIN");
            }
        });
        bus.addListener(this::tick);
        bus.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.StartTracking event) -> {
            if (event.getTarget().getTags().contains("probe-abandon-pair")) mark("FAIL unpublished pairing event");
            if (!event.getTarget().getTags().contains("probe-tracker-switch")) return;
            var player = (net.minecraft.server.level.ServerPlayer)event.getEntity();
            if (!tracking.add(player.getUUID()) || ++trackingStarts > 6) mark("FAIL duplicate initial pairing");
            if (trackingStarts % 3 == 1) {
                var invalid = new net.minecraft.world.entity.decoration.ArmorStand(probedLevel, 139.25, -60.0, 138.5) {
                    @Override public void sendPairingData(net.minecraft.server.level.ServerPlayer viewer,
                            java.util.function.Consumer<net.minecraft.network.protocol.common.custom.CustomPacketPayload> output) {
                        if (isRemoved()) throw new AssertionError("Replayed discarded pairing");
                        discard();
                        mark("ABANDON_PAIR");
                    }
                };
                invalid.addTag("probe-abandon-pair");
                invalid.setNoGravity(true);
                if (!probedLevel.addFreshEntity(invalid)) throw new AssertionError("Could not register pairing probe");
                var discarded = new net.minecraft.world.entity.decoration.ArmorStand(probedLevel, 139.75, -60.0, 138.5) {
                    @Override public void startSeenByPlayer(net.minecraft.server.level.ServerPlayer viewer) {
                        discard();
                        mark("DISCARD_ON_START");
                    }
                };
                discarded.addTag("probe-abandon-pair");
                discarded.setNoGravity(true);
                if (!probedLevel.addFreshEntity(discarded)) throw new AssertionError("Could not register discard probe");
                var stale = new net.minecraft.world.entity.decoration.ArmorStand(probedLevel, 140.25, -60.0, 138.5) {
                    boolean ready;
                    @Override public void sendPairingData(net.minecraft.server.level.ServerPlayer viewer,
                            java.util.function.Consumer<net.minecraft.network.protocol.common.custom.CustomPacketPayload> output) {
                        ready = true;
                    }
                    @Override public boolean broadcastToPlayer(net.minecraft.server.level.ServerPlayer viewer) {
                        if (ready) {
                            discard();
                            mark("DISCARD_BEFORE_SEND");
                        }
                        return true;
                    }
                };
                stale.addTag("probe-abandon-pair");
                stale.setNoGravity(true);
                if (!probedLevel.addFreshEntity(stale)) throw new AssertionError("Could not register broadcast probe");
                checkPairingRange();
                inStart = true;
                try {
                    if (!moveObserver(player)) mark("FAIL tracker transfer");
                } finally {
                    inStart = false;
                }
            }
        });
        bus.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.StopTracking event) -> {
            if (event.getTarget().getTags().contains("probe-abandon-pair")) mark("FAIL unpublished pairing event");
            if (!event.getTarget().getTags().contains("probe-tracker-switch")) return;
            if (inStart) mark("FAIL StopTracking interrupted StartTracking");
            if (!tracking.remove(event.getEntity().getUUID())) mark("FAIL unmatched unpairing");
            if (++trackingStops % 3 == 0 && trackingStarts == trackingStops && tracking.isEmpty()) mark("TRACKER_TRANSFER");
        });
        bus.addListener((net.neoforged.neoforge.event.level.ChunkWatchEvent.Watch event) -> watch(event));
        bus.addListener((net.neoforged.neoforge.event.level.ChunkWatchEvent.Sent event) -> watch(event));
        bus.addListener((net.neoforged.neoforge.event.level.ChunkWatchEvent.UnWatch event) -> watch(event));
        if (!WRITE && Boolean.getBoolean("youer.probe.releases")) {
            bus.addListener((net.neoforged.neoforge.event.server.ServerStartedEvent event) -> ClosingWaits.install(ProbeMod::mark));
        }
        bus.addListener(this::stopping);
        bus.addListener(this::stopped);
        mark("INIT");
    }

    private static void mark(String message) {
        System.out.println("CHUNK_PROBE MOD " + message);
    }

    private static boolean target(ChunkEvent event) {
        return event.getChunk() instanceof LevelChunk
                && event.getChunk().getPos().equals(TARGET)
                && event.getLevel() instanceof ServerLevel level
                && level.dimension().equals(Level.OVERWORLD);
    }

    private void spawners(net.neoforged.neoforge.event.level.ModifyCustomSpawnersEvent event) {
        if (event.getLevel().dimension().equals(Level.OVERWORLD)) {
            event.getLevel().getChunkSource().getLoadedChunksCount();
            mark("EARLY");
        }
    }

    private void loaded(ChunkEvent.Load event) {
        if (WRITE && coldStage == 0 && probedLevel != null && event.getLevel() == probedLevel
                && event.getChunk() instanceof LevelChunk chunk && chunk.getPos().x == 180 && chunk.getPos().z == COLD_Z) {
            var lamp = coldLamp(180);
            probedLevel.setBlockAndUpdate(lamp, LAMP.get().defaultBlockState());
            chunk.getAuxLightManager(chunk.getPos()).setLightAt(lamp, 11);
            if (!chunk.isLightCorrect()) throw new AssertionError("Load event owner considered detached");
            mark("LIGHT_ATTACH");
        }
        if (event.getChunk().getPos().equals(REENTRANT) && event.getLevel() instanceof ServerLevel level
                && level.dimension().equals(Level.OVERWORLD)) {
            controllerReleased = CONTROLLER.forceChunk(level, POS, REENTRANT.x, REENTRANT.z, false, true);
        }
        if (!target(event)) return;
        if (!((ServerLevel)event.getLevel()).getServer().isSameThread()) mark("FAIL load thread");
        mark("LOAD");
        if (!WRITE && !Integer.valueOf(73).equals(event.getChunk().getExistingDataOrNull(TOKEN))) {
            mark("FAIL attachment not restored");
        }
    }

    private void unloaded(ChunkEvent.Unload event) {
        if (detachStage == 1 && !shuttingDown && event.getLevel() == probedLevel
                && event.getChunk() instanceof LevelChunk chunk && chunk.getPos().equals(ISOLATED_CHUNK)) {
            chunk.getAuxLightManager(ISOLATED_CHUNK).removeLightAt(ISOLATED);
            if (WRITE) chunk.getAuxLightManager(ISOLATED_CHUNK).removeLightAt(INSET);
            chunk.getAuxLightManager(ISOLATED_CHUNK).setLightAt(CORNER, 11);
            if (chunk.isLightCorrect()) mark("FAIL detached light remained trusted");
            detachStage = 2;
        }
        if (shuttingDown && WRITE && event.getLevel() == probedLevel && event.getChunk() instanceof LevelChunk chunk
                && chunk.getPos().equals(LATE_CHUNK)) {
            checkClosingLoads(probedLevel, chunk);
            // Light workers have halted. This deliberately creates one last cross-border update.
            if (probedLevel.getBrightness(LightLayer.BLOCK, LATE.east()) != 10) mark("FAIL missing shutdown light");
            chunk.getAuxLightManager(LATE_CHUNK).removeLightAt(LATE);
            var engine = probedLevel.getChunkSource().getLightEngine();
            expectFailure(engine.waitForPendingTasks(LATE_CHUNK.x, LATE_CHUNK.z),
                    java.util.concurrent.RejectedExecutionException.class);
            if (chunk.isLightCorrect() || engine.hasLightWork()) mark("FAIL work admitted after light shutdown");
            mark("UNLIT");
            // The following read boot verifies that saving and the I/O drain still complete.
            throw new IllegalStateException("injected fixture unload failure");
        }
        if (!target(event)) return;
        if (!((ServerLevel)event.getLevel()).getServer().isSameThread()) mark("FAIL unload thread");
        mark("UNLOAD");
    }

    private static void checkClosingLoads(ServerLevel level, LevelChunk present) {
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        var manager = scheduler.chunkHolderManager;
        int x = 31521, z = -31602;
        for (Runnable request : new Runnable[]{
                () -> level.getChunk(x, z),
                () -> scheduler.syncLoadNonFull(x, z, ChunkStatus.EMPTY),
                () -> manager.getOrCreateEntityChunk(x, z, false),
                () -> manager.loadPoiChunk(x, z)}) {
            try {
                request.run();
                throw new AssertionError("Cold load accepted during shutdown");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().startsWith("Chunk loading closed")) throw expected;
            }
        }
        expectFailure(level.getChunkSource().getChunkFuture(x, z, ChunkStatus.FULL, true),
                java.util.concurrent.RejectedExecutionException.class);
        if (manager.getChunkHolder(x, z) != null || level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z) != present) {
            throw new AssertionError("Closing requests changed chunk ownership");
        }
        mark("CLOSED_LOADS");
    }

    private static final int COLD_Z = 222;
    private static final org.bukkit.NamespacedKey COLD_KEY = new org.bukkit.NamespacedKey("youer_probe", "cold");
    private int coldStage;
    private final java.util.Set<ChunkPos> pendingActivations = new java.util.HashSet<>();

    private static boolean cold(ChunkPos pos) {
        return pos.z == COLD_Z && (pos.x == 180 || pos.x == 204 || pos.x == 228);
    }

    private static BlockPos coldLamp(int x) {
        return new BlockPos((x << 4) + 15, 128, (COLD_Z << 4) + 7);
    }

    private static BlockPos barrel(int x, int id) {
        return coldLamp(x).west(7 + 2 * id);
    }

    private static void editRawMachines(LevelChunk chunk, CompoundTag data, boolean promoting) {
        int x = chunk.getPos().x;
        if (x == 228) return;
        var entries = data.getList("block_entities", 10);
        CompoundTag replacement = null;
        for (int i = 0; i < entries.size(); ++i) {
            var entry = entries.getCompound(i);
            if (entry.getInt("x") == barrel(x, 0).getX()) replacement = entry.copy();
        }
        if (replacement == null) throw new AssertionError("Missing deferred barrel at " + x);
        var item = replacement.getList("Items", 10).getCompound(0);
        if (item.getInt("count") != (promoting ? 41 : 5)) throw new AssertionError("Stale barrel " + item);
        item.putInt("count", promoting ? 43 : 41);
        chunk.setBlockEntityNbt(replacement);
        chunk.removeBlockEntity(barrel(x, promoting ? 2 : 1));
    }

    private void coldFixtures(ServerLevel level) {
        for (int x = 108; x <= 156; x += 24) {
            var chunk = level.getChunk(x, COLD_Z);
            if (WRITE) {
                if (x != 108) {
                    var editor = new CompoundTag();
                    editor.putBoolean("editOnRead", true);
                    chunk.setData(MUTABLE, editor);
                }
            } else if (x == 108 ? chunk.getInhabitedTime() != 7361L
                    : x == 132 ? !Integer.valueOf(481).equals(chunk.getExistingDataOrNull(TOKEN))
                    : !Integer.valueOf(573).equals(chunk.persistentDataContainer.get(COLD_KEY, org.bukkit.persistence.PersistentDataType.INTEGER))) {
                throw new AssertionError("Cold metadata lost after restart " + x);
            }
        }
        if (!WRITE) mark("COLD_METADATA_RESTORED");
        for (int x = 180; x <= 228; x += 24) {
            var lamp = coldLamp(x);
            var pos = new ChunkPos(lamp);
            var box = lamp.west(4);
            var chunk = level.getChunk(x, COLD_Z);
            if (WRITE) {
                level.setBlockAndUpdate(box, net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState());
                var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity)level.getBlockEntity(box);
                chest.setItem(7, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.EMERALD, 17));
                chest.setChanged();
                if (x != 228) for (int i = 0; i < 3; ++i) {
                    var p = barrel(x, i);
                    level.setBlockAndUpdate(p, net.minecraft.world.level.block.Blocks.BARREL.defaultBlockState());
                    var inv = (net.minecraft.world.level.block.entity.BarrelBlockEntity)level.getBlockEntity(p);
                    inv.setItem(3, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 5 + i));
                    inv.setChanged();
                }
                if (x != 180) {
                    level.setBlockAndUpdate(lamp, LAMP.get().defaultBlockState());
                    chunk.getAuxLightManager(pos).setLightAt(lamp, 11);
                } else {
                    level.getChunk(x + 1, COLD_Z);
                    level.getChunkSource().getLightEngine().waitForPendingTasks(x, COLD_Z)
                            .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
                    if (level.getBrightness(LightLayer.BLOCK, lamp) != 11
                            || level.getBrightness(LightLayer.BLOCK, lamp.east()) != 10) {
                        throw new AssertionError("Missing propagation from load event");
                    }
                }
                chunk.setData(TOKEN, 91);
            } else {
                var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity)level.getBlockEntity(box);
                boolean clean = x == 228;
                Integer pdc = chunk.persistentDataContainer.get(COLD_KEY, org.bukkit.persistence.PersistentDataType.INTEGER);
                if (chest == null || !chest.getItem(7).is(net.minecraft.world.item.Items.EMERALD)
                        || chest.getItem(7).getCount() != 17 || chunk.getAuxLightManager(pos).getLightAt(lamp) != (clean ? 11 : 0)
                        || !Integer.valueOf(clean ? 91 : 92).equals(chunk.getExistingDataOrNull(TOKEN))
                        || !(clean ? pdc == null : Integer.valueOf(x).equals(pdc))) {
                    throw new AssertionError("Cold contents on restart " + x);
                }
                if (!clean) {
                    var inv = (net.minecraft.world.level.block.entity.BarrelBlockEntity)level.getBlockEntity(barrel(x, 0));
                    if (inv == null || inv.getItem(3).getCount() != 43 || chunk.getBlockEntity(barrel(x, 1)) != null
                            || chunk.getBlockEntity(barrel(x, 2)) != null) {
                        throw new AssertionError("Cold replacement or removal overwritten at FULL " + x);
                    }
                }
                if (pendingActivations.contains(pos)) throw new AssertionError("Deferred save not resumed " + pos);
                var actor = level.getEntity(new java.util.UUID(0x2BBCC787EEB045E9L, x));
                if (!(actor instanceof net.minecraft.world.entity.decoration.ArmorStand)) {
                    throw new AssertionError("Missing legacy entity " + x);
                }
                if (x == 180) actor.discard();
                else actor.addTag("migrated-" + x);
                level.getChunk(x + 1, COLD_Z);
                if (level.getBrightness(LightLayer.BLOCK, lamp.east()) != (clean ? 10 : 0)) {
                    throw new AssertionError("Cold light on restart " + x);
                }
            }
        }
        if (WRITE) coldStage = 1;
        else mark("COLD_RESTART");
    }

    private void coldReload(ServerLevel level) {
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        var manager = scheduler.chunkHolderManager;
        for (int x = 108; x <= 228; x += 24) {
            if (manager.getChunkHolder(x, COLD_Z) != null) return;
        }
        coldStage = 2;
        for (int x = 108; x <= 156; x += 24) {
            var view = scheduler.syncLoadNonFull(x, COLD_Z, ChunkStatus.EMPTY);
            var holder = manager.getChunkHolder(x, COLD_Z);
            var chunk = ((net.minecraft.world.level.chunk.ImposterProtoChunk)view).getWrapped();
            if (x == 108) {
                var api = chunk.youer$getBukkitChunk();
                api.setInhabitedTime(api.getInhabitedTime());
                if (chunk.isUnsaved()) throw new AssertionError("No-op inhabited time dirtied chunk");
                api.setInhabitedTime(7361L);
            }
            if (!chunk.isUnsaved() || holder.isFullChunkReady() || (x != 108
                    && holder.getLastChunkCompletion().genStatus() != ChunkStatus.EMPTY)) {
                throw new AssertionError("Missed cold metadata edit " + x + " " + holder.getLastChunkCompletion());
            }
            // Let the PDC-only change save naturally on unload.
            if (x != 156) {
                var saved = holder.save(false);
                if (saved == null || !saved.savedChunk()) throw new AssertionError("Skipped cold metadata " + x);
            }
        }
        mark("COLD_METADATA");
        for (int x = 180; x <= 228; x += 24) {
            // LIGHT and FULL share a ticket level. INITIALIZE_LIGHT is
            // the last level that cannot itself request a FULL promotion.
            var status = x == 204 ? ChunkStatus.INITIALIZE_LIGHT : ChunkStatus.EMPTY;
            var view = scheduler.syncLoadNonFull(x, COLD_Z, status);
            var holder = manager.getChunkHolder(x, COLD_Z);
            if (!(view instanceof net.minecraft.world.level.chunk.ImposterProtoChunk proxy)
                    || holder.getLastChunkCompletion().genStatus() != status || holder.isFullChunkReady()
                    || !proxy.getWrapped().blockEntities.isEmpty() || proxy.getWrapped().isUnsaved() != (x != 228)) {
                throw new AssertionError("Unexpected cold state " + x + " " + holder.getLastChunkCompletion());
            }
            if (x != 204) {
                var saved = holder.save(false);
                if ((saved != null && saved.savedChunk()) != (x == 180)) throw new AssertionError("Wrong dirty state " + x);
            }
        }
        mark("COLD_PARTIAL");
    }

    private void deferredQuery(LevelChunk chunk) {
        final int x = chunk.getPos().x;
        var mode = LevelChunk.EntityCreationType.IMMEDIATE;
        boolean dirty = chunk.isUnsaved();
        if (chunk.getBlockEntity(coldLamp(x).west(4), mode) != null || dirty != chunk.isUnsaved() || !chunk.blockEntities.isEmpty()) {
            throw new AssertionError("Immediate lookup replaced a deferred chest " + x);
        }
    }

    private void coldRead(LevelChunk chunk) {
        int x = chunk.getPos().x;
        var pos = coldLamp(x);
        if (!Integer.valueOf(91).equals(chunk.getExistingDataOrNull(TOKEN))
                || chunk.getAuxLightManager(chunk.getPos()).getLightAt(pos) != 11 || !chunk.blockEntities.isEmpty()) {
            throw new AssertionError("Cold fixture did not load " + x);
        }
        if (x == 228) return;
        chunk.setData(TOKEN, 92);
        var source = new org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer(
                new org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry());
        source.set(COLD_KEY, org.bukkit.persistence.PersistentDataType.INTEGER, x);
        var target = chunk.persistentDataContainer;
        if (target.dirty()) throw new AssertionError("Cold PDC was dirty before copy");
        source.copyTo(target, x == 180);
        if (!target.dirty()) throw new AssertionError("PDC copy did not flag the chunk");
        var nested = new CompoundTag();
        nested.putInt("value", 7);
        source.put("youer_probe:nested", nested);
        source.copyTo(target, true);
        nested.putInt("value", 9);
        if (((CompoundTag)target.getRaw().get("youer_probe:nested")).getInt("value") != 7) {
            throw new AssertionError("PDC copy aliased a nested key");
        }
        chunk.getAuxLightManager(chunk.getPos()).removeLightAt(pos);
        mark("COLD_EDIT");
    }

    private void coldSave(ChunkDataEvent.Save event) {
        int x = event.getChunk().getPos().x;
        var nbt = event.getData();
        if (coldStage == 1) {
            // Old FULL saves can still carry legacy entities in the terrain payload.
            var lamp = coldLamp(x);
            var legacy = new net.minecraft.world.entity.decoration.ArmorStand(probedLevel,
                    lamp.getX() - 3.5, 130.0, lamp.getZ() + 0.5);
            legacy.setNoGravity(true);
            legacy.setUUID(new java.util.UUID(0x2BBCC787EEB045E9L, x));
            var data = new CompoundTag();
            if (!legacy.save(data)) throw new AssertionError("Legacy entity NBT");
            var list = new net.minecraft.nbt.ListTag();
            list.add(data);
            nbt.put("entities", list);
            var blocks = nbt.getList("block_entities", 10);
            for (int i = 0; i < blocks.size(); ++i) {
                var block = blocks.getCompound(i);
                if (block.getString("id").equals("minecraft:barrel")) block.putBoolean("keepPacked", x == 180);
            }
            // Pending tick lists are serialized before normal level activation, without advancing their clock.
            for (String id : new String[] {"minecraft:stone", "minecraft:water"}) {
                var tag = new CompoundTag();
                tag.putString("i", id);
                tag.putInt("x", lamp.getX() - 13);
                tag.putInt("z", lamp.getZ());
                tag.putInt("y", 127);
                tag.putInt("t", 617);
                tag.putInt("p", -2);
                var ticks = new net.minecraft.nbt.ListTag();
                ticks.add(tag);
                nbt.put(id.endsWith("water") ? "fluid_ticks" : "block_ticks", ticks);
            }
        } else if (coldStage == 2) {
            if (!(event.getChunk() instanceof LevelChunk chunk) || x == 228 || !chunk.blockEntities.isEmpty()
                    || nbt.getList("entities", 10).size() != 1 || nbt.getList("block_entities", 10).size() != 3
                    || nbt.getCompound("neoforge:attachments").getInt("youer_probe:token") != 92
                    || nbt.getCompound("ChunkBukkitValues").getInt("youer_probe:cold") != x) {
                throw new AssertionError("Incorrect cold save " + x);
            }
            mark("COLD_SAVE");
        }
    }

    private boolean migrated;
    private void read(ChunkDataEvent.Load event) {
        if (!WRITE && event.getChunk() instanceof LevelChunk stored && stored.getPos().x == -80 && stored.getPos().z == -89
                && event.getLevel() instanceof ServerLevel level && "probe-extra".equals(level.getWorld().getName())) {
            if (org.bukkit.Bukkit.unloadWorld(level.getWorld(), false)) throw new AssertionError("Removed a decoding world");
            var saved = level.getChunkSource().chunkMap.read(new ChunkPos(1280, 1280))
                    .orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().orElseThrow();
            if (!"retained".equals(saved.getString("Probe"))) throw new AssertionError("Lost retried region data");
            mark("RETRIED_REGION");
            mark("DECODE_WORLD");
        }
        if (!WRITE && event.getLevel() == probedLevel && event.getChunk() instanceof LevelChunk source
                && source.getPos().x == COLD_LIGHT_X && source.getPos().z == COLD_Z && coldLightSource == null) {
            source.setLightCorrect(false);
            coldLightSource = source;
        }
        if (event.getLevel() == probedLevel && event.getChunk() instanceof LevelChunk chunk && cold(chunk.getPos())) {
            if (coldStage == 2 || !WRITE) deferredQuery(chunk);
            if (coldStage == 2) coldRead(chunk);
            if (coldStage == 2 || !WRITE) editRawMachines(chunk, event.getData(), !WRITE);
        }
        if (!migrated && Boolean.getBoolean("youer.probe.migrate") && event.getChunk() instanceof LevelChunk
                && event.getChunk().getPos().x == 95 && event.getChunk().getPos().z == 96
                && event.getLevel() instanceof ServerLevel level && level.dimension().equals(Level.OVERWORLD)) {
            migrated = true;
            var nbt = event.getData();
            boolean lighting = WRITE ? !nbt.contains("starlight.light_version") && !event.getChunk().isLightCorrect()
                    : nbt.getInt("starlight.light_version") == 9 && !nbt.getBoolean("isLightOn") && event.getChunk().isLightCorrect();
            mark(lighting && nbt.contains("ChunkBukkitValues") ? "MIGRATE" : "FAIL migrated NBT");
        }
        if (!WRITE && target(event)) {
            var nbt = event.getData();
            boolean ok = nbt.getInt("youer_probe:save_tag") == 123 && nbt.getInt("starlight.light_version") == 9
                    && !nbt.getBoolean("isLightOn") && event.getChunk().isLightCorrect()
                    && nbt.getCompound("neoforge:attachments").getInt("youer_probe:token") == 73
                    && nbt.contains("neoforge:aux_lights") && nbt.contains("ChunkBukkitValues");
            mark(ok ? "READ" : "FAIL persisted NBT");
        }
    }

    private void save(ChunkDataEvent.Save event) {
        IncrementalSaveTest.saving(event);
        if (WRITE && event.getChunk().getPos().x == 0 && event.getChunk().getPos().z == 0
                && event.getLevel() instanceof ServerLevel level && "probe-extra".equals(level.getWorld().getName())) {
            String cause = System.getProperty("youer.probe.rejectExtraSave");
            if ("callback".equals(cause)) {
                mark("REFUSE_SAVE");
                throw new IllegalStateException("injected fixture save failure");
            }
            if ("disk".equals(cause)) {
                var tag = new CompoundTag();
                tag.putInt("xPos", 1280);
                tag.putInt("zPos", 1280);
                tag.putString("Status", "minecraft:empty");
                tag.putString("Probe", "retained");
                expectFailure(level.getChunkSource().chunkMap.write(new ChunkPos(1280, 1280), tag), java.io.IOException.class);
                tag.putString("Probe", "changed");
                mark("REFUSE_REGION");
            }
        }
        if (!WRITE && event.getLevel() == probedLevel && pendingActivations.remove(event.getChunk().getPos())) {
            if (!(event.getChunk() instanceof LevelChunk) || event.getData().contains("entities")
                    || event.getData().getList("block_entities", 10).size() != (event.getChunk().getPos().x == 228 ? 1 : 2)) {
                throw new AssertionError("Save resumed before post-load");
            }
            mark("DEFER_FULL_SAVE");
        }
        if (coldStage != 0 && event.getLevel() == probedLevel && cold(event.getChunk().getPos())) coldSave(event);
        if (saveStage != 0 && event.getLevel() == probedLevel && event.getChunk() instanceof LevelChunk chunk
                && chunk.getPos().equals(ISOLATED_CHUNK)) {
            var nbt = event.getData();
            int diskValue = nbt.getCompound("neoforge:attachments").getInt("youer_probe:token");
            if (saveStage == 1) {
                if (diskValue != 71) mark("FAIL first save");
                saveStage = -1;
                chunk.setData(TOKEN, 72);
                var manager = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)probedLevel)
                        .moonrise$getChunkTaskScheduler().chunkHolderManager;
                if (manager.getChunkHolder(ISOLATED_CHUNK.x, ISOLATED_CHUNK.z).save(false) != null
                        || probedLevel.getServer().saveEverything(true, true, true)
                        || probedLevel.getServer().saveAllChunks(true, true, true)) mark("FAIL recursive save");
                manager.saveAllChunks(true, false, false);
                probedLevel.getWorld().save();
                saveStage = 2;
            } else if (saveStage == -1) {
                throw new AssertionError("Re-entered save listener");
            } else if (saveStage == 2 && detachStage == 2) {
                if (diskValue != 72) mark("FAIL dirty callback edit lost");
                saveStage = 3;
                chunk.setData(TOKEN, 73);
            } else if (saveStage == 3 && diskValue == 73) {
                saveStage = 4;
            }
        }
        if (!target(event)) return;
        if (snapshotMode != 0) {
            keptEvent = event;
            if (snapshotMode == 1) {
                keptData = event.getData();
                keptData.putInt("probeEdit", 123);
            }
            return;
        }
        var nbt = event.getData();
        if (WRITE) {
            nbt.putInt("youer_probe:save_tag", 123);
            retainedTag = nbt;
        }
        if (nbt.getCompound("neoforge:attachments").getInt("youer_probe:token") == 73
                && nbt.contains("ChunkBukkitValues")
                && (!WRITE || nbt.contains("neoforge:aux_lights"))) mark("SAVE");
    }

    private void ticket(ChunkTicketLevelUpdatedEvent event) {
        StatusViewTest.changed(event);
        if (!faultInjected && event.getChunkPos() == FAULT_POS.toLong() && event.getLevel().dimension().equals(Level.OVERWORLD)) {
            faultInjected = true;
            throw new IllegalStateException("injected fixture ticket failure");
        }
        if (!ticketSeen && event.getChunkPos() == TARGET.toLong()
                && event.getLevel().dimension().equals(Level.OVERWORLD)) {
            ticketSeen = true;
            mark("TICKET");
        }
    }

    private final TickSnapshotTest tickSnapshot = new TickSnapshotTest();
    private final SendDependencyTest sendDependencies = new SendDependencyTest();
    private final java.util.Map<Long, Boolean> watchers = new java.util.HashMap<>();
    private int sentCount, droppedCount;
    private final java.util.Set<java.util.UUID> tracking = new java.util.HashSet<>();
    private boolean inStart;
    private Runnable restorePairingRange;

    private void checkPairingRange() {
        if (restorePairingRange != null) throw new AssertionError("Overlapping range probe");
        var settings = probedLevel.paperConfig().entities.trackingRangeY;
        boolean enabled = settings.enabled;
        var previous = settings.other;
        var moving = new net.minecraft.world.entity.decoration.ArmorStand(probedLevel, 140.75, -60.0, 138.5) {
            boolean armed;
            @Override public void sendPairingData(net.minecraft.server.level.ServerPlayer viewer,
                    java.util.function.Consumer<net.minecraft.network.protocol.common.custom.CustomPacketPayload> output) {
                armed = true;
            }
            @Override public boolean broadcastToPlayer(net.minecraft.server.level.ServerPlayer viewer) {
                if (armed) {
                    armed = false;
                    setPos(getX(), -10.0, getZ());
                    mark("RANGE_DURING_PAIR");
                }
                return true;
            }
        };
        moving.addTag("probe-abandon-pair");
        moving.setNoGravity(true);
        settings.enabled = true;
        settings.other = new io.papermc.paper.configuration.type.number.IntOr.Default(java.util.OptionalInt.of(8));
        restorePairingRange = () -> {
            settings.enabled = enabled;
            settings.other = previous;
            moving.discard();
        };
        if (settings.get(moving, -1) != 8 || !probedLevel.addFreshEntity(moving)) {
            restorePairingRange.run();
            restorePairingRange = null;
            throw new AssertionError("Could not register range probe");
        }
    }
    private int trackingStarts, trackingStops;

    private boolean moveObserver(net.minecraft.server.level.ServerPlayer player) {
        var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
                net.minecraft.resources.ResourceLocation.parse(System.getProperty("youer.probe.watchTarget")));
        var target = probedLevel.getServer().getLevel(key);
        var arrival = new net.minecraft.world.phys.Vec3(7.5D, 90D, 7.5D);
        return target != null && player.changeDimension(new net.minecraft.world.level.portal.DimensionTransition(
                target, arrival, net.minecraft.world.phys.Vec3.ZERO, 0.0F, 0.0F,
                net.minecraft.world.level.portal.DimensionTransition.DO_NOTHING)) == player
                && player.serverLevel() == target && target.getEntity(player.getUUID()) == player;
    }

    private ChunkPos withdrawn;
    private boolean unwatchSeen;

    private void handoff(net.neoforged.neoforge.event.level.ChunkWatchEvent event) {
        if (event.getLevel() != probedLevel) return;
        if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Sent) {
            mark("FAIL source chunk sent after Watch transfer " + event.getPos());
        } else if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.UnWatch) {
            if (unwatchSeen || !event.getPos().equals(withdrawn)) mark("FAIL unexpected UnWatch " + event.getPos());
            unwatchSeen = true;
        } else if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Watch) {
            if (withdrawn != null) throw new AssertionError("Another source watch was admitted");
            withdrawn = event.getPos();
            var world = event.getLevel().getWorld();
            if (world.getPlayersSeeingChunk(withdrawn.x, withdrawn.z).contains(event.getPlayer().getBukkitEntity())
                    || !world.refreshChunk(withdrawn.x, withdrawn.z)) {
                throw new AssertionError("Pending watch escaped into Bukkit viewers");
            }
            var player = event.getPlayer();
            if (!moveObserver(player) || !unwatchSeen) {
                mark("FAIL Watch transfer did not withdraw " + withdrawn);
            } else mark("WATCH_TRANSFER");
        }
    }

    private void packetHandoff(net.neoforged.neoforge.event.level.ChunkWatchEvent event, boolean refresh) {
        if (event.getLevel() != probedLevel || event.getPos().x != 8 || event.getPos().z != 8) return;
        var player = event.getPlayer();
        if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.UnWatch) {
            mark(refresh ? "REFRESH_WITHDRAWN" : "PACKET_WITHDRAWN");
            return;
        }
        boolean sent = event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Sent;
        if (!refresh && sent) throw new AssertionError("Sent fired for abandoned chunk packet");
        if (refresh != sent) return;
        MachineTest.armPacket(probedLevel, () -> {
            boolean visible = player.getBukkitEntity().isChunkSent(event.getPos().toLong());
            if (visible != refresh || !moveObserver(player)) {
                throw new AssertionError("Packet transfer visibility " + visible + " refresh " + refresh);
            }
            mark(refresh ? "REFRESH_MOVED" : "PACKET_MOVED");
        });
        if (refresh && !probedLevel.getWorld().refreshChunk(8, 8)) throw new AssertionError("Refresh rejected");
    }

    private final StringBuilder roundTrip = new StringBuilder();

    private void watch(net.neoforged.neoforge.event.level.ChunkWatchEvent event) {
        var player = event.getPlayer();
        var pos = event.getPos();
        var world = (ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)event.getLevel();
        var holder = world.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(pos.x, pos.z);
        boolean sent = event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Sent;
        if (holder == null || world.moonrise$getPlayerChunkLoader().isChunkSent(player, pos.x, pos.z) != sent) {
            throw new AssertionError("Wrong player send state " + pos + " " + event);
        }
        var viewers = (ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder)(Object)holder.vanillaChunkHolder;
        if (viewers.moonrise$hasChunkBeenSent(player) != sent || viewers.moonrise$getPlayers(false).contains(player) != sent) {
            throw new AssertionError("Wrong broadcast recipients " + pos + " " + event);
        }
        if (player.getGameProfile().getName().equals("RoundCI") && event.getLevel().dimension().equals(Level.OVERWORLD)
                && pos.x == 8 && pos.z == 8) {
            roundTrip.append(sent ? 'S' : event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Watch ? 'W' : 'U');
            if (!"WUWSU".startsWith(roundTrip.toString())) mark("FAIL round trip " + roundTrip);
            if (roundTrip.length() == 5) mark("ROUND_TRANSFER");
            return;
        }
        String client = player.getGameProfile().getName();
        if (client.equals("DelayedCI")) {
            sendDependencies.transfer(event, probedLevel, this::moveObserver, ProbeMod::mark);
            return;
        }
        if (client.equals("PacketCI") || client.equals("RefreshCI")) {
            packetHandoff(event, client.equals("RefreshCI"));
            return;
        }
        if (event.getPlayer().getGameProfile().getName().equals("WatchCI")) {
            handoff(event);
            return;
        }
        if (!event.getPlayer().getGameProfile().getName().equals("ChunkCI")) return;
        if (WRITE) sendDependencies.event(event);
        if (watchers.isEmpty()) {
            var inv = event.getPlayer().getInventory();
            int slot = 0;
            for (var part : java.util.List.of(inv.items, inv.armor, inv.offhand)) {
                for (var item : part) if (inv.getItem(slot++) != item) throw new AssertionError("Inventory slot " + slot);
            }
            if (!inv.getItem(slot).isEmpty()) throw new AssertionError("Out of range inventory");
        }
        long key = event.getPos().toLong();
        if (!event.getLevel().getServer().isSameThread()) mark("FAIL watch thread");
        if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Watch) {
            if (watchers.put(key, false) != null) mark("FAIL duplicate watch " + key);
        } else if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.Sent) {
            if (!Boolean.FALSE.equals(watchers.put(key, true))) mark("FAIL sent before watch " + key);
            var map = event.getLevel().getChunkSource().chunkMap;
            if (map.anyPlayerCloseEnoughForSpawning(pos) != map.youer$hasSpawnCandidate(pos, false, holder.vanillaChunkHolder)
                    || map.anyPlayerCloseEnoughForSpawning(pos, true) != map.youer$hasSpawnCandidate(pos, true, holder.vanillaChunkHolder)) {
                throw new AssertionError("Spawn candidates diverged during movement " + pos);
            }
            ++sentCount;
            if (WRITE && event.getPos().equals(new ChunkPos(31, 5))) {
                event.getLevel().getServer().scheduleOnMain(() -> verifyRepair(event.getLevel(), event.getPlayer()));
            }
        } else if (event instanceof net.neoforged.neoforge.event.level.ChunkWatchEvent.UnWatch) {
            if (!Boolean.TRUE.equals(watchers.remove(key))) mark("FAIL drop before send " + key);
            ++droppedCount;
        }
    }

    private net.minecraft.server.level.ServerPlayer lightViewer;
    private int lightDelay;

    private boolean cancelledLight;
    private java.util.concurrent.CompletableFuture<Void> closingRequest;

    private void crossLightRadius(ServerLevel level) {
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        // Wait for the worker without pumping the server queue. The repair's
        // main-thread publication must stay pending through the next change.
        var barrier = new java.util.concurrent.CompletableFuture<Void>();
        scheduler.radiusAwareScheduler.queueTask(LATE_CHUNK.x, LATE_CHUNK.z, 2, () -> barrier.complete(null));
        barrier.orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
    }

    private void verifyRepairGap(ServerLevel level) {
        var owner = level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z);
        var aux = owner.getAuxLightManager(LATE_CHUNK);
        var timeout = java.util.concurrent.TimeUnit.SECONDS;
        owner.setLightCorrect(false);
        var repair = ChunkRelighter.run(level, java.util.List.of(LATE_CHUNK), false);
        crossLightRadius(level);
        if (!owner.isLightCorrect() || !owner.youer$deferLightSave || repair.isDone()) {
            throw new AssertionError("Invalid worker publication barrier");
        }
        aux.setLightAt(LATE, 6);
        crossLightRadius(level);
        if (repair.isDone() || level.getBrightness(LightLayer.BLOCK, LATE.west()) != 5
                || level.getBrightness(LightLayer.BLOCK, LATE.east()) != 5
                || ChunkSerializer.write(level, owner).contains("starlight.light_version")) {
            throw new AssertionError("Lost a light update before delivery");
        }
        repair.orTimeout(10, timeout).join();
        aux.setLightAt(LATE, 11);
        level.getChunkSource().getLightEngine().waitForPendingTasks(LATE_CHUNK.x, LATE_CHUNK.z)
                .orTimeout(10, timeout).join();
        if (owner.youer$deferLightSave || level.getBrightness(LightLayer.BLOCK, LATE.east()) != 10) {
            throw new AssertionError("Light updates did not resume after delivery");
        }
        mark("REPAIR_GAP");
    }

    private java.util.concurrent.CountDownLatch holdLightUpdate(ServerLevel level) {
        var engine = level.getChunkSource().getLightEngine();
        var lighting = ((ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider)(Object)engine)
                .starlight$getLightEngine();
        var running = new java.util.concurrent.CompletableFuture<Void>();
        var release = new java.util.concurrent.CountDownLatch(1);
        lighting.getServerLightQueue().queueChunkLightTask(LATE_CHUNK, () -> {
            running.complete(null);
            try {
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) mark("FAIL combined lighting timeout");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                mark("FAIL combined lighting interrupted");
            }
            return false;
        }, ca.spottedleaf.concurrentutil.util.Priority.NORMAL);
        running.orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
        return release;
    }

    private void verifyLaterUpdate(ServerLevel level) {
        // Queue the normal task after the radius completes, before the server
        // has published the result. A combined handle must still wait for it.
        var engine = level.getChunkSource().getLightEngine();
        var repair = ChunkRelighter.run(level, java.util.List.of(LATE_CHUNK), false);
        crossLightRadius(level);
        var release = holdLightUpdate(level);
        var gate = engine.waitForPendingTasks(LATE_CHUNK.x, LATE_CHUNK.z);
        try {
            if (repair.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().chunks() != 1 || gate.isDone()) {
                throw new AssertionError("Skipped normal update after repair");
            }
        } finally {
            release.countDown();
        }
        gate.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        mark("COMBINED_LIGHT");
    }

    private static void verifyDiagnostics(ServerLevel level) {
        var cause = new IllegalStateException("fixture cause");
        var error = level.getChunkSource().chunkMap.debugFuturesAndCreateReportedException(cause, "fixture details");
        var report = error.getReport().getFriendlyReport(net.minecraft.ReportType.TEST);
        if (error.getCause() != cause || !report.contains("fixture details") || !report.contains("Moonrise holders")) {
            throw new AssertionError("Lost chunk failure details");
        }
        var actor = new net.minecraft.world.entity.decoration.ArmorStand(level,
                TARGET.getMinBlockX() + 3.5, 205, TARGET.getMinBlockZ() + 5.5);
        if (!level.addFreshEntity(actor)) throw new AssertionError("Missing diagnostic entity");
        try {
            var dir = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("."), "probe-debug-");
            level.saveDebugReport(dir);
            var chunks = java.nio.file.Files.readAllLines(dir.resolve("chunks.csv"));
            var sections = java.nio.file.Files.readAllLines(dir.resolve("entity_chunks.csv"));
            if (!chunks.getFirst().startsWith("x,z,level,in_memory,status,full_status,")
                    || chunks.stream().noneMatch(row -> row.startsWith(TARGET.x + "," + TARGET.z + ",")
                            && row.contains(",true,") && row.contains(",done,"))
                    || !sections.getFirst().equals("x,y,z,visibility,load_status,entity_count")
                    || sections.stream().noneMatch(row -> row.startsWith(TARGET.x + ",12," + TARGET.z + ",")
                            && row.endsWith(",LOADED,1"))) {
                throw new AssertionError("Missing live chunk or entity section in the local debug dump");
            }
        } catch (java.io.IOException ex) {
            throw new AssertionError("Failed to generate local debug report", ex);
        } finally {
            actor.discard();
        }
        mark("DIAGNOSTICS");
    }

    private static void verifyMailbox(ServerLevel level) {
        var source = level.getChunkSource();
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        var holder = scheduler.chunkHolderManager.getChunkHolder(TARGET.x, TARGET.z).vanillaChunkHolder;
        if (holder.getQueueLevel() != holder.getTicketLevel()) throw new AssertionError("Wrong mailbox priority");
        var priority = source.chunkMap.getChunkQueueLevel(TARGET.toLong());
        int max = net.minecraft.server.level.ChunkTaskPriorityQueue.PRIORITY_LEVEL_COUNT - 1;
        if (priority.getAsInt() != Math.min(holder.getQueueLevel(), max)
                || source.chunkMap.getChunkQueueLevel(ChunkPos.asLong(8192, 8192)).getAsInt() != max) {
            throw new AssertionError("Wrong mailbox priority supplier");
        }
        var chunk = level.getChunk(TARGET.x, TARGET.z);
        SkyLightTest.sources(level, chunk);
        SkyLightTest.snapshots(level);
        mark("SNAPSHOT_LIGHT");
        mark("SKY_SOURCES");
        ProxySectionTest.verify(chunk);
        mark("PROXY");
        if (holder.getFullChunkNow() != chunk || holder.currentlyLoading != null) {
            throw new AssertionError("Wrong published holder");
        }
        try {
            for (String name : new String[] {"startedWork", "futures", "task", "generationRefCount",
                    "pendingFullStateConfirmation", "sendSync", "saveSync"}) {
                var field = (switch (name) {
                    case "startedWork", "futures", "task", "generationRefCount" -> net.minecraft.server.level.GenerationChunkHolder.class;
                    default -> net.minecraft.server.level.ChunkHolder.class;
                }).getDeclaredField(name);
                field.setAccessible(true);
                if (field.get(holder) != null) throw new AssertionError("Vanilla scheduling state retained: " + name);
            }
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError("Missing compatibility fields", ex);
        }
        var done = new java.util.concurrent.CompletableFuture<Void>();
        var seen = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.IntConsumer check = bit -> {
            int before = seen.getAndUpdate(value -> value | bit);
            if ((before & bit) != 0 || !level.getServer().isSameThread()) {
                mark("FAIL duplicate or off-thread mailbox task");
            } else if ((before | bit) == 7) done.complete(null);
        };
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            var map = source.chunkMap;
            map.scheduleOnMainThreadMailbox(net.minecraft.server.level.ChunkTaskPriorityQueueSorter.message(
                    holder, () -> check.accept(1)));
            map.scheduleOnMainThreadMailbox(net.minecraft.server.level.ChunkTaskPriorityQueueSorter.message(
                    () -> check.accept(2), TARGET.toLong(), priority));
            map.scheduleOnMainThreadMailbox(net.minecraft.server.level.ChunkTaskPriorityQueueSorter.<Runnable>message(
                    holder, reply -> () -> {
                        check.accept(4);
                        reply.tell(net.minecraft.util.Unit.INSTANCE);
                    }));
        }).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        done.orTimeout(10, java.util.concurrent.TimeUnit.SECONDS);
        level.getServer().youer$awaitChunks(done::isDone);
        done.join();
        mark("MAILBOX");
    }

    private void checkWorldBorder(ServerLevel level) {
        var world = level.getWorld();
        var border = level.getWorldBorder();
        int cap = level.getServer().getAbsoluteMaxWorldSize();
        String command = "worlds border " + world.getName() + " ";
        if (cap != 20_000_000) throw new AssertionError("Wrong border fixture cap " + cap);
        if (WRITE) {
            border.setCenter(-80.0D, 10.0D);
            org.bukkit.Bukkit.dispatchCommand(org.bukkit.Bukkit.getConsoleSender(), command + "40000120");
        }
        if (border.getSize() != 40_000_120.0D || border.getCenterX() != -80.0D || border.getCenterZ() != 10.0D
                || border.getAbsoluteMaxSize() != cap + 140
                || !com.mohistmc.youer.feature.world.WorldConfig.isBorderIgnoreMax(world.getName())) {
            throw new AssertionError("Missing world border override " + border.getSize() + " "
                    + border.getCenterX() + " " + border.getCenterZ() + " " + border.getAbsoluteMaxSize());
        }
        if (!WRITE) {
            org.bukkit.Bukkit.dispatchCommand(org.bukkit.Bukkit.getConsoleSender(), command + "reset");
            if (border.getAbsoluteMaxSize() != cap || border.getSize() != 40_000_120.0D
                    || com.mohistmc.youer.feature.world.WorldConfig.isBorderIgnoreMax(world.getName())) {
                throw new AssertionError("Reset did not restore the world limit");
            }
        }
        mark(WRITE ? "BORDER_OVERRIDE" : "BORDER_RESET");
    }

    private void verifyNativeRepair(ServerLevel level) {
        var engine = level.getChunkSource().getLightEngine();
        var api = (ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider)(Object)engine;
        var beside = new ChunkPos(LATE.east());
        var first = level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z);
        var second = level.getChunk(beside.x, beside.z);
        // Make both publication handles include a real unfinished update.
        var release = holdLightUpdate(level);
        first.setLightCorrect(false);
        var callbacks = new java.util.ArrayList<ChunkPos>();
        int[] totals = { -1, -1 };
        var savedWait = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<?>>();
        int accepted = api.starlight$serverRelightChunks(
                java.util.List.of(LATE_CHUNK, LATE_CHUNK, beside, new ChunkPos(18970, 19030)), pos -> {
                    if (!level.getServer().isSameThread() || first.youer$deferLightSave || second.youer$deferLightSave
                            || !first.isLightCorrect() || !second.isLightCorrect()) {
                        mark("FAIL premature publication " + pos + " main=" + level.getServer().isSameThread()
                                + " defer=" + first.youer$deferLightSave + "/" + second.youer$deferLightSave
                                + " trusted=" + first.isLightCorrect() + "/" + second.isLightCorrect());
                        throw new AssertionError("Premature light publication");
                    }
                    var earlier = savedWait.get();
                    if (earlier == null || !earlier.isDone()) throw new AssertionError("Relight callback waits on itself");
                    earlier.join();
                    callbacks.add(pos);
                    if (pos.equals(LATE_CHUNK)) throw new IllegalStateException("injected fixture relight callback failure");
                }, count -> totals[0] = count);
        if (accepted != 2 || !engine.hasLightWork() || !first.youer$deferLightSave
                || ChunkSerializer.write(level, first).contains("starlight.light_version")) {
            throw new AssertionError("Missing or unguarded native repair " + accepted);
        }
        var firstGate = engine.waitForPendingTasks(LATE_CHUNK.x, LATE_CHUNK.z);
        if (firstGate.isDone()) throw new AssertionError("Wait skipped first relight");
        savedWait.set(firstGate);
        var sibling = engine.waitForPendingTasks(LATE_CHUNK.x, LATE_CHUNK.z);
        var fromFirst = firstGate.thenRun(() -> sibling.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());
        var fromSibling = sibling.thenRun(() -> firstGate.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());
        var queued = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                api.starlight$serverRelightChunks(java.util.List.of(beside), null, count -> {
                    if (level.getServer().isSameThread()) totals[1] = count;
                })).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        var secondGate = engine.waitForPendingTasks(beside.x, beside.z);
        release.countDown();
        if (queued != 1 || secondGate.isDone()) throw new AssertionError("Repair queue lost an overlapping request");
        secondGate.orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
        firstGate.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        fromFirst.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        fromSibling.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        if (!callbacks.equals(java.util.List.of(LATE_CHUNK, beside)) || totals[0] != 2 || totals[1] != 1
                || level.getBrightness(LightLayer.BLOCK, LATE.east()) != 10
                || ChunkSerializer.write(level, first).getInt("starlight.light_version") != 9) {
            throw new AssertionError("Bad relight completion " + callbacks + java.util.Arrays.toString(totals));
        }
        // Neither the API result nor a publication handle may run the only
        // continuation which can complete the other.
        var repair = ChunkRelighter.run(level, java.util.List.of(beside), false);
        var gate = engine.waitForPendingTasks(beside.x, beside.z);
        if (gate.isDone()) throw new AssertionError("Skipped command repair");
        var fromGate = gate.thenRun(() -> {
            if (repair.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().chunks() != 1) {
                throw new AssertionError("Command result from a publication callback");
            }
        });
        var fromResult = repair.thenRun(() -> gate.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join());
        fromResult.orTimeout(8, java.util.concurrent.TimeUnit.SECONDS).join();
        fromGate.orTimeout(8, java.util.concurrent.TimeUnit.SECONDS).join();
        verifyLaterUpdate(level);
        mark("NATIVE_LIGHT");
    }

    private void verifyRepair(ServerLevel level, net.minecraft.server.level.ServerPlayer player) {
        player.sendSystemMessage(net.minecraft.network.chat.Component.literal("CHUNK_PROBE_BEGIN_DARK"));
        var beside = new ChunkPos(LATE.east());
        var visible = new ChunkPos(31, 5);
        var targets = java.util.List.of(LATE_CHUNK, beside, visible, visible);
        ChunkRelighter.run(level, targets, true).thenCompose(result -> {
            LevelChunk damaged = level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z);
            var untrusted = ChunkSerializer.write(level, damaged);
            var sections = untrusted.getList("sections", 10);
            for (int i = 0; i < sections.size(); ++i) {
                if (sections.getCompound(i).contains("BlockLight") || sections.getCompound(i).contains("SkyLight")) {
                    throw new AssertionError("Persisted invalid lighting bytes");
                }
            }
            if (!level.getServer().isSameThread() || result.chunks() != 3 || result.packets() != 1
                    || level.getBrightness(LightLayer.BLOCK, LATE.east()) != 0
                    || untrusted.contains("starlight.light_version") || untrusted.contains("isLightOn")) {
                throw new AssertionError("Corruption was persisted or incorrectly delivered: " + result);
            }
            player.sendSystemMessage(net.minecraft.network.chat.Component.literal("CHUNK_PROBE_BEGIN_RELIGHT"));
            return ChunkRelighter.run(level, targets, false);
        }).whenComplete((result, error) -> {
            if (error == null && level.getServer().isSameThread() && result.chunks() == 3 && result.packets() == 1
                    && level.getBrightness(LightLayer.BLOCK, LATE.east()) == 10
                    && ChunkSerializer.write(level, level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z))
                            .getInt("starlight.light_version") == 9) {
                mark("REPAIR");
                cancelledLight = ChunkRelighter.run(level, java.util.List.of(LATE_CHUNK), false).cancel(false);
                if (!cancelledLight) mark("FAIL relight cancellation");
                lightViewer = player;
                lightDelay = 8;
            } else {
                mark("FAIL light repair " + error + " " + result);
                if (error != null) error.printStackTrace();
                player.sendSystemMessage(net.minecraft.network.chat.Component.literal("CHUNK_PROBE_REPAIR_FAILED"));
            }
        });
    }

    private void stopping(net.neoforged.neoforge.event.server.ServerStoppingEvent event) {
        shuttingDown = true;
        if (probedLevel != null) {
            var manager = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)probedLevel)
                    .moonrise$getChunkTaskScheduler().chunkHolderManager;
            for (int x = 144; x <= 160; ++x) {
                for (int z = 144; z < 160; ++z) {
                    var tickets = manager.youer$getTicketsCopy(ChunkPos.asLong(x, z));
                    if (tickets != null && tickets.stream().anyMatch(t -> t.getType() ==
                            ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler.CHUNK_LOAD)) {
                        mark("FAIL burst ticket leak " + x + "," + z);
                    }
                }
            }
            mark("BURST_RELEASED");
            closingRequest = probedLevel.getChunkSource().youerRequests.track();
        }
        if (!WRITE) return;
        var engine = probedLevel.getChunkSource().getLightEngine();
        var api = (ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider)(Object)engine;
        var beside = new ChunkPos(LATE.east());
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            java.util.function.IntConsumer done = count -> {
                if (!probedLevel.getServer().isSameThread()) mark("FAIL closing callback thread");
                if (probedLevel.getChunkSource().youerRequests.isClosed()
                        && (!firstClosingLight.isDone() || !secondClosingLight.isDone())) {
                    mark("FAIL closing callback can wait on another repair");
                }
                ++closingCallbacks;
            };
            for (int i = 0; i < 2; ++i) {
                if (api.starlight$serverRelightChunks(java.util.List.of(beside), null, done) != 1) {
                    throw new AssertionError("Missing shutdown fixture");
                }
                var wait = engine.waitForPendingTasks(beside.x, beside.z);
                if (i == 0) firstClosingLight = wait;
                else secondClosingLight = wait;
            }
        }).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        mark(sentCount > 0 && sentCount == droppedCount && watchers.isEmpty()
                ? "WATCH" : "FAIL watch balance sent=" + sentCount + " dropped=" + droppedCount);
    }

    private void verifyStructureSeeds(ServerLevel level) {
        var state = level.getChunkSource().getGeneratorState();
        var reduction = net.minecraft.world.level.levelgen.structure.placement.StructurePlacement.FrequencyReductionMethod.LEGACY_TYPE_3;
        var placement = new net.minecraft.world.level.chunk.ChunkGeneratorStructureState.KeyedRandomSpreadStructurePlacement(
                net.minecraft.world.level.levelgen.structure.BuiltinStructureSets.MINESHAFTS, net.minecraft.core.Vec3i.ZERO,
                reduction, 0.5F, 902, java.util.Optional.empty(), 1, 0,
                net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType.LINEAR);
        long seed = state.getLevelSeed();
        // Spacing one selects every chunk. Only the frequency test and its call-local salt can differ.
        boolean valid = java.util.stream.IntStream.range(-2048, 2048).parallel().allMatch(i -> {
            int z = 31 * i + 17;
            int salt = (i & 1) == 0 ? 1919 : 4111;
            return placement.isStructureChunk(state, i, z) == reduction.shouldGenerate(seed, 902, i, z, 0.5F, 1919)
                    && placement.applyAdditionalChunkRestrictions(i, z, seed, salt)
                    == reduction.shouldGenerate(seed, 902, i, z, 0.5F, salt)
                    && placement.applyAdditionalChunkRestrictions(i, z, seed)
                    == reduction.shouldGenerate(seed, 902, i, z, 0.5F, null);
        });
        mark(valid ? "SEEDS" : "FAIL shared structure salt");
    }

    private void verifyAttachmentRecovery(ServerLevel level, LevelChunk chunk) {
        var registry = level.registryAccess();
        String id = "youer_probe:mutable", missing = "absent_mod:opaque";
        var holder = new net.neoforged.neoforge.attachment.AttachmentHolder.AsField(chunk);
        var tag = new CompoundTag();
        var data = new CompoundTag();
        data.putInt("payload", 711);
        data.putBoolean("reject", true);
        tag.put(id, data);
        tag.put(missing, data.copy());
        holder.deserializeAttachments(registry, tag);
        data.putInt("payload", -1);
        var promoted = new net.neoforged.neoforge.attachment.AttachmentHolder.AsField(chunk);
        net.neoforged.neoforge.attachment.AttachmentInternals.copyChunkAttachmentsOnPromotion(registry, holder, promoted);
        if (promoted.hasData(MUTABLE)) throw new AssertionError("Undecoded tag exposed as live attachment");
        promoted.getData(MUTABLE).putInt("payload", 911);
        var saved = promoted.serializeAttachments(registry);
        if (saved.getCompound(id).getInt("payload") != 711 || saved.getCompound(missing).getInt("payload") != 711) {
            throw new AssertionError("Lost failed or missing attachment");
        }
        saved.getCompound(id).putInt("payload", 0);
        if (promoted.serializeAttachments(registry).getCompound(id).getInt("payload") != 711) {
            throw new AssertionError("Saved tag aliased raw data");
        }
        holder.removeData(MUTABLE);
        if (holder.serializeAttachments(registry).contains(id)) throw new AssertionError("Recreated removed attachment");
        data.putBoolean("reject", false);
        data.putBoolean("null", true);
        promoted.deserializeAttachments(registry, tag);
        if (!promoted.serializeAttachments(registry).getCompound(id).getBoolean("null")) {
            throw new AssertionError("A null decoder replaced saved data");
        }
        var replace = new CompoundTag();
        replace.putInt("payload", 37);
        promoted.setData(MUTABLE, replace);
        if (promoted.serializeAttachments(registry).getCompound(id).getInt("payload") != 37) {
            throw new AssertionError("Explicit replacement ignored");
        }
        replace.putBoolean("omit", true);
        if (promoted.serializeAttachments(registry).contains(id)) throw new AssertionError("Recreated omitted attachment");
        mark("RECOVER_ATTACHMENTS");
    }

    private void verifySnapshot(ServerLevel level, LevelChunk chunk) {
        verifyAttachmentRecovery(level, chunk);
        var mutable = chunk.getData(MUTABLE);
        mutable.putInt("value", 41);
        try {
            var data = ChunkSerializer.write(level, chunk);
            mutable.putInt("value", 42);
            if (data.getCompound("neoforge:attachments").getCompound("youer_probe:mutable").getInt("value") != 41) {
                throw new AssertionError("Mutable attachment shared with output");
            }
            snapshotMode = 1;
            var early = ChunkDataEvent.Save.postAndSnapshot(chunk, level, data);
            keptData.putInt("probeEdit", 0);
            if (keptEvent.getData() != keptData || early.getInt("probeEdit") != 123) {
                throw new AssertionError("Retained save tag affected snapshot");
            }
            snapshotMode = 2;
            var late = ChunkDataEvent.Save.postAndSnapshot(chunk, level, ChunkSerializer.write(level, chunk));
            keptEvent.getData().putInt("probeEdit", 1);
            if (late.contains("probeEdit")) throw new AssertionError("Retained event affected snapshot");
        } finally {
            chunk.removeData(MUTABLE);
            snapshotMode = 0;
            keptEvent = null;
            keptData = null;
        }
        var chest = POS.offset(-3, 10, 0);
        var before = level.getBlockState(chest);
        try {
            level.setBlockAndUpdate(chest, net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState());
            var block = level.getBlockEntity(chest);
            block.getData(MUTABLE).putBoolean("throw", true);
            try {
                ChunkSerializer.write(level, chunk);
                throw new AssertionError("Silently dropped block entity");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().contains(chest.toString())) throw expected;
            } finally {
                block.removeData(MUTABLE);
            }
        } finally {
            level.setBlockAndUpdate(chest, before);
        }
        mark("SNAPSHOT");
    }

    private static void verifyOrderedFour() {
        var ids = Block.BLOCK_STATE_REGISTRY;
        var strategy = net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES;
        var random = new java.util.Random(417109L);
        for (int n = 2; n <= 16; ++n) {
            for (int mode = 0; mode < 6; ++mode) {
                var entries = new java.util.ArrayList<BlockState>(n);
                var used = new java.util.ArrayList<BlockState>(n);
                for (int id = 0; id < n; ++id) entries.add(ids.byId(mode == 3 && id == n - 1 ? 0 : id));
                long[] packed = new long[256], expected = new long[256];
                for (int i = 0; i < 4096; ++i) {
                    int id = switch (mode) {
                        case 0 -> i < n ? i : random.nextInt(n);
                        case 1 -> i == 0 ? n - 1 : random.nextInt(n);
                        case 2 -> i % (n - 1);
                        case 3 -> i % n;
                        case 4 -> i == 4095 ? 1 : 0;
                        default -> 0;
                    };
                    BlockState state = entries.get(id);
                    int mapped = used.indexOf(state);
                    if (mapped < 0) {
                        mapped = used.size();
                        used.add(state);
                    }
                    int shift = (i & 15) * 4;
                    packed[i >> 4] |= (long)id << shift;
                    expected[i >> 4] |= (long)mapped << shift;
                }
                var palette = net.minecraft.world.level.chunk.PalettedContainer.youer$unpackLocal(ids, strategy, entries, packed);
                for (int index = 0; index < 4096; ++index) {
                    int id = (int)(packed[index / 16] >>> (4 * (index % 16))) & 15;
                    if (palette.get(index & 15, index >>> 8, index >>> 4 & 15) != entries.get(id)) {
                        throw new AssertionError("Wrong block at " + index + " of " + n + " mode " + mode);
                    }
                }
                var save = palette.youer$packForSave(ids, strategy);
                if (!save.entries().equals(used) || !java.util.Arrays.equals(save.data(), used.size() == 1 ? null : expected)) {
                    throw new AssertionError("Wrong packed section n=" + n + " mode=" + mode);
                }
                if (save.data() != null) {
                    save.data()[0] ^= -1L;
                    if (!java.util.Arrays.equals(palette.youer$packForSave(ids, strategy).data(), expected)) {
                        throw new AssertionError("Shared section bytes");
                    }
                }
            }
        }
        var invalid = new long[256];
        invalid[255] = 15L << 60;
        var malformed = net.minecraft.world.level.chunk.PalettedContainer.youer$unpackLocal(
                ids, strategy, java.util.List.of(ids.byId(0), ids.byId(1)), invalid);
        try {
            malformed.get(15, 15, 15);
            throw new AssertionError("Read an invalid palette ID");
        } catch (RuntimeException expected) {
            // The local palette does not have a state at ID fifteen.
        }
        for (int y : new int[]{-1, 16}) {
            try {
                malformed.get(0, y, 0);
                throw new AssertionError("Accepted invalid Y " + y);
            } catch (IllegalArgumentException expected) {
                // Invalid indices must still use SimpleBitStorage's range checks.
            }
        }
        try {
            malformed.youer$packForSave(ids, strategy);
            throw new AssertionError("Accepted invalid final nibble");
        } catch (RuntimeException expected) {
            // Normal palette validation must still reject the invalid index.
        }

        // All seven distances have the same registry name. The input tags can
        // be changed by a load listener immediately after decoding.
        for (int pass = 0; pass < 3; ++pass) {
            for (int distance = 1; distance <= 7; ++distance) {
                var state = net.minecraft.world.level.block.Blocks.OAK_LEAVES.defaultBlockState()
                        .setValue(net.minecraft.world.level.block.LeavesBlock.DISTANCE, distance);
                var tag = net.minecraft.nbt.NbtUtils.writeBlockState(state);
                var values = new net.minecraft.nbt.ListTag();
                values.add(tag);
                var section = new CompoundTag();
                section.put("palette", values);
                var decoded = SectionPalettes.blocks(section);
                tag.getCompound("Properties").putString("distance", "8");
                if (decoded == null || decoded.get(0, 0, 0) != state) throw new AssertionError("Wrong variant " + state);
            }
        }
    }

    private static void verifyPreparedPalette(CompoundTag palette, int size) {
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1));
        var root = new CompoundTag();
        var list = new net.minecraft.nbt.ListTag();
        root.put("sections", list);
        for (int i = 0; i < 6; ++i) {
            var section = new CompoundTag();
            section.putByte("Y", (byte)-3); // Repeated coordinates must not share storage.
            section.put("block_states", palette.copy());
            list.add(section);
        }
        var prepared = java.util.concurrent.CompletableFuture.supplyAsync(() -> SectionPalettes.prepare(root)).join();
        try (var outer = prepared.enter()) {
            var first = list.getCompound(0).getCompound("block_states");
            var original = first.getLongArray("data");
            // Request a later section first, then re-read it. Never return the same live array twice.
            var last = list.getCompound(5).getCompound("block_states");
            var outOfOrder = SectionPalettes.blocks(last);
            var duplicate = SectionPalettes.blocks(last);
            outOfOrder.getAndSet(0, 0, 0, Block.BLOCK_STATE_REGISTRY.byId(1));
            if (duplicate.get(0, 0, 0) != Block.BLOCK_STATE_REGISTRY.byId(0) || last.getLongArray("data")[0] != original[0]) {
                throw new AssertionError("Prepared sections shared mutable arrays");
            }
            long[] owned = original.clone();
            try (var nested = SectionPalettes.prepare(root.copy()).enter()) {
                var other = nested.root().getList("sections", 10).getCompound(0).getCompound("block_states");
                var decoded = SectionPalettes.blocks(other);
                var seen = new java.util.IdentityHashMap<BlockState, Integer>();
                decoded.count(seen::put);
                if (seen.size() != size) throw new AssertionError("Nested palette size " + seen.size() + " != " + size);
                for (int i = 0; i < size; ++i) {
                    var actual = seen.get(Block.BLOCK_STATE_REGISTRY.byId(i));
                    if (actual == null || actual != (i == 0 ? 4097 - size : 1)) {
                        throw new AssertionError("Nested counts size=" + size + " index=" + i + " actual=" + actual);
                    }
                }
            }
            int[] counted = SectionPalettes.frequencies(owned, bits, 4096);
            if (counted[0] != 4097 - size || java.util.Arrays.stream(counted).sum() != 4096) {
                throw new AssertionError("Wrong prepared count " + size);
            }
            var second = list.getCompound(1).getCompound("block_states");
            java.util.Arrays.fill(second.getLongArray("data"), 0L);
            var modified = SectionPalettes.blocks(second);
            var only = new java.util.IdentityHashMap<BlockState, Integer>();
            modified.count(only::put);
            if (only.size() != 1 || !Integer.valueOf(4096).equals(only.get(Block.BLOCK_STATE_REGISTRY.byId(0)))) throw new AssertionError("Stale prepared palette");
            var third = list.getCompound(2).getCompound("block_states");
            var loaded = SectionPalettes.blocks(third);
            loaded.getAndSet(0, 0, 0, Block.BLOCK_STATE_REGISTRY.byId(1));
            var changed = new java.util.IdentityHashMap<BlockState, Integer>();
            loaded.count(changed::put);
            if (!Integer.valueOf(2).equals(changed.get(Block.BLOCK_STATE_REGISTRY.byId(1)))) {
                throw new AssertionError("Stale counts after a section edit");
            }
            var fourth = list.getCompound(3).getCompound("block_states");
            var stable = SectionPalettes.blocks(fourth);
            java.util.Arrays.fill(fourth.getLongArray("data"), -1L);
            if (stable.get(0, 0, 0) != Block.BLOCK_STATE_REGISTRY.byId(0)) throw new AssertionError("Mutable event alias");
            stable.count((state, count) -> {});
            var fifth = list.getCompound(4).getCompound("block_states");
            var both = SectionPalettes.blocks(fifth);
            java.util.Arrays.fill(fifth.getLongArray("data"), 0L);
            for (int i = 1; i < size; ++i) {
                both.getAndSet(i & 15, i >>> 8, (i >>> 4) & 15, Block.BLOCK_STATE_REGISTRY.byId(0));
            }
            only.clear();
            both.count(only::put);
            if (only.size() != 1 || only.getOrDefault(Block.BLOCK_STATE_REGISTRY.byId(0), -1) != 4096) {
                throw new AssertionError("Stale frequencies after identical source and container edits");
            }
        }
        try {
            prepared.enter();
            throw new AssertionError("A load consumed the same arrays twice");
        } catch (IllegalStateException expected) {}
    }

    private void verifyPalette(ServerLevel level) {
        PaletteEntryTest.verify(level);
        verifyOrderedFour();
        var ids = Block.BLOCK_STATE_REGISTRY;
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        var palette = new net.minecraft.world.level.chunk.PalettedContainer<>(
                ids, air, net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        var decoded = palette.copy();
        int filled = 0;
        for (int count : new int[]{1, 2, 16, 17, 32, 33, 64, 65, 128, 129, 256, 257, 512}) {
            while (filled < count) {
                int i = filled++;
                if (palette.getAndSet(i & 15, i >>> 8, (i >>> 4) & 15, ids.byId(i)) != air) {
                    throw new AssertionError("Wrong previous block during palette resize at " + i);
                }
            }
            var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            try {
                palette.write(buffer);
                decoded.read(buffer);
                if (buffer.isReadable()) throw new AssertionError("Palette trailing data");
            } finally {
                buffer.release();
            }
            var packed = palette.pack(ids, net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
            if (packed.paletteEntries().size() != count || packed.storage().isPresent() != (count != 1)) {
                throw new AssertionError("Wrong packed palette size at " + count);
            }
            var tag = (CompoundTag)ChunkSerializer.BLOCK_STATE_CODEC.encodeStart(NbtOps.INSTANCE, palette).getOrThrow();
            if (count > 1 && count <= 256) verifyPreparedPalette(tag, count);
            var direct = SectionPalettes.writeBlocks(palette);
            if (!tag.equals(direct)) throw new AssertionError("Wrong block encoding at " + count);
            direct.getList("palette", 10).getCompound(0).putString("Name", "missing:mutated");
            if (!tag.equals(SectionPalettes.writeBlocks(palette))) throw new AssertionError("Saved palette leaked through cache");
            var disk = SectionPalettes.blocks(tag);
            if ((count <= 256) != (disk != null)) throw new AssertionError("Unexpected local disk palette " + count);
            if (disk == null) disk = ChunkSerializer.BLOCK_STATE_CODEC.parse(NbtOps.INSTANCE, tag).getOrThrow();
            java.util.Arrays.fill(tag.getLongArray("data"), -1L);
            if (count > 1 && count <= 256) {
                tag.putLongArray("data", new long[]{0L});
                if (SectionPalettes.blocks(tag) != null) throw new AssertionError("Accepted malformed storage");
            }
            tag.getList("palette", 10).getCompound(0).putString("Name", "missing:mutated");
            var counts = new java.util.IdentityHashMap<BlockState, Integer>();
            if (count > 1) decoded.getAndSet(15, 15, 15, ids.byId(count - 1));
            decoded.count((state, number) -> {
                if (counts.put(state, number) != null) throw new AssertionError("Repeated palette entry");
            });
            if (counts.size() != count || counts.get(air) != (count == 1 ? 4096 : 4096 - count)) {
                throw new AssertionError("Invalid palette histogram " + count);
            }
            for (int i = 1; i < count; ++i) {
                if (counts.get(ids.byId(i)) != (i == count - 1 ? 2 : 1)) throw new AssertionError("Invalid count for " + i);
            }
            var copy = palette.copy();
            for (int i = 0; i < count; ++i) {
                int x = i & 15, y = i >>> 8, z = (i >>> 4) & 15;
                if (packed.paletteEntries().get(i) != ids.byId(i)
                        || palette.get(x, y, z) != ids.byId(i) || copy.get(x, y, z) != ids.byId(i)
                        || disk.get(x, y, z) != ids.byId(i) || decoded.get(x, y, z) != ids.byId(i)) {
                    throw new AssertionError("Palette alias at " + i + " of " + count);
                }
            }
        }
        // A first-use order different from local IDs, with a stale entry to drop.
        var lamp = new net.minecraft.world.level.chunk.PalettedContainer<>(ids, LAMP.get().defaultBlockState(),
                net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        if (!ChunkSerializer.BLOCK_STATE_CODEC.encodeStart(NbtOps.INSTANCE, lamp).getOrThrow().equals(SectionPalettes.writeBlocks(lamp))) {
            throw new AssertionError("Wrong mod block encoding");
        }
        var compact = new net.minecraft.world.level.chunk.PalettedContainer<>(ids, air,
                net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        compact.getAndSet(0, 0, 0, ids.byId(1));
        compact.getAndSet(1, 0, 0, ids.byId(2));
        compact.getAndSet(0, 0, 0, ids.byId(3));
        var pending = compact.pack(ids, net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        compact.getAndSet(0, 0, 0, air);
        palette.pack(ids, net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        long[] frozen = pending.storage().orElseThrow().toArray();
        if (!pending.paletteEntries().equals(java.util.List.of(ids.byId(3), ids.byId(2), air))
                || frozen[0] != 0x2222222222222210L || frozen[255] != 0x2222222222222222L) {
            throw new AssertionError("Reordered or aliased block section");
        }
        var registry = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        var idsView = registry.asHolderIdMap();
        if (registry.asHolderIdMap() != idsView || idsView.size() != registry.size()) throw new AssertionError("Registry ID view");
        for (var holder : idsView) {
            int id = idsView.getId(holder);
            if (id != registry.getId(holder.value()) || idsView.byId(id) != holder) throw new AssertionError("Biome registry round trip");
        }
        var names = new net.minecraft.nbt.ListTag();
        names.add(net.minecraft.nbt.StringTag.valueOf("minecraft:plains"));
        var biomes = new CompoundTag();
        biomes.put("palette", names);
        var reader = new SectionPalettes.BiomeReader(registry);
        var single = reader.read(biomes);
        var sibling = reader.read(biomes);
        sibling.set(1, 0, 0, registry.getHolderOrThrow(net.minecraft.world.level.biome.Biomes.DESERT));
        if (single == sibling || !single.get(1, 0, 0).is(net.minecraft.world.level.biome.Biomes.PLAINS)
                || !reader.read(biomes).get(1, 0, 0).is(net.minecraft.world.level.biome.Biomes.PLAINS)) {
            throw new AssertionError("Biome edit crossed section boundary");
        }
        if (single == null || !biomes.equals(SectionPalettes.writeBiomes(registry, single))) throw new AssertionError("Wrong single biome encoding");
        names.add(net.minecraft.nbt.StringTag.valueOf("minecraft:desert"));
        biomes.putLongArray("data", new long[]{0xAAAAAAAAAAAAAAAAL});
        var mixed = reader.read(biomes);
        if (mixed == null || !biomes.equals(SectionPalettes.writeBiomes(registry, mixed))) throw new AssertionError("Wrong mixed biome encoding");
        biomes.getLongArray("data")[0] = 0L;
        if (single == null || mixed == null || single.get(1, 0, 0) != mixed.get(0, 0, 0)
                || !mixed.get(1, 0, 0).is(net.minecraft.world.level.biome.Biomes.DESERT)) {
            throw new AssertionError("Biome registry or storage alias");
        }
        for (String id : java.util.List.of("forest", "river", "ocean", "beach", "savanna")) {
            names.add(net.minecraft.nbt.StringTag.valueOf("minecraft:" + id));
            int size = names.size();
            int bits = size <= 4 ? 2 : 3;
            int width = 64 / bits;
            long[] raw = new long[(64 + width - 1) / width];
            int shift = (63 % width) * bits;
            // Deliberately dirty the padding of the final 3-bit word.
            if (bits == 3) raw[raw.length - 1] = -8L;
            raw[raw.length - 1] |= (long)(size - 1) << shift;
            biomes.putLongArray("data", raw);
            var valid = reader.read(biomes);
            if (valid == null || !valid.get(3, 3, 3).unwrapKey().orElseThrow().location().getPath().equals(id)) {
                throw new AssertionError("Rejected valid padded palette " + id);
            }
            if (size == 4) continue;
            for (int index : new int[]{0, 63}) {
                long[] damaged = new long[raw.length];
                damaged[index / width] = (long)size << ((index % width) * bits);
                biomes.putLongArray("data", damaged);
                var before = biomes.copy();
                try {
                    reader.read(biomes);
                    throw new AssertionError("Accepted biome index " + size + " at " + index);
                } catch (ChunkSerializer.ChunkReadException expected) {
                    if (!biomes.equals(before)) throw new AssertionError("Mutated a corrupt palette");
                }
            }
        }
        names.add(net.minecraft.nbt.StringTag.valueOf("missing:unknown"));
        if (reader.read(biomes) != null) throw new AssertionError("Accepted unknown biome");
        mark("PALETTE");
    }

    private ServerLevel probedLevel;

    private static void expectFailure(java.util.concurrent.CompletableFuture<?> request, Class<?> type) {
        try {
            request.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
            throw new AssertionError("Unexpected successful region operation");
        } catch (java.util.concurrent.CompletionException ex) {
            Throwable failure = ex.getCause();
            while (failure != null && !type.isInstance(failure)) failure = failure.getCause();
            if (failure == null) throw ex;
        }
    }

    private void stopped(net.neoforged.neoforge.event.server.ServerStoppedEvent event) {
        if (probedLevel == null) return;
        try {
            if (closingRequest == null) throw new AssertionError("Missing world close signal");
            expectFailure(closingRequest, java.util.concurrent.RejectedExecutionException.class);
            expectFailure(probedLevel.getChunkSource().youerRequests.track(), java.util.concurrent.RejectedExecutionException.class);
            var map = probedLevel.getChunkSource().chunkMap;
            var pos = new ChunkPos(420, 420);
            expectFailure(map.read(pos), IllegalStateException.class);
            expectFailure(map.write(pos, null), IllegalStateException.class);
            if (WRITE) {
                if (closingCallbacks != 2 || !firstClosingLight.isDone() || !secondClosingLight.isDone()
                        || probedLevel.getChunkSource().youerRequests.hasRepairs()) {
                    throw new AssertionError("Lost closing repair callbacks " + closingCallbacks);
                }
                mark("DRAIN_REPAIRS");
            }
            mark("CLOSED");
        } catch (Throwable ex) {
            mark("FAIL closed I/O " + ex);
        }
    }

    private void regionFailure(ServerLevel level) {
        var map = level.getChunkSource().chunkMap;
        var pos = new ChunkPos(960, 960);
        var region = java.nio.file.Path.of("async-ci", "region", "r.30.30.mca");
        try {
            if (WRITE) {
                // Both inputs were created by the disposable Python harness, outside all loaded terrain.
                expectFailure(map.read(new ChunkPos(992, 992)), java.io.IOException.class);
                if (!java.nio.file.Files.isDirectory(region)) throw new AssertionError("Missing I/O fixture");
                var input = new net.minecraft.nbt.CompoundTag();
                input.putInt("xPos", pos.x);
                input.putInt("zPos", pos.z);
                input.putString("Status", "minecraft:empty");
                input.putString("Probe", "preserved");
                var save = map.write(pos, input);
                input.putString("Probe", "changed");
                expectFailure(save, java.io.IOException.class);
                java.nio.file.Files.delete(region); // Remove our empty write blocker.
                map.flushWorker();
            }
            if (java.nio.file.Files.size(region) <= 8192L) throw new AssertionError("Retry reached no disk data");
            var tag = map.read(pos).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().orElseThrow();
            if (!"preserved".equals(tag.getString("Probe"))) throw new AssertionError("Mutable write escaped");
            mark("RECOVERY");
        } catch (Throwable ex) {
            mark("FAIL failed write recovery " + ex);
            ex.printStackTrace();
        }
    }

    private void checkDetector() {
        var detector = new net.minecraft.util.ThreadingDetector("probe-section");
        for (int i = 0; i < 10_000; ++i) {
            detector.checkAndLock();
            detector.checkAndUnlock();
        }
        // Generation may acquire a section, then hand the work to an executor.
        detector.checkAndLock();
        java.util.concurrent.CompletableFuture.runAsync(detector::checkAndUnlock)
            .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
        detector.checkAndLock();
        net.minecraft.ReportedException failure;
        try {
            java.util.concurrent.CompletableFuture.runAsync(detector::checkAndLock)
                .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
            throw new AssertionError("Overlapping access accepted");
        } catch (java.util.concurrent.CompletionException problem) {
            if (!(problem.getCause() instanceof net.minecraft.ReportedException reported)) throw problem;
            failure = reported;
        }
        try {
            detector.checkAndUnlock();
            throw new AssertionError("Conflict was not visible on release");
        } catch (net.minecraft.ReportedException reported) {
            if (reported != failure) throw new AssertionError("Different reports for the same overlap");
        }
        mark("DETECTOR");
    }

    private void referenceLists() {
        var sorted = net.minecraft.util.SortedArraySet.<Integer>create(4);
        for (int n = 0; n < 4; ++n) sorted.add(n);
        int[] visits = new int[4];
        if (!sorted.removeIf(n -> { ++visits[n]; return (n & 1) == 0; })
                || sorted.size() != 2 || !sorted.contains(1) || !sorted.contains(3)
                || !java.util.Arrays.equals(visits, new int[] {1, 1, 1, 1})) {
            throw new AssertionError("Overlapping sorted-set mixins changed predicate execution");
        }
        var list = new ca.spottedleaf.moonrise.common.list.ReferenceList<String>();
        String[] keys = new String[12];
        for (int i = 0; i < keys.length; ++i) {
            keys[i] = new String("equal but distinct");
            if (!list.add(keys[i]) || list.add(keys[i]) || !list.contains(keys[i]) || list.size() != i + 1) {
                throw new AssertionError("Reference list identity " + i);
            }
            var copy = list.copy();
            if (!copy.remove(keys[0]) || copy.remove(keys[0]) || !list.contains(keys[0]) || copy.size() != i) {
                throw new AssertionError("Reference list copy " + i);
            }
            if (i != 0 && (copy.getUnchecked(0) != keys[i] || !copy.remove(keys[i]))) {
                throw new AssertionError("Reference list swap " + i);
            }
            copy.clear();
            if (!copy.add(keys[0]) || copy.size() != 1) throw new AssertionError("Reference list reuse");
        }
        list.clear();
        for (var key : keys) if (list.contains(key)) throw new AssertionError("Stale reference");
        mark("LIST");
    }

    private void storage(ServerLevel level) {
        probedLevel = level;
        RegionCacheTest.verify(level);
        mark("CACHE_LIMIT");
        SectionStorageTest.verify(level, WRITE);
        mark("SECTION_IO");
        RegionCacheTest.workers(level, WRITE);
        mark("WORKER_IO");
        RegionCacheTest.closing(level);
        mark("CLOSE_IO");
        regionFailure(level);
        // A separate region, outside the terrain workload. The sentinel lives for this test only.
        var pos = new ChunkPos(420, 420);
        var map = level.getChunkSource().chunkMap;
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putInt("xPos", pos.x);
        tag.putInt("zPos", pos.z);
        tag.putString("Status", "minecraft:empty");
        tag.putString("Probe", "first");
        java.util.concurrent.CompletableFuture<Void> ready;
        if (WRITE) {
            var first = map.write(pos, tag);
            var second = tag;
            second.putString("Probe", "second");
            second.putIntArray("Payload", new int[]{17, 91});
            ready = map.write(pos, second);
            second.putString("Probe", "mutated by caller");
            second.getIntArray("Payload")[0] = 37;
            first.cancel(false); // Must not cancel a newer coalesced write.
            ready = ready.thenRun(() -> {
                // Synchronous work inside a public completion must not block the region queue.
                var neighbour = new ChunkPos(pos.x + 1, pos.z);
                var other = second.copy();
                other.putInt("xPos", neighbour.x);
                map.write(neighbour, other).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
                if (map.read(neighbour).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join().isEmpty()) {
                    throw new AssertionError("Reentrant region write missing");
                }
            });
        } else {
            ready = java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        var visitor = new net.minecraft.nbt.visitors.CollectFields(
                new net.minecraft.nbt.visitors.FieldSelector(net.minecraft.nbt.StringTag.TYPE, "Probe"));
        ready.thenCompose(unused -> {
            var a = map.read(pos);
            var cancelled = map.read(pos);
            var b = map.read(pos);
            cancelled.cancel(false);
            return a.thenCombine(b, (first, second) -> {
                var tagA = first.orElseThrow();
                var tagB = second.orElseThrow();
                tagA.putString("Probe", "mutated");
                tagA.getIntArray("Payload")[0] = 9;
                if (!"second".equals(tagB.getString("Probe")) || tagB.getIntArray("Payload")[0] != 17) {
                    throw new AssertionError("Concurrent readers shared mutable NBT");
                }
                return tagB;
            });
        }).thenCompose(unused -> map.chunkScanner().scanChunk(pos, visitor))
                .whenComplete((unused, failure) -> {
                    if (failure != null) mark("FAIL region " + failure);
                    else if (visitor.getResult() instanceof net.minecraft.nbt.CompoundTag loaded
                            && "second".equals(loaded.getString("Probe"))) mark("IO");
                    else mark("FAIL stale region data");
                });
    }

    private void verifyTicketOwners(ServerLevel level) {
        var distance = level.getChunkSource().chunkMap.distanceManager;
        var pos = new ChunkPos(64, 64);
        var type = net.minecraft.server.level.TicketType.POST_TELEPORT;
        if (level.getChunk(FAULT_POS.x, FAULT_POS.z) == null || !faultInjected
                || level.getChunk(FAULT_POS.x + 1, FAULT_POS.z) == null) mark("FAIL ticket propagation stopped");
        else mark("TICKET_RECOVER");
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 1000; ++i) {
                if (!distance.addRegionTicketAtDistance(type, pos, 2, -291, true)
                        || !distance.removeRegionTicketAtDistance(type, pos, 2, -291, true)) {
                    throw new AssertionError("Off-thread ticket state diverged at " + i);
                }
            }
            distance.addRegionTicketAtDistance(type, pos, 2, -291, true);
        })
                .orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        if (!distance.shouldForceTicks(pos.toLong())) mark("FAIL stale off-thread addition");
        java.util.concurrent.CompletableFuture.runAsync(() -> distance.removeRegionTicketAtDistance(type, pos, 2, -291, true))
                .orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        if (distance.shouldForceTicks(pos.toLong())) mark("FAIL stale off-thread removal");
        for (boolean ticking : new boolean[] {false, true}) {
            BlockPos original = new BlockPos(-501, 51, 713);
            var cursor = original.mutable();
            if (!CONTROLLER.forceChunk(level, cursor, pos.x, pos.z, true, ticking)) throw new AssertionError("Owner admission");
            cursor.set(33, 71, -904);
            if (CONTROLLER.forceChunk(level, original, pos.x, pos.z, true, ticking)
                    || !CONTROLLER.forceChunk(level, original, pos.x, pos.z, false, ticking)
                    || CONTROLLER.forceChunk(level, cursor, pos.x, pos.z, false, ticking)
                    || distance.shouldForceTicks(pos.toLong())) throw new AssertionError("Mutable owner changed a held ticket");
        }
        if (CONTROLLER.forceChunk(level, POS, REENTRANT.x, REENTRANT.z, true, true)
                || !controllerReleased || distance.shouldForceTicks(REENTRANT.toLong())) {
            mark("FAIL forced chunk survived withdrawal in load event");
        } else mark("OWNERS");
    }

    private static int randomPositionState(ServerLevel level) {
        // The two consecutive low nibbles uniquely identify the low six
        // generator bits. The period is 32, greater than the height in sections.
        int a = level.getBlockRandomPos(0, 0, 0, 15).getX();
        int b = level.getBlockRandomPos(0, 0, 0, 15).getX();
        for (int low = 0; low < 4; ++low) {
            int state = ((a << 2 | low) * 3 + 1013904223) & 63;
            if (state >> 2 == b) return state;
        }
        throw new AssertionError("Unexpected random position generator");
    }

    private static void assertTickDraws(ServerLevel level, LevelChunk chunk, int draws) {
        int expected = randomPositionState(level);
        level.tickChunk(chunk, 1);
        for (int i = 0; i < draws + 2; ++i) expected = (expected * 3 + 1013904223) & 63;
        int actual = randomPositionState(level);
        if (actual != expected) throw new AssertionError("Incorrect number of section draws, expected " + draws
                + " state=" + expected + " actual=" + actual);
    }

    private static int completedSquares(long bits) {
        for (int radius = 0; radius <= 2; ++radius) {
            for (int dz = -radius; dz <= radius; ++dz) {
                for (int dx = -radius; dx <= radius; ++dx) {
                    if ((bits & (1L << (12 + dx + 5 * dz))) == 0L) return radius;
                }
            }
        }
        return 3;
    }

    private static void verifyNeighbourTransitions() {
        try {
            var owner = ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder.class;
            var test = owner.getDeclaredMethod("youer$completeSquare", long.class, int.class);
            test.setAccessible(true);
            var random = new java.util.Random(417109);
            int[] order = java.util.stream.IntStream.range(0, 25).toArray();
            for (int round = 0; round < 1024; ++round) {
                long bits = 0L;
                for (int dir = 0; dir < 2; ++dir) {
                    int changes = 0;
                    for (int i = 24; i >= 0; --i) {
                        int n = random.nextInt(i + 1);
                        int idx = order[n];
                        order[n] = order[i];
                        order[i] = idx;
                        long after = bits ^ 1L << idx;
                        boolean changed = (boolean)test.invoke(null, bits | after, idx);
                        if (changed != (completedSquares(bits) != completedSquares(after))) {
                            throw new AssertionError("Wrong neighbour transition " + bits + " bit " + idx);
                        }
                        if (changed) ++changes;
                        bits = after;
                    }
                    if (changes < 1 || changes > 3) throw new AssertionError("Status changes " + changes);
                }
            }
            mark("SQUARES");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void verifyLoadStages(ServerLevel level) {
        final int x = 104, z = 82;
        if (WRITE) {
            level.getChunk(x, z);
            return;
        }
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        var stages = java.util.List.of(ChunkStatus.STRUCTURE_REFERENCES, ChunkStatus.BIOMES, ChunkStatus.NOISE,
                ChunkStatus.SURFACE, ChunkStatus.CARVERS, ChunkStatus.FEATURES, ChunkStatus.LIGHT, ChunkStatus.FULL);
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<ChunkStatus, Boolean>());
        for (var status : stages) {
            scheduler.scheduleChunkLoad(x, z, status, true, ca.spottedleaf.concurrentutil.util.Priority.NORMAL, chunk -> {
                if (!level.getServer().isSameThread() || chunk == null || !chunk.getPersistedStatus().isOrAfter(ChunkStatus.FULL)
                        || chunk.getPos().x != x || chunk.getPos().z != z || !seen.add(status)) {
                    mark("FAIL saved load callback " + status);
                    return;
                }
                if (seen.size() == stages.size()) {
                    var holder = scheduler.chunkHolderManager.getChunkHolder(x, z);
                    mark(holder != null && stages.stream().allMatch(step -> holder.getChunkIfPresentUnchecked(step) != null)
                            ? "LOAD_STAGES" : "FAIL missing intermediate completion");
                }
            });
        }
    }

    private static BlockPos expectedDraw(LevelChunk chunk, int section, int state) {
        int bits = state >> 2;
        return new BlockPos(chunk.getPos().getMinBlockX() + (bits & 15),
                (chunk.getSectionYFromSectionIndex(section) << 4) + (bits >> 16 & 15),
                chunk.getPos().getMinBlockZ() + (bits >> 8 & 15));
    }

    private static void checkRandomPositions(ServerLevel level, BlockState dual) {
        var outer = new LevelChunk(level, new ChunkPos(-304, 202));
        var nested = new LevelChunk(level, new ChunkPos(306, -202));
        var fluidOnly = VALVE.get().defaultBlockState();
        for (int i = 0; i < 4096; ++i) {
            outer.getSections()[1].setBlockState(i & 15, i >> 8, i >> 4 & 15, dual, false);
            nested.getSections()[8].setBlockState(i & 15, i >> 8, i >> 4 & 15, fluidOnly, false);
        }
        try {
            var sequence = Level.class.getDeclaredField("randValue");
            sequence.setAccessible(true);
            int state = sequence.getInt(level);
            recordedTicks = new java.util.ArrayList<>();
            onRandomTick = () -> level.tickChunk(nested, 1);
            level.tickChunk(outer, 64);
            if (recordedTicks.size() != 129) throw new AssertionError("Block/fluid draws " + recordedTicks.size());
            int cursor = 0;
            for (int i = 0; i < 64; ++i) {
                state = state * 3 + 1013904223;
                var block = recordedTicks.get(cursor++);
                if (block.getClass() != BlockPos.class || !block.equals(expectedDraw(outer, 1, state))) {
                    throw new AssertionError("Incorrect or mutable outer draw " + i + " at " + block);
                }
                if (i == 0) {
                    state = state * 3 + 1013904223;
                    var inner = recordedTicks.get(cursor++);
                    if (inner.getClass() != BlockPos.class || !inner.equals(expectedDraw(nested, 8, state))) {
                        throw new AssertionError("Incorrect nested fluid position " + inner);
                    }
                }
                if (block != recordedTicks.get(cursor++)) throw new AssertionError("Split block/fluid position");
            }
            if (sequence.getInt(level) != state) throw new AssertionError("Random tick sequence changed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            recordedTicks = null;
            onRandomTick = null;
        }
    }

    private static void tickSections(ServerLevel level) {
        var config = level.paperConfig().environment;
        boolean snow = config.disableIceAndSnow, thunder = config.disableThunder;
        config.disableIceAndSnow = config.disableThunder = true;
        try {
            var a = new LevelChunk(level, new ChunkPos(-304, 201));
            var b = new LevelChunk(level, new ChunkPos(-303, 201));
            var first = a.getSections()[1];
            var high = a.getSections()[15];
            var water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
            var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            var ticker = TICKER.get().defaultBlockState();
            assertTickDraws(level, a, 0);
            assertTickDraws(level, a, 0);
            first.setBlockState(0, 0, 0, water);
            assertTickDraws(level, a, 1);
            first.setBlockState(0, 0, 0, air);
            assertTickDraws(level, a, 0);
            first.getStates().set(0, 0, 0, ticker);
            first.recalcBlockCounts();
            assertTickDraws(level, a, 1);
            first.setBlockState(0, 0, 0, air);
            assertTickDraws(level, a, 0);

            // The same idle object can be visible in two slots. A mutation
            // must be observed by both chunks, even after direct replacement.
            assertTickDraws(level, b, 0);
            b.getSections()[5] = first;
            assertTickDraws(level, b, 0);
            first.setBlockState(0, 0, 0, water, false);
            assertTickDraws(level, a, 1);
            assertTickDraws(level, b, 1);
            first.setBlockState(0, 0, 0, air);
            assertTickDraws(level, b, 0);
            assertTickDraws(level, a, 0);
            var active = b.getSections()[2];
            for (int i = 0; i < 4096; ++i) active.setBlockState(i & 15, i >> 8, i >> 4 & 15, ticker, false);
            a.getSections()[1] = active;
            onRandomTick = () -> high.setBlockState(0, 0, 0, water);
            assertTickDraws(level, a, 2);
            if (onRandomTick != null) throw new AssertionError("Skipped replacement or same-tick activation");
            checkRandomPositions(level, ticker);
            mark("TICK_DRAWS");
        } finally {
            onRandomTick = null;
            config.disableIceAndSnow = snow;
            config.disableThunder = thunder;
        }
    }

    private static void dynamicFluid(ServerLevel level, BlockPos at) {
        var valve = VALVE.get().defaultBlockState();
        var fluid = WIDE.get();
        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        try {
            level.setBlock(at.west(), valve, 18);
            level.setBlock(at.east(), valve, 18);
            level.setBlock(at.below(), stone, 18);
            fluid.check(level, at, true, 2);
            level.setBlock(at.east().below(), stone, 18);
            fluid.check(level, at, false, 1);
            level.setBlock(at.east().below(), air, 18);
            fluid.check(level, at, true, 2);

            // Register from inside the hook. The current result must be
            // observable, with exactly one invocation of the fluid hook.
            java.util.function.Consumer<CreateFluidSourceEvent> deny = event -> event.setCanConvert(false);
            if (WRITE) {
                fluid.onCheck = () -> NeoForge.EVENT_BUS.addListener(deny);
                fluid.calls = 0;
                try {
                    if (EventHooks.canCreateFluidSource(level, at.west(), valve) || fluid.calls != 1) {
                        throw new AssertionError("Missed or repeated the registering hook");
                    }
                } finally {
                    NeoForge.EVENT_BUS.unregister(deny);
                    fluid.onCheck = null;
                }
                fluid.check(level, at, true, 2);
            }
            var observed = new java.util.ArrayList<BlockPos>();
            var expected = new java.util.ArrayList<BlockPos>();
            for (var dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                if (dir.getStepX() != 0) expected.add(at.relative(dir));
            }
            java.util.function.Consumer<CreateFluidSourceEvent> changeNext = event -> {
                if (!expected.contains(event.getPos())) return;
                observed.add(event.getPos());
                if (observed.size() == 1) {
                    // Evict the same coordinate slots while the first callback
                    // is still using its position and change the next shape.
                    fluid.visit(level, at.offset(8, 5, 2)); // 8 + 5 * 400 + 2 * 20 = 2048
                    level.setBlock(expected.get(1).below(), stone, 18);
                }
            };
            NeoForge.EVENT_BUS.addListener(changeNext);
            try {
                fluid.check(level, at, false, 1);
                if (!observed.equals(expected.subList(0, 1)) || observed.getFirst().getClass() != BlockPos.class) {
                    throw new AssertionError("Fluid event changed order or position " + observed);
                }
            } finally {
                NeoForge.EVENT_BUS.unregister(changeNext);
                level.setBlock(expected.get(1).below(), air, 18);
            }
            fluid.check(level, at, true, 2);
            level.setBlock(at.west(), air, 18);
            level.setBlock(at.east(), air, 18);
            level.setBlock(at, valve, 18);
            for (int x = -2; x <= 2; ++x) for (int z = -2; z <= 2; ++z) {
                level.setBlock(at.offset(x, -1, z), x == 0 && z == 0 ? air : stone, 18);
            }
            fluid.checkSpread(level, at);
            mark("DYNAMIC_SHAPE");
        } finally {
            level.setBlock(at, air, 18);
            level.setBlock(at.west(), air, 18);
            level.setBlock(at.east(), air, 18);
            for (int x = -2; x <= 2; ++x) for (int z = -2; z <= 2; ++z) {
                level.setBlock(at.offset(x, -1, z), air, 18);
            }
        }
    }

    private int fluidMode, fluidChecks;

    public static final class TickActor extends net.minecraft.world.entity.decoration.ArmorStand {
        int calls;
        private EquipmentSlot[] order;
        private ItemStack held;
        private int slotReads, effects;
        private int sharedChanges, syncChanges;

        @Override public void onSyncedDataUpdated(net.minecraft.network.syncher.EntityDataAccessor<?> key) {
            ++syncChanges;
            if (key == DATA_SHARED_FLAGS_ID) ++sharedChanges;
            super.onSyncedDataUpdated(key);
        }

        private void checkFrequentAttributes() {
            var oxygen = net.minecraft.world.entity.ai.attributes.Attributes.OXYGEN_BONUS;
            var speed = net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED;
            var attributes = this.getAttributes();
            var air = this.getAttribute(oxygen);
            var movement = this.getAttribute(speed);
            var expected = net.minecraft.util.RandomSource.create(417109L);
            this.random.setSeed(417109L);
            for (int i = 0; i < 2048; ++i) {
                double bonus = i % 4;
                air.setBaseValue(bonus);
                movement.setBaseValue(0.1D * (i % 7));
                int cost = bonus > 0 && expected.nextDouble() >= 1.0 / (bonus + 1.0) ? 0 : 1;
                if (this.decreaseAirSupply(100) != 100 - cost || this.getAttribute(oxygen) != air
                        || this.getAttribute(speed) != movement || this.getAttributeValue(oxygen) != bonus
                        || this.getAttributeValue(speed) != movement.getValue()) throw new AssertionError("Attribute drift " + i);
            }
            if (this.random.nextLong() != expected.nextLong()) throw new AssertionError("Breathing changed RNG order");
            var alias = net.neoforged.neoforge.registries.DeferredHolder.create(oxygen.unwrapKey().orElseThrow());
            attributes.registerAttribute(alias);
            if (this.getAttribute(oxygen).getValue() != attributes.getValue(oxygen)) throw new AssertionError("Alias replacement");
            attributes.registerAttribute(oxygen);
            attributes.registerAttribute(speed);
            if (air == this.getAttribute(oxygen) || movement == this.getAttribute(speed)) throw new AssertionError("Stale instance");
            for (int value : new int[]{0, 0, 3, 3, 137, 137, 512, 0}) {
                int changes = syncChanges + (this.getTicksFrozen() == value ? 0 : 1);
                this.setTicksFrozen(value);
                if (this.getTicksFrozen() != value || syncChanges != changes) throw new AssertionError("Frozen ticks " + value);
            }
        }

        private void checkSharedFlags() {
            int original = this.entityData.get(DATA_SHARED_FLAGS_ID) & 255;
            int bits = original;
            var random = new java.util.Random(417109L);
            for (int i = 0; i < 2048; ++i) {
                int bit = random.nextInt(8);
                boolean on = random.nextBoolean();
                int expected = on ? bits | (1 << bit) : bits & ~(1 << bit);
                int before = sharedChanges;
                setSharedFlag(bit, on);
                setSharedFlag(bit, on);
                if (sharedChanges != before + (expected == bits ? 0 : 1)
                        || (this.entityData.get(DATA_SHARED_FLAGS_ID) & 255) != expected) {
                    throw new AssertionError("Wrong shared bit publication " + bit);
                }
                bits = expected;
            }
            this.entityData.set(DATA_SHARED_FLAGS_ID, (byte)original);
        }

        @Override public ItemStack getItemBySlot(EquipmentSlot slot) {
            if (order == null) return super.getItemBySlot(slot);
            if (slot != order[slotReads++]) throw new AssertionError("Equipment iteration order");
            return slotReads == 1 || (slotReads == 2 && effects == 1) ? held : ItemStack.EMPTY;
        }

        void checkEquipment(ServerLevel level) {
            EquipmentProbe probe = EQUIPMENT.get();
            held = new ItemStack(probe);
            order = EquipmentSlot.values();
            probe.onLookup = () -> ++effects;
            try {
                EnchantmentHelper.tickEffects(level, this);
                if (effects != 2 || slotReads != order.length) throw new AssertionError("Dynamic enchantment lookup " + effects);
                held = ItemStack.EMPTY;
                slotReads = 0;
                EnchantmentHelper.tickEffects(level, this);
                if (effects != 2 || slotReads != order.length) throw new AssertionError("Empty equipment lookup");
            } finally {
                order = null;
                probe.onLookup = null;
            }
            TickActor actor = new TickActor(level);
            int[] seen = new int[2];
            java.util.function.Consumer<net.neoforged.neoforge.event.entity.living.LivingEquipmentChangeEvent> changed = event -> {
                if (event.getEntity() == actor && event.getSlot() == EquipmentSlot.HEAD) ++seen[0];
            };
            NeoForge.EVENT_BUS.addListener(changed);
            try {
                actor.setItemSlot(EquipmentSlot.HEAD, new ItemStack(net.minecraft.world.item.Items.GOLDEN_HELMET));
                actor.detectEquipmentUpdates();
                actor.setItemSlot(EquipmentSlot.HEAD, new ItemStack(net.minecraft.world.item.Items.DIAMOND_HELMET), true);
                actor.detectEquipmentUpdates();
                actor.detectEquipmentUpdates();
                actor.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(probe));
                probe.onLookup = () -> {
                    if (StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                            frame.getClassName().equals(EnchantmentHelper.class.getName()) && frame.getMethodName().equals("tickEffects")))) {
                        ++seen[1];
                    }
                };
                actor.baseTick();
            } finally {
                probe.onLookup = null;
                NeoForge.EVENT_BUS.unregister(changed);
            }
            if (seen[0] != 2 || seen[1] != 1) throw new AssertionError("Equipment changes / dynamic enchantment ticks "
                    + java.util.Arrays.toString(seen));
            mark("EQUIPMENT");
        }


        TickActor(ServerLevel level) {
            super(level, POS.getX() + 0.5D, POS.getY() + 20, POS.getZ() + 0.5D);
        }

        BlockPos ground(float offset) {
            return this.getOnPos(offset);
        }

        @Override public void tick() {
            ++calls;
        }
    }

    public static final class TickListener {
        final TickActor actor;
        int before, after, breaths;
        final java.util.function.Consumer<EntityTickEvent.Post> post = this::after;
        final AfterListener annotated = new AfterListener();

        TickListener(TickActor actor) {
            this.actor = actor;
        }

        public final class AfterListener {
            @net.neoforged.bus.api.SubscribeEvent
            public void observe(EntityTickEvent.Post event) {
                after(event);
            }
        }

        @net.neoforged.bus.api.SubscribeEvent
        public void before(EntityTickEvent.Pre event) {
            if (event.getEntity() != actor) return;
            if (++before == 1) {
                if (WRITE) NeoForge.EVENT_BUS.addListener(post);
                else NeoForge.EVENT_BUS.register(annotated);
            } else if (before == 2) {
                event.setCanceled(true);
            }
        }

        void after(EntityTickEvent.Post event) {
            if (event.getEntity() == actor) ++after;
        }

        @net.neoforged.bus.api.SubscribeEvent
        public void breathe(LivingBreatheEvent event) {
            if (event.getEntity() != actor) return;
            if (++breaths == 1) {
                if (event.getConsumeAirAmount() != 0 || event.getRefillAirAmount() != 0) {
                    throw new AssertionError("Invalid default air clamping");
                }
                event.setCanBreathe(false);
                event.setConsumeAirAmount(9);
            } else {
                event.setCanBreathe(true);
                event.setRefillAirAmount(5);
            }
        }
    }

    private void checkEntityListeners(ServerLevel level) {
        TickActor sample = new TickActor(level);
        new TickActor(level).checkFrequentAttributes();
        sample.checkSharedFlags();
        sample.checkEquipment(level);
        var retained = new java.util.ArrayList<BlockPos>();
        var expected = new java.util.ArrayList<BlockPos>();
        for (double x : new double[] { -16.001, -16.0, -0.001, 0.0, 0.99999, 1.0, 18.5 }) {
            for (double y : new double[] { -1.0D, -0.999999D, 42.0D, 42.2D, 42.5000001D, 42.99D }) {
                sample.setPos(x, y, -x);
                for (float offset : new float[] { 1.0E-5F, 0.2F, 0.5F, 0.50001F, -0.25F }) {
                    BlockPos actual = sample.ground(offset);
                    if (actual.getClass() != BlockPos.class || actual != sample.ground(offset)) {
                        throw new AssertionError("Expected stable immutable ground coordinates");
                    }
                    retained.add(actual);
                    expected.add(BlockPos.containing(sample.getX(), sample.getY() - (double)offset, sample.getZ()));
                }
            }
        }
        if (!expected.equals(retained)) throw new AssertionError("Stale ground position");
        TickActor actor = new TickActor(level);
        actor.setAirSupply(114);
        CommonHooks.onLivingBreathe(actor, -5, -4);
        level.tickNonPassenger(actor);
        if (actor.calls != 1 || actor.getAirSupply() != 114) throw new AssertionError("Unobserved tick or breath failed");
        TickListener observer = new TickListener(actor);
        java.util.function.Consumer<EntityTickEvent.Pre> pre = observer::before;
        java.util.function.Consumer<LivingBreatheEvent> breath = observer::breathe;
        var bus = NeoForge.EVENT_BUS;
        if (WRITE) {
            bus.addListener(pre);
            bus.addListener(breath);
        } else {
            bus.register(observer);
        }
        try {
            level.tickNonPassenger(actor);
            if (actor.calls != 2 || observer.after != 1) throw new AssertionError("Missed Post registered during Pre");
            actor.rideTick();
            if (actor.calls != 2 || observer.after != 1) throw new AssertionError("Canceled passenger tick ran");
            actor.rideTick();
            if (actor.calls != 3 || observer.before != 3 || observer.after != 2) throw new AssertionError("Wrong tick event order");
            CommonHooks.onLivingBreathe(actor, -1, -2);
            if (actor.getAirSupply() != 105) throw new AssertionError("Ignored custom air consumption");
            CommonHooks.onLivingBreathe(actor, 0, 0);
            if (actor.getAirSupply() != 110) throw new AssertionError("Ignored custom air refill");
        } finally {
            if (observer.before > 0) bus.unregister(WRITE ? observer.post : observer.annotated);
            if (WRITE) {
                bus.unregister(pre);
                bus.unregister(breath);
            } else bus.unregister(observer);
        }
        level.tickNonPassenger(actor);
        CommonHooks.onLivingBreathe(actor, 0, 1);
        if (actor.calls != 4 || actor.getAirSupply() != 111 || observer.before != 3
                || observer.after != 2 || observer.breaths != 2) throw new AssertionError("Stale tick or breath subscriber");
        mark("ENTITY_LISTENERS");
    }

    public final class FluidListener {
        @net.neoforged.bus.api.SubscribeEvent
        public void onSource(CreateFluidSourceEvent event) {
            var pos = event.getPos();
            if (fluidMode != 0 && pos.getZ() == 344 && pos.getY() == 131 && Math.abs(pos.getX() + 177) == 1) {
                ++fluidChecks;
                if (fluidMode == 1) event.setCanConvert(false);
                if (fluidMode == 3) event.setCanConvert(!event.getVanillaResult());
            }
        }
    }

    private static void fluidStates() {
        var fluid = WIDE.get();
        try {
            for (int i = 0; i < 128; ++i) {
                fluid.choice = i % 3;
                boolean falling = (i & 1) == 1;
                int amount = ((i >> 1) & 7) + 1;
                var source = fluid.getSource().defaultFluidState().setValue(net.minecraft.world.level.material.FlowingFluid.FALLING, falling);
                var flow = fluid.getFlowing().defaultFluidState().setValue(net.minecraft.world.level.material.FlowingFluid.LEVEL, amount)
                        .setValue(net.minecraft.world.level.material.FlowingFluid.FALLING, falling);
                if (fluid.getSource(falling) != source || fluid.getFlowing(amount, falling) != flow) {
                    throw new AssertionError("Cached fluid state ignored provider or level " + i);
                }
            }
            for (int invalid : new int[]{0, 9}) {
                try {
                    fluid.getFlowing(invalid, false);
                    throw new AssertionError("Accepted invalid amount " + invalid);
                } catch (IllegalArgumentException expected) {}
            }
        } finally {
            fluid.choice = 0;
        }
    }

    private void checkFluids(ServerLevel level) {
        fluidStates();
        // Put two sources across a chunk boundary. Force a single synchronous
        // fluid tick per case to keep other scheduled updates out of the assertions.
        BlockPos at = new BlockPos(-177, 131, 344);
        var water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        var lava = net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState();
        var annotated = new FluidListener();
        java.util.function.Consumer<CreateFluidSourceEvent> lambda = annotated::onSource;
        if (!EventHooks.canCreateFluidSource(level, at.west(), water)
                || EventHooks.canCreateFluidSource(level, at.east(), lava)) {
            throw new AssertionError("Wrong baseline before subscriber registration");
        }
        dynamicFluid(level, at.above(20));
        if (!WRITE) NeoForge.EVENT_BUS.register(annotated);
        else NeoForge.EVENT_BUS.addListener(lambda);
        try {
            fluidMode = 3;
            if (EventHooks.canCreateFluidSource(level, at.west(), water)
                    || !EventHooks.canCreateFluidSource(level, at.east(), lava) || fluidChecks != 2) {
                throw new AssertionError("Dynamically registered subscriber did not see both vanilla results");
            }
            fluidChecks = 0;
            fluidMode = 0;
            for (var pos : java.util.List.of(at.below(), at.west().below(), at.east().below(), at.north(), at.south())) {
                level.setBlock(pos, stone, 18);
            }
            level.setBlock(at.west(), water, 18);
            level.setBlock(at.east(), water, 18);
            var flowing = water.setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 1);
            level.setBlock(at, flowing, 18);
            fluidMode = 1;
            level.getFluidState(at).tick(level, at);
            if (level.getFluidState(at).isSource() || fluidChecks < 2) throw new AssertionError("Skipped mod source veto");
            fluidMode = 2;
            System.setProperty("youer.probe.liquid", "deny");
            level.getFluidState(at).tick(level, at);
            if (level.getBlockState(at) != flowing) throw new AssertionError("Ignored Bukkit change veto");
            System.setProperty("youer.probe.liquid", "edit");
            level.getFluidState(at).tick(level, at);
            if (level.getBlockState(at) != water.setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 2)) {
                throw new AssertionError("Ignored Bukkit fluid level edit");
            }
            fluidMode = 0;
            System.setProperty("youer.probe.liquid", "drop");
            BlockPos above = at.above(7);
            level.setBlock(above, water, 18);
            level.getFluidState(above).tick(level, above);
            if (!level.getBlockState(above.below()).isAir()) throw new AssertionError("Ignored downward flow veto");
        } finally {
            NeoForge.EVENT_BUS.unregister(WRITE ? lambda : annotated);
            fluidMode = 0;
            System.clearProperty("youer.probe.liquid");
            for (var pos : java.util.List.of(at, at.west(), at.east(), at.below(), at.west().below(), at.east().below(),
                    at.north(), at.south(), at.above(7))) level.setBlock(pos, air, 18);
        }
        fluidMode = 3;
        int previous = fluidChecks;
        if (!EventHooks.canCreateFluidSource(level, at.west(), water)
                || EventHooks.canCreateFluidSource(level, at.east(), lava) || previous != fluidChecks) {
            throw new AssertionError("Removed subscriber still active");
        }
        fluidMode = 0;
        mark("FLUID");
    }

    private void checkLightCopies(ServerLevel level) {
        var light = new ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray();
        light.set(42, 13);
        if (!light.updateVisible() || light.getVisible(42) != 13) throw new AssertionError("First publication");
        var packet = light.toVanillaNibble();
        var stable = light.getSaveState();
        for (int i = 0; i < 128; ++i) {
            var other = new ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray();
            other.setFull();
            other.updateVisible();
            int old = light.getVisible(42);
            light.set(42, i & 15);
            if (light.getVisible(42) != old) throw new AssertionError("Partial publication");
            light.updateVisible();
            if (light.getVisible(42) != (i & 15) || other.getVisible(42) != 15) throw new AssertionError("Aliased light layer");
        }
        light.setNull();
        light.updateVisible();
        light.setZero();
        light.updateVisible();
        if (light.getSaveState().data != null || (packet.getData()[21] & 15) != 13 || (stable.data[21] & 15) != 13) {
            throw new AssertionError("Light snapshots were not isolated");
        }
        var tag = new CompoundTag();
        tag.putString("Status", "minecraft:full");
        tag.putBoolean("isLightOn", false);
        tag.putInt("starlight.light_version", 9);
        var sections = new net.minecraft.nbt.ListTag();
        tag.put("sections", sections);
        var first = new CompoundTag();
        first.putByte("Y", (byte)0);
        first.putInt("starlight.blocklight_state", 2);
        first.putByteArray("BlockLight", stable.data);
        sections.add(first);
        var tail = new CompoundTag();
        tail.putByte("Y", (byte)127);
        sections.add(tail);
        var sample = new LevelChunk(level, new ChunkPos(-930, 201));
        var view = (ca.spottedleaf.moonrise.patches.starlight.chunk.StarlightChunk)(Object)sample;
        int count = ca.spottedleaf.moonrise.common.util.WorldUtil.getTotalLightSections(level);
        if (java.util.Arrays.stream(view.youer$copyForLightLoad(false, count)).anyMatch(java.util.Objects::nonNull)
                || java.util.Arrays.stream(view.youer$copyForLightLoad(true, count)).anyMatch(java.util.Objects::nonNull)) {
            throw new AssertionError("Fresh chunk eagerly allocated light layers");
        }
        try (var readers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new java.util.concurrent.CompletableFuture<Void>();
            var reads = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Object[]>>();
            for (int i = 0; i < 16; ++i) {
                reads.add(start.thenApplyAsync(unused -> new Object[] {
                        view.starlight$getBlockNibbles(), view.starlight$getSkyNibbles()}, readers));
            }
            start.complete(null);
            for (var read : reads) {
                var layers = read.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
                if (layers[0] != view.starlight$getBlockNibbles() || layers[1] != view.starlight$getSkyNibbles()
                        || layers[0] == layers[1]) throw new AssertionError("Racing first light read split layers");
            }
        }
        var empty = view.starlight$getBlockNibbles();
        int y = -ca.spottedleaf.moonrise.common.util.WorldUtil.getMinLightSection(level);
        var emptySky = view.starlight$getSkyNibbles();
        for (int malformed = 0; malformed < 11; ++malformed) {
            tail.putByte("Y", (byte)1);
            switch (malformed) {
                case 0 -> tail.putByte("Y", (byte)127);
                case 1 -> tail.remove("Y");
                case 2 -> tail.putInt("Y", 1);
                case 3 -> tail.putByte("Y", (byte)0);
                case 4 -> tail.putString("BlockLight", "invalid");
                case 5 -> tail.putString("starlight.blocklight_state", "invalid");
                case 6 -> tail.putString("SkyLight", "invalid");
                case 7 -> tail.putLong("starlight.skylight_state", 0);
                case 8 -> tail.putByteArray("SkyLight", new byte[2047]);
                case 9 -> tag.putInt("isLightOn", 1);
                case 10 -> tag.putByte("starlight.light_version", (byte)9);
            }
            ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.loadLightHook(level, sample.getPos(), tag, sample);
            if (sample.isLightCorrect() || empty != view.starlight$getBlockNibbles()
                    || emptySky != view.starlight$getSkyNibbles() || empty[y].getVisible(42) != 0) {
                throw new AssertionError("Malformed tail exposed partial light " + malformed);
            }
            for (String key : java.util.List.of("BlockLight", "SkyLight", "starlight.blocklight_state", "starlight.skylight_state")) {
                tail.remove(key);
            }
            tag.putBoolean("isLightOn", false);
            tag.putInt("starlight.light_version", 9);
        }
        ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.loadLightHook(level, sample.getPos(), tag, sample);
        stable.data[21] = 0;
        var restored = view.starlight$getBlockNibbles();
        if (!sample.isLightCorrect() || restored[y].getVisible(42) != 13 || empty[y] == restored[y]
                || empty[y + 1] != restored[y + 1]) throw new AssertionError("Invalid light ownership");
        // A live packet can be retained or edited by a plugin. Check isolation
        // from the active lamp, other packets and a non-Starlight reader.
        var engine = level.getChunkSource().getLightEngine();
        var lamp = coldLamp(COLD_LIGHT_X);
        int index = (lamp.getY() >> 4) - engine.getMinLightSection();
        var mask = new java.util.BitSet();
        mask.set(index);
        var position = new ChunkPos(lamp);
        var firstPacket = new net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData(
                position, engine, new java.util.BitSet(), mask);
        if (!firstPacket.getBlockYMask().equals(mask) || !firstPacket.getSkyUpdates().isEmpty()) {
            throw new AssertionError("Unexpected packet masks");
        }
        byte[] bytes = firstPacket.getBlockUpdates().get(0);
        int offset = (lamp.getY() & 15) << 8 | (lamp.getZ() & 15) << 4 | (lamp.getX() & 15);
        int expected = WRITE ? 11 : 6;
        int original = bytes[offset >> 1];
        if (((original >> ((offset & 1) * 4)) & 15) != expected) throw new AssertionError("Packet omitted lamp");
        java.util.Arrays.fill(bytes, (byte)0);
        var secondPacket = new net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData(
                position, engine, new java.util.BitSet(), mask);
        if (secondPacket.getBlockUpdates().get(0)[offset >> 1] != original || level.getBrightness(LightLayer.BLOCK, lamp) != expected) {
            throw new AssertionError("Packet data escaped into a live section");
        }
        var vanilla = new net.minecraft.world.level.chunk.DataLayer();
        vanilla.getData()[0] = 91;
        var copy = ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface.youer$packetBytes(
                net.minecraft.world.level.lighting.LayerLightEventListener.DummyLightLayerEventListener.INSTANCE, vanilla);
        copy[0] = 0;
        if (vanilla.getData()[0] != 91) throw new AssertionError("Foreign reader leaked a live layer");
        mark("LIGHT_COPIES");
    }

    private static final int COLD_LIGHT_X = 252;
    private static final int VALID_COLD_X = 276;
    private volatile LevelChunk coldLightSource;

    private void checkColdMutation(ServerLevel level, int x, LevelChunk owner, boolean promote) {
        var lamp = coldLamp(x);
        var engine = level.getChunkSource().getLightEngine();
        var lighting = ((ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider)(Object)engine)
                .starlight$getLightEngine();
        var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler();
        var holders = scheduler.chunkHolderManager;
        var pos = owner.getPos();
        var priority = ca.spottedleaf.concurrentutil.util.Priority.NORMAL;
        var timeout = java.util.concurrent.TimeUnit.SECONDS;
        if (promote) {
            // Complete the LIGHT prerequisites before the radius blocker.
            scheduler.syncLoadNonFull(x, COLD_Z, ChunkStatus.INITIALIZE_LIGHT);
            for (int dz = -1; dz <= 1; ++dz) {
                for (int dx = -1; dx <= 1; ++dx) {
                    if ((dx | dz) != 0) scheduler.syncLoadNonFull(x + dx, COLD_Z + dz, ChunkStatus.EMPTY);
                }
            }
        }
        var holder = holders.getChunkHolder(x, COLD_Z);
        if (owner.isLightCorrect() == promote || holder.getChunkIfPresentUnchecked(ChunkStatus.LIGHT) != null
                || level.getBrightness(LightLayer.BLOCK, lamp.east()) != (promote ? 5 : 10)) {
            throw new AssertionError("Wrong saved light stage " + holder.getLastChunkCompletion());
        }
        var running = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var merged = new java.util.concurrent.CompletableFuture<Boolean>();
        var loaded = new java.util.concurrent.CompletableFuture<net.minecraft.world.level.chunk.ChunkAccess>();
        lighting.getServerLightQueue().queueChunkLightTask(pos, () -> {
            running.countDown();
            try {
                if (!release.await(10, timeout)) mark("FAIL cold mutation timeout");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                mark("FAIL cold mutation interrupted");
            }
            return false;
        }, priority);
        try {
            if (!running.await(10, timeout)) throw new AssertionError("No cold mutation blocker");
            level.getAuxLightManager(lamp).setLightAt(lamp, 0);
            holders.processTicketUpdates();
            var tickets = holders.youer$getTicketsCopy(pos.toLong());
            if (tickets == null || tickets.stream().noneMatch(t ->
                    t.getType() == ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface.CHUNK_WORK_TICKET
                    && t.getTicketLevel() > net.minecraft.server.level.ChunkLevel.byStatus(net.minecraft.server.level.FullChunkStatus.FULL))) {
                throw new AssertionError("Auxiliary edit requested FULL " + tickets);
            }
            if (promote) {
                var joint = lighting.getServerLightQueue().queueChunkLightTask(pos, () -> false, priority);
                joint.queueOrRunTask(() -> merged.complete(owner.isLightCorrect()));
                scheduler.scheduleChunkLoad(x, COLD_Z, ChunkStatus.LIGHT, true, priority, loaded::complete);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        } finally {
            release.countDown();
        }
        engine.waitForPendingTasks(x, COLD_Z).orTimeout(10, timeout).join();
        if (promote) {
            if (!merged.orTimeout(10, timeout).join() || level.getChunk(x, COLD_Z) != owner
                    || !loaded.isDone() || loaded.join() == null || !owner.isLightCorrect()
                    || level.getBrightness(LightLayer.BLOCK, lamp) != 0) {
                throw new AssertionError("Stale emitter at concurrent LIGHT " + holder.getLastChunkCompletion());
            }
        } else if (holder.isFullChunkReady() || holder.getChunkIfPresentUnchecked(ChunkStatus.LIGHT) != null
                || !owner.isLightCorrect()) {
            throw new AssertionError("Cold edit activated saved owner " + holder.getLastChunkCompletion());
        }
        if (level.getBrightness(LightLayer.BLOCK, lamp.east()) != 0) throw new AssertionError("Stale neighbour " + pos);
        mark(promote ? "MERGED_EMITTER" : "VALID_EMITTER");
    }

    private void checkColdLight(ServerLevel level) {
        final int x = COLD_LIGHT_X;
        var lamp = coldLamp(x);
        var engine = level.getChunkSource().getLightEngine();
        if (WRITE) {
            for (int cx : new int[]{x, VALID_COLD_X}) {
                var source = coldLamp(cx);
                level.getChunk(cx, COLD_Z);
                level.getChunk(cx + 1, COLD_Z);
                level.setBlockAndUpdate(source, LAMP.get().defaultBlockState());
                level.getAuxLightManager(source).setLightAt(source, 11);
                engine.waitForPendingTasks(cx, COLD_Z).orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
                if (level.getBrightness(LightLayer.BLOCK, source.east()) != 10) throw new AssertionError("Cold lamp setup");
            }
            mark("COLD_EMITTER_SEEDED");
            return;
        }

        // Load only the neighbour. The source supplies raw state and auxiliary
        // emission for the lighting halo without acquiring a FULL ticket.
        level.getChunk(x + 1, COLD_Z);
        var holders = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler().chunkHolderManager;
        var holder = holders.getChunkHolder(x, COLD_Z);
        var owner = coldLightSource;
        if (holder == null || owner == null || owner.isLightCorrect() || holder.isFullChunkReady()
                || holder.getChunkIfPresentUnchecked(ChunkStatus.LIGHT) != null
                || !(holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY) instanceof net.minecraft.world.level.chunk.ImposterProtoChunk proxy)
                || proxy.getWrapped() != owner) {
            throw new AssertionError("Cold lamp unexpectedly promoted " + (holder == null ? null : holder.getLastChunkCompletion()));
        }
        var manager = level.getAuxLightManager(lamp);
        int before = level.getBrightness(LightLayer.BLOCK, lamp.east());
        if (manager != owner.getAuxLightManager(owner.getPos()) || manager.getLightAt(lamp) != 11 || before != 10) {
            throw new AssertionError("Cold lamp input " + before);
        }
        for (int emission : new int[]{0, 6, 12, 0, 6}) {
            manager.setLightAt(lamp, emission);
            engine.waitForPendingTasks(x, COLD_Z).orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
            int actual = level.getBrightness(LightLayer.BLOCK, lamp.east());
            if (actual != Math.max(0, emission - 1) || holder.isFullChunkReady() || owner.isLightCorrect()) {
                throw new AssertionError("Stale cold lamp " + emission + " -> " + actual + " " + holder.getLastChunkCompletion());
            }
        }
        var tickets = holders.youer$getTicketsCopy(owner.getPos().toLong());
        if (tickets != null && tickets.stream().anyMatch(t ->
                t.getType() == ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface.CHUNK_WORK_TICKET)) {
            throw new AssertionError("Cold light work ticket leaked");
        }
        checkColdMutation(level, x, owner, true);
        manager.setLightAt(lamp, 6);
        engine.waitForPendingTasks(x, COLD_Z).orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
        if (level.getChunk(x, COLD_Z) != owner || !owner.isLightCorrect()
                || level.getBrightness(LightLayer.BLOCK, lamp) != 6 || level.getBrightness(LightLayer.BLOCK, lamp.east()) != 5) {
            throw new AssertionError("Cold light lost on promotion");
        }
        level.getChunk(VALID_COLD_X + 1, COLD_Z);
        var valid = holders.getChunkHolder(VALID_COLD_X, COLD_Z);
        if (valid == null || !(valid.getChunkIfPresentUnchecked(ChunkStatus.EMPTY)
                instanceof net.minecraft.world.level.chunk.ImposterProtoChunk saved)) {
            throw new AssertionError("Missing second saved lamp");
        }
        checkColdMutation(level, VALID_COLD_X, saved.getWrapped(), false);
        mark("COLD_EMITTER");
    }

    private void checkLightSave(ServerLevel level) {
        checkLightCopies(level);
        if (WRITE) {
            LightEdges.verify(level);
            mark("EDGE_VALUES");
        }
        int x = ISOLATED_CHUNK.x, z = ISOLATED_CHUNK.z;
        // The source was repaired and saved separately on the write boot.
        // Ask for the diagonal before either of the two intervening chunks.
        if (!WRITE) {
            var diagonal = level.getChunk(x - 1, z - 1);
            int after = level.getBrightness(LightLayer.BLOCK, OLD_CORNER);
            var seen = diagonal.youer$seenLight;
            if (after != 0 || seen == null || seen.length != 8 || seen[7] == 0L) {
                throw new AssertionError("Trusted stale diagonal " + after + " " + java.util.Arrays.toString(seen));
            }
            level.getChunkSource().getLightEngine().waitForPendingTasks(x - 1, z - 1)
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
            var output = ChunkSerializer.write(level, diagonal);
            if (output.getLongArray("youer.light_neighbours").length != 8) {
                throw new AssertionError("Repaired diagonal has no observations");
            }
            long last = seen[7];
            output.getLongArray("youer.light_neighbours")[7] = 0L;
            if (seen[7] != last) throw new AssertionError("Shared light observations with a save callback");
            mark("EDGE_RESTART");
        }
        var center = level.getChunk(x, z);
        var neighbor = level.getChunk(x + 1, z);
        var engine = level.getChunkSource().getLightEngine();
        var lighting = ((ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider)(Object)engine)
                .starlight$getLightEngine();
        var section = net.minecraft.core.SectionPos.of(ISOLATED);
        if (!engine.lightOnInSection(section)
                || lighting.sectionChange(net.minecraft.core.SectionPos.of(x, lighting.minSection - 1, z), true) != null
                || lighting.sectionChange(net.minecraft.core.SectionPos.of(x, lighting.maxSection + 1, z), true) != null) {
            throw new AssertionError("Wrong server light section");
        }
        level.getChunk(x + 1, z + 1);
        if (WRITE) {
            level.getChunk(x - 1, z);
            level.getChunk(x, z - 1);
            level.getChunk(x - 1, z - 1);
            level.setBlockAndUpdate(INSET, LAMP.get().defaultBlockState());
            center.getAuxLightManager(ISOLATED_CHUNK).setLightAt(INSET, 11);
        }
        level.setBlockAndUpdate(ISOLATED, LAMP.get().defaultBlockState());
        level.setBlockAndUpdate(CORNER, LAMP.get().defaultBlockState());
        center.getAuxLightManager(ISOLATED_CHUNK).removeLightAt(CORNER);
        var timeout = java.util.concurrent.TimeUnit.SECONDS;
        engine.waitForPendingTasks(x, z).orTimeout(10, timeout).join();
        if (WRITE) {
            int before = level.getBrightness(LightLayer.BLOCK, OLD_CORNER);
            if (before != 4) throw new AssertionError("Missing diagonal fixture " + before);
            mark("EDGE_SEEDED");
        }
        var running = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var blockedTask = lighting.getServerLightQueue().queueChunkLightTask(ISOLATED_CHUNK, () -> {
            running.countDown();
            try {
                if (!release.await(10, timeout)) mark("FAIL light latch timed out");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                mark("FAIL light interrupted");
            }
            return false;
        }, ca.spottedleaf.concurrentutil.util.Priority.NORMAL);
        java.util.concurrent.CompletableFuture<?> first, delivery;
        var drained = new java.util.concurrent.CompletableFuture<Void>();
        try {
            if (!running.await(10, timeout)) throw new AssertionError("Light task did not start");
            blockedTask.queueOrRunTask(() -> { throw new IllegalStateException("injected fixture light callback failure"); });
            blockedTask.queueOrRunTask(() -> drained.complete(null));
            first = engine.waitForPendingTasks(x, z).thenRun(() ->
                    engine.waitForPendingTasks(x, z).orTimeout(5, timeout).join());
            level.getChunkSource().chunkMap.waitForLightBeforeSending(new ChunkPos(x + 1, z), 0);
            var held = SendDependencyTest.holder(level, ISOLATED_CHUNK);
            delivery = held.getSendSyncFuture();
            if (delivery.isDone() || held.getChunkToSend() != null) throw new AssertionError("Light did not hold delivery");
            if (first.isDone() || !engine.hasLightWork()
                    || ChunkSerializer.write(level, center).contains("starlight.light_version")
                    || ChunkSerializer.write(level, neighbor).contains("starlight.light_version")) {
                throw new AssertionError("In-flight lighting trusted");
            }
            // A persisted LIGHT task can report success after only checking
            // edges. Its queued updates must still run before publication.
            var combined = lighting.getServerLightQueue().queueChunkLightTask(ISOLATED_CHUNK, () -> true,
                    ca.spottedleaf.concurrentutil.util.Priority.NORMAL);
            center.getAuxLightManager(ISOLATED_CHUNK).setLightAt(ISOLATED, 4);
            if (combined != lighting.blockChange(ISOLATED)) throw new AssertionError("Missing coalesced LIGHT task");
            if (ChunkSerializer.write(level, center).contains("starlight.light_version")) {
                throw new AssertionError("Queued lighting trusted");
            }
        } catch (InterruptedException stopped) {
            throw new AssertionError(stopped);
        } finally {
            release.countDown();
        }
        first.orTimeout(10, timeout).join();
        delivery.orTimeout(10, timeout).join();
        drained.orTimeout(5, timeout).join();
        engine.waitForPendingTasks(x, z).orTimeout(10, timeout).join();
        if (level.getBrightness(LightLayer.BLOCK, ISOLATED.east()) != 3) throw new AssertionError("Missing updated light");
        var manager = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler().chunkHolderManager;
        center.setData(TOKEN, 71);
        saveStage = 1;
        var result = manager.getChunkHolder(x, z).save(false);
        if (result == null || !result.savedChunk() || result.failed() || !center.isUnsaved() || saveStage != 2
                || level.youer$saveStage != ServerLevel.SaveStage.IDLE) throw new AssertionError("Lost dirty state during recursive save");
        detachStage = 1;
        mark("PENDING_LIGHT");
    }

    private int emptyTicks;
    private TickActor alone;
    private boolean oldEmptySetting, forceAdded;
    private void emptyWorld(ServerLevel level) {
        var settings = level.paperConfig().unsupportedSettings;
        var source = level.getChunkSource();
        var pos = new ChunkPos(0, 0);
        if (emptyTicks++ == 0) {
            oldEmptySetting = settings.disableWorldTickingWhenEmpty;
            settings.disableWorldTickingWhenEmpty = true;
        }
        // Exercise the real 300-tick idle timeout with no other world owner.
        if (emptyTicks < 305) return;
        if (!level.players().isEmpty() || net.neoforged.neoforge.common.world.chunk.ForcedChunkManager.hasForcedChunks(level)) {
            throw new AssertionError("Unexpected player or persisted ticket in idle world");
        }
        var normal = net.minecraft.server.level.TicketType.PORTAL;
        var force = net.minecraft.server.level.TicketType.POST_TELEPORT;
        if (emptyTicks == 305) {
            source.addRegionTicket(normal, pos, 2, BlockPos.ZERO, false);
            return;
        }
        var manager = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getChunkTaskScheduler().chunkHolderManager;
        var holder = manager.getChunkHolder(0, 0);
        if (holder == null || !holder.getChunkStatus().isOrAfter(net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING)) {
            if (emptyTicks > 500) throw new AssertionError("Idle chunk never became entity ticking");
            return;
        }
        if (alone == null) {
            alone = new TickActor(level);
            alone.setPos(7.5, 90.0, 7.5);
            if (!level.addFreshEntity(alone)) throw new AssertionError("Cannot add idle actor");
            return;
        }
        if (!forceAdded) {
            if (alone.calls != 0 || manager.hasForcedTickTickets()) throw new AssertionError("Idle control is still ticking");
            source.addRegionTicket(force, pos, 2, -1401, true);
            forceAdded = true;
            return;
        }
        if (alone.calls != 1 || !manager.shouldForceTicks(pos.toLong())) throw new AssertionError("Failed to wake idle actor");
        var lookup = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                .moonrise$getEntityLookup();
        var before = lookup.getAll();
        if (before != lookup.getAll()) throw new AssertionError("Rebuilt unchanged entity snapshot");
        java.util.Arrays.fill(lookup.getAllCopy(), null);
        TickActor replacement = new TickActor(level);
        replacement.setPos(alone.position());
        boolean found = false;
        for (var entry : before) {
            if (entry == null || entry == replacement) throw new AssertionError("Mutated snapshot");
            if (entry == alone) {
                found = true;
                alone.discard();
                if (!level.addFreshEntity(replacement)) throw new AssertionError("Could not replace idle actor");
            }
        }
        var after = lookup.getAll();
        if (!found || before == after || after != lookup.getAll()) throw new AssertionError("Snapshot replacement");
        boolean oldActor = false, newActor = false;
        for (var entry : before) {
            if (entry == replacement) throw new AssertionError("Old iterator exposed replacement");
            oldActor |= entry == alone;
        }
        for (var entry : after) {
            if (entry == alone) throw new AssertionError("Removed actor remained accessible");
            newActor |= entry == replacement;
        }
        if (!oldActor || !newActor) throw new AssertionError("Lost actor across snapshot invalidation");
        IndexTest.sparse(level, replacement);
        replacement.discard();
        if (lookup.getAll() == after) throw new AssertionError("Snapshot not invalidated on removal");
        alone = null;
        source.removeRegionTicket(force, pos, 2, -1401, true);
        source.removeRegionTicket(normal, pos, 2, BlockPos.ZERO, false);
        if (manager.hasForcedTickTickets()) throw new AssertionError("Lingering world activity");
        settings.disableWorldTickingWhenEmpty = oldEmptySetting;
        emptyTicks = -1;
        mark("EMPTY_FORCE");
    }

    private int activationSteps;

    private void probeActivationDistance(ServerLevel level) {
        if (activationSteps == 2 || level.players().size() != 1) return;
        var player = level.players().getFirst();
        if (!player.getGameProfile().getName().equals("WarpCI")) return;
        var bukkit = player.getBukkitEntity();
        boolean reset = activationSteps == 1;
        if (reset ? level == probedLevel || bukkit.getSimulationDistance() != 3 || bukkit.getViewDistance() != 3
                  : level != probedLevel || level.getWorld().getSimulationDistance() != 4 || bukkit.getSimulationDistance() != 2) return;

        int previous = level.spigotConfig.animalActivationRange;
        level.spigotConfig.animalActivationRange = 32;
        var cow = new net.minecraft.world.entity.animal.Cow(net.minecraft.world.entity.EntityType.COW, level);
        try {
            cow.setPos(player.getX() + 28.0D, player.getY(), player.getZ());
            level.getChunkAt(cow.blockPosition());
            if (cow.defaultActivationState) throw new AssertionError("Distance probe unconditionally active");
            // The test server disables natural animal spawns. This cow is an explicit plugin fixture.
            if (!level.addFreshEntity(cow, org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM)) {
                throw new AssertionError("Cannot insert distance probe");
            }
            cow.activatedTick = Integer.MIN_VALUE;
            org.spigotmc.ActivationRange.activateEntities(level);
            boolean active = cow.activatedTick == net.minecraft.server.MinecraftServer.currentTick;
            if (active != reset) throw new AssertionError("Activation did not follow simulation distance " + bukkit.getSimulationDistance());
            ++activationSteps;
            if (reset) mark("ACTIVATION_DISTANCE");
        } catch (RuntimeException | Error failure) {
            mark("FAIL activation " + failure);
            throw failure;
        } finally {
            cow.discard();
            level.spigotConfig.animalActivationRange = previous;
        }
    }

    private void tick(LevelTickEvent.Post event) {
        if (restorePairingRange != null && event.getLevel() == probedLevel) {
            restorePairingRange.run();
            restorePairingRange = null;
        }
        if (WRITE && event.getLevel() instanceof ServerLevel visible) {
            probeActivationDistance(visible);
            IncrementalSaveTest.tick(visible, ProbeMod::mark);
            sendDependencies.tick(visible, ProbeMod::mark);
            if (visible == probedLevel) tickSnapshot.tick(visible, ProbeMod::mark);
        }
        if (WRITE && emptyTicks >= 0 && event.getLevel() instanceof ServerLevel idle
                && "probe-warp".equals(idle.getWorld().getName())) emptyWorld(idle);
        if (coldStage == 1 && event.getLevel() == probedLevel) coldReload(probedLevel);
        if (retainedTag != null) {
            retainedTag.putInt("youer_probe:save_tag", 0);
            retainedTag = null;
            mark("EDITED");
        }
        if (detachStage == 2 && event.getLevel() == probedLevel) {
            detachStage = 3;
            boolean visible = probedLevel.getChunkSource().getChunkAtIfLoadedImmediately(ISOLATED_CHUNK.x + 1, ISOLATED_CHUNK.z) != null;
            probedLevel.getChunk(ISOLATED_CHUNK.x + 1, ISOLATED_CHUNK.z);
            int beforeSource = probedLevel.getBrightness(LightLayer.BLOCK, ISOLATED.east());
            if (beforeSource != 0) mark("FAIL stale adjacent light before source load " + beforeSource + ", already full=" + visible);
            probedLevel.getChunk(ISOLATED_CHUNK.x + 1, ISOLATED_CHUNK.z + 1);
            int diagonal = probedLevel.getBrightness(LightLayer.BLOCK, CORNER.east().south());
            int side = probedLevel.getBrightness(LightLayer.BLOCK, CORNER.east());
            if (diagonal != 9 || side != 10) mark("FAIL missing corner light " + side + "/" + diagonal);
            var chunk = probedLevel.getChunk(ISOLATED_CHUNK.x, ISOLATED_CHUNK.z);
            mark(saveStage == 4 && Integer.valueOf(73).equals(chunk.getExistingDataOrNull(TOKEN))
                    ? "REENTRANT_SAVE" : "FAIL missing final save " + saveStage);
            saveStage = 0;
            mark(chunk.getBlockState(ISOLATED).is(LAMP.get()) && chunk.getAuxLightManager(ISOLATED_CHUNK).getLightAt(ISOLATED) == 0
                    && probedLevel.getBrightness(LightLayer.BLOCK, ISOLATED.east()) == 0
                    ? "DETACHED" : "FAIL light after ordinary unload");
        }
        if (lightViewer != null && event.getLevel() == probedLevel && --lightDelay == 0) {
            lightViewer.sendSystemMessage(net.minecraft.network.chat.Component.literal("CHUNK_PROBE_REPAIRED"));
            lightViewer = null;
        }
        if (cancelledLight && event.getLevel() == probedLevel
                && !probedLevel.getChunk(LATE_CHUNK.x, LATE_CHUNK.z).youer$deferLightSave) {
            cancelledLight = false;
            ChunkRelighter.run(probedLevel, java.util.List.of(LATE_CHUNK), false).whenComplete((result, error) -> {
                var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)probedLevel)
                        .moonrise$getChunkTaskScheduler();
                var tickets = scheduler.chunkHolderManager.youer$getTicketsCopy(LATE_CHUNK.toLong());
                boolean leaked = tickets != null && tickets.stream().anyMatch(t ->
                        t.getType() == ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler.CHUNK_RELIGHT);
                mark(error == null && !leaked && result.chunks() == 1 ? "CANCEL" : "FAIL light cleanup " + error);
                try {
                    verifyRepairGap(probedLevel);
                    verifyNativeRepair(probedLevel);
                } catch (Throwable problem) {
                    problem.printStackTrace();
                    mark("FAIL native relight " + problem);
                }
            });
        }
        if ((stage == 3 && forceTick > 12) || !Boolean.getBoolean("youer.probe.regionReady")
                || !(event.getLevel() instanceof ServerLevel level)
                || !level.dimension().equals(Level.OVERWORLD)) return;
        LevelChunk chunk = level.getChunk(TARGET.x, TARGET.z);
        var source = level.getChunkSource();
        var forced = net.minecraft.server.level.TicketType.POST_TELEPORT;
        if (forceTick == forced.timeout() || forceTick == forced.timeout() + 1) {
            boolean expected = forceTick == forced.timeout();
            TickSnapshotTest.checkMembership(level, chunk, expected);
            if (source.chunkMap.distanceManager.shouldForceTicks(TARGET.toLong()) != expected) {
                throw new AssertionError("Wrong force ticket lifetime at age " + forceTick);
            }
        }
        switch (forceTick++) {
            case 0 -> {
                inhabited = chunk.getInhabitedTime();
                var distance = source.chunkMap.distanceManager;
                verifyTicketOwners(level);
                if (!distance.addRegionTicketAtDistance(forced, TARGET, 2, -1337, true)
                        || distance.addRegionTicketAtDistance(forced, TARGET, 2, -1337, true)
                        || distance.addRegionTicketAtDistance(forced, TARGET, 2, -1337, false)) {
                    mark("FAIL duplicate region ticket");
                }
                source.addRegionTicket(forced, TARGET, 2, -1336, true);
                source.addRegionTicket(forced, TARGET, 2, -1335, true);
                if (!distance.removeRegionTicketAtDistance(forced, TARGET, 2, -1336, true)
                        || distance.removeRegionTicketAtDistance(forced, TARGET, 2, -1336, true)) {
                    mark("FAIL explicit ticket removal");
                }
                distance.removeAllTicketsFor(forced, 31, -1335);
                // The unrelated chunk is pinned by Bukkit. Each unload must fail without
                // consuming one tick of the POST_TELEPORT ticket at TARGET.
                for (int i = 0; i < 7; ++i) {
                    if (level.getWorld().unloadChunk(64, 64)) mark("FAIL unloaded plugin-pinned neighbour");
                }
                var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                        .moonrise$getChunkTaskScheduler();
                var tickets = scheduler.chunkHolderManager.youer$getTicketsCopy(TARGET.toLong());
                if (tickets == null || !distance.hasTickets() || !distance.shouldForceTicks(TARGET.toLong())
                        || tickets.stream().filter(t -> t.getType() == forced && t.isForceTicks()
                                && t.toString().contains("force ticks true")).count() != 1
                        || !level.areEntitiesLoaded(TARGET.toLong())) {
                    mark("FAIL live forced ticket state");
                } else mark("FORCE");
            }
            case 2 -> {
                // Keep the chunk block-ticking after POST_TELEPORT expires. It
                // must still leave the player/forced tick set in an empty area.
                source.addRegionTicket(TickSnapshotTest.TYPE, TARGET, 1, -1402, false);
                if (!source.chunkMap.distanceManager.shouldForceTicks(TARGET.toLong())) mark("FAIL missing forced ticket");
            }
            case 8 -> {
                if (chunk.getInhabitedTime() <= inhabited) mark("FAIL forced chunk did not tick");
                if (source.chunkMap.distanceManager.shouldForceTicks(TARGET.toLong())) mark("FAIL expired ticket still forced");
                inhabited = chunk.getInhabitedTime();
            }
            case 12 -> {
                var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                        .moonrise$getChunkTaskScheduler();
                var holder = scheduler.chunkHolderManager.getChunkHolder(TARGET.x, TARGET.z).vanillaChunkHolder;
                TickSnapshotTest.checkMembership(level, chunk, false);
                if (holder.getTickingChunk() != chunk || source.chunkMap.anyPlayerCloseEnoughForSpawning(TARGET)) {
                    throw new AssertionError("Missing isolated ticking chunk");
                }
                source.removeRegionTicket(TickSnapshotTest.TYPE, TARGET, 1, -1402, false);
                mark(chunk.getInhabitedTime() == inhabited ? "EXPIRE" : "FAIL still ticking after expiry");
            }
        }
        if (stage == 3) return;
        if (stage == 0) verifyLoadStages(level);
        var manager = chunk.getAuxLightManager(TARGET);
        if (stage == 0) {
            if (Boolean.getBoolean("youer.probe.releases")) {
                AdapterShapes.verify();
                ModProperties.checkFastMap();
                mark(net.neoforged.fml.ModList.get().isLoaded("ferritecore") ? "FERRITECORE" : "FAIL FerriteCore missing");
                mark(net.neoforged.fml.ModList.get().isLoaded("modernfix") ? "MODERNFIX" : "FAIL ModernFix missing");
                mark(net.neoforged.fml.ModList.get().isLoaded("lithium") ? "LITHIUM" : "FAIL Lithium missing");
            }
            verifyMailbox(level);
            StatusViewTest.verify(level);
            mark("STATUS_VIEWS");
            IndexTest.verify(level, TARGET);
            mark("INDEX");
            verifyDiagnostics(level);
            checkWorldBorder(level);
            verifyStructureSeeds(level);
            verifySnapshot(level, chunk);
            TypedTags.verify();
            HeightChecks.verify(level, VALVE.get().defaultBlockState());
            mark("HEIGHTS");
            verifyPalette(level);
            tickSections(level);
            verifyNeighbourTransitions();
            referenceLists();
            checkDetector();
            storage(level);
            coldFixtures(level);
            checkColdLight(level);
            checkLightSave(level);
            checkFluids(level);
            checkEntityListeners(level);
            MultipartTest.verify(level);
            mark("MULTIPART");
            level.setChunkForced(LATE_CHUNK.x, LATE_CHUNK.z, true);
            level.setChunkForced(LATE_CHUNK.x + 1, LATE_CHUNK.z, true);
            LevelChunk lateChunk = level.getChunk(LATE_CHUNK.x, LATE_CHUNK.z);
            level.getChunk(LATE_CHUNK.x + 1, LATE_CHUNK.z);
            if (WRITE) {
                level.setBlockAndUpdate(LATE, LAMP.get().defaultBlockState());
                lateChunk.getAuxLightManager(LATE_CHUNK).setLightAt(LATE, 11);
            } else {
                if (level.getBlockState(LATE).is(LAMP.get()) && lateChunk.getAuxLightManager(LATE_CHUNK).getLightAt(LATE) == 0
                        && level.getBrightness(LightLayer.BLOCK, LATE) == 0
                        && level.getBrightness(LightLayer.BLOCK, LATE.east()) == 0) mark("RELIT");
                else mark("FAIL stale light after unload");
            }
            var generation = new net.neoforged.neoforge.server.command.generation.GenerationTask(level, 128, 128, 3);
            generation.run(new net.neoforged.neoforge.server.command.generation.GenerationTask.Listener() {
                @Override public void update(int ok, int errors, int skipped, int total) {
                    if (!level.getServer().isSameThread()) mark("FAIL pregen update thread");
                }
                @Override public void complete(int errors) {
                    boolean valid = level.getServer().isSameThread() && errors == 0
                            && generation.getOkCount() + generation.getSkippedCount() == 49
                            && (WRITE ? generation.getOkCount() == 49 : generation.getSkippedCount() == 49);
                    mark(valid ? "PREGEN" : "FAIL pregen ok=" + generation.getOkCount() + " skipped=" + generation.getSkippedCount());
                }
            });
            if (WRITE) {
                chunk.setData(TOKEN, 73);
                level.setBlockAndUpdate(POS, LAMP.get().defaultBlockState());
                manager.setLightAt(POS, 11);
            } else if (!level.getBlockState(POS).is(LAMP.get()) || manager.getLightAt(POS) != 11) {
                mark("FAIL restored dynamic light");
                stage = 3;
                return;
            }
            stage = 1;
            return;
        }
        int emitted = level.getBrightness(LightLayer.BLOCK, POS.east());
        if (stage == 1 && emitted == 10) {
            mark("LIGHT");
            if (WRITE) stage = 3;
            else {
                manager.removeLightAt(POS);
                stage = 2;
            }
        } else if (stage == 2 && emitted == 0) {
            mark("DARK");
            stage = 3;
        }
    }
}
