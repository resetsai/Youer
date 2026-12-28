package ci.modprobe;

import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.registries.DeferredRegister;

/** An inventory accessible only through a NeoForge capability, not a vanilla Container. */
final class MachineTest {
    private static final int X = 301, Z = -313;
    private static final BlockPos POS = new BlockPos((X << 4) + 2, 100, (Z << 4) + 2);
    private static final String STEP = "youer.probe.machine";
    private static final boolean WRITE = "write".equals(System.getProperty("youer.probe.phase"));
    private static final DeferredRegister<BlockEntityType<?>> TYPES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, "youer_probe");
    private static Supplier<MachineBlock> block;
    private static final Supplier<BlockEntityType<Machine>> TYPE = TYPES.register("machine",
            () -> BlockEntityType.Builder.of(Machine::new, block.get()).build(null));

    static void register(IEventBus modBus, DeferredRegister.Blocks blocks) {
        block = blocks.register("machine", MachineBlock::new);
        TYPES.register(modBus);
        modBus.addListener((RegisterCapabilitiesEvent e) -> e.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK, TYPE.get(), (machine, side) -> handler(machine)));
        NeoForge.EVENT_BUS.addListener(new MachineTest()::tick);
        NeoForge.EVENT_BUS.addListener(MachineTest::onSave);
        NeoForge.EVENT_BUS.addListener(MachineTest::onUnload);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.ChunkDataEvent.Load e) -> {
            if (WRITE && e.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk chunk
                    && chunk.getPos().x == X && chunk.getPos().z == Z) decodingOwner = chunk;
        });
    }

    private static final class MachineBlock extends Block implements EntityBlock {
        MachineBlock() { super(BlockBehaviour.Properties.of()); }
        @Override protected void createBlockStateDefinition(
                net.minecraft.world.level.block.state.StateDefinition.Builder<Block, BlockState> builder) {
            builder.add(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED);
        }
        @Override public Machine newBlockEntity(BlockPos pos, BlockState state) {
            return new Machine(pos, state);
        }
        @Override protected void tick(BlockState state, ServerLevel level, BlockPos pos, net.minecraft.util.RandomSource random) {
            Machine owner = (Machine) level.getBlockEntity(pos);
            check(owner != null && !owner.isRemoved() && owner.energy == 258 && ++owner.scheduled == 1,
                    "delayed tick on wrong owner or executed twice");
            owner.setChanged();
        }
        @Override public <T extends BlockEntity> BlockEntityTicker<T> getTicker(
                Level level, BlockState state, BlockEntityType<T> type) {
            if (level.isClientSide || type != TYPE.get()) return null;
            return (world, pos, stateNow, entity) -> {
                Machine machine = (Machine)entity;
                check(machine.unloads == 0 && !machine.isRemoved(), "tick after unload");
                ++machine.ticks;
            };
        }
    }

    static void armPacket(ServerLevel level, Runnable action) {
        BlockPos pos = new BlockPos(138, 96, 138);
        if (!level.getBlockState(pos).is(block.get())) level.setBlock(pos, block.get().defaultBlockState(), 18);
        Machine machine = (Machine) level.getBlockEntity(pos);
        check(machine != null && machine.duringPacket == null, "packet action already active");
        machine.duringPacket = action;
    }

    private static final class Machine extends BlockEntity {
        private Runnable duringPacket;

        @Override public CompoundTag getUpdateTag(HolderLookup.Provider lookup) {
            var action = duringPacket;
            if (action != null) {
                duringPacket = null;
                action.run();
            }
            return super.getUpdateTag(lookup);
        }

        int ticks, unloads, frozen;
        // No onContentsChanged hook. The inventory bridge must mark direct edits dirty.
        final ItemStackHandler items = new ItemStackHandler(2);
        int energy, scheduled;
        private CompoundTag internal = new CompoundTag();
        boolean heldForShutdown;

        Machine(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }

        @Override protected void saveAdditional(CompoundTag tag, HolderLookup.Provider r) {
            super.saveAdditional(tag, r);
            tag.put("MachineItems", items.serializeNBT(r));
            tag.putInt("Energy", energy);
            tag.putInt("Scheduled", scheduled);
            tag.put("Internal", internal); // A mod may re-use a mutable child tag.
        }
        @Override protected void loadAdditional(CompoundTag tag, HolderLookup.Provider r) {
            if (WRITE && tag.getInt("Energy") >= 710 && tag.getInt("Energy") < 720) {
                editDuringDecode(getBlockPos(), tag, r);
            }
            if (WRITE && tag.getInt("Energy") >= 431 && tag.getInt("Energy") <= 436) {
                ++rejections;
                tag.getCompound("MachineItems").remove("Items");
                tag.getCompound("neoforge:attachments").remove("youer_probe:token");
                tag.putInt("Energy", -1);
                throw new IllegalStateException("injected fixture machine decoder");
            }
            super.loadAdditional(tag, r);
            items.deserializeNBT(r, tag.getCompound("MachineItems"));
            energy = tag.getInt("Energy");
            scheduled = tag.getInt("Scheduled");
            internal = tag.getCompound("Internal");
        }
        @Override public void onChunkUnloaded() {
            frozen = ticks;
            ++unloads;
            if (WRITE && (energy == 257 || heldForShutdown)) {
                check(level.getBlockEntity(POS) == this, "unload owner lookup");
                ++energy;
                setChanged();
                if (energy == 258) level.scheduleTick(POS, block.get(), 5);
                else System.out.println("CHUNK_PROBE MOD MACHINE_SHUTDOWN");
            }
            super.onChunkUnloaded();
        }
    }

    private Machine old, machine;
    private BlockCapabilityCache<IItemHandler, Direction> cache;
    private int invalidations, baseline;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError("Machine " + reason);
    }

    private void verify() {
        var a = machine.items.getStackInSlot(0);
        var b = machine.items.getStackInSlot(1);
        check(a.is(Items.EMERALD) && a.getCount() == 5 && b.is(Items.DIAMOND) && b.getCount() == 3,
                "inventory " + a + "/" + b);
        check(Integer.valueOf(84).equals(machine.getExistingDataOrNull(ProbeMod.TOKEN)), "missing attachment");
        check(cache.getCapability() == machine.items, "stale capability");
    }

    private org.bukkit.inventory.Inventory previous;

    private void checkHandlers(ServerLevel level) {
        var world = level.getWorld();
        var container = new com.mohistmc.youer.bukkit.block.CraftModdedContainer(world, machine);
        previous = container.getInventory();
        check(previous.contains(org.bukkit.Material.EMERALD) && previous.getContents().length == 2, "Bukkit contents");
        if (WRITE) {
            check(previous.firstEmpty() == 1, "wrong empty slot");
            var snapshot = new com.mohistmc.youer.bukkit.block.CraftModdedContainer(world, machine, new ItemStackHandler(2) {
                @Override public ItemStack getStackInSlot(int slot) {
                    if (slot == 1) throw new IllegalStateException("unreadable slot");
                    return new ItemStack(Items.EMERALD, 12);
                }
            });
            var detached = snapshot.copy();
            detached.getSnapshotInventory().clear(0);
            check(snapshot.getSnapshotInventory().getItem(0).getAmount() == 12, "aliased snapshot");
            machine.items.setSize(3);
            machine.items.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 7));
            machine.items.setStackInSlot(2, new ItemStack(Items.QUARTZ, 9));
            machine.energy = 257;
            check(snapshot.update(false, false), "snapshot update");
            check(machine.energy == 257 && machine.items.getSlots() == 3 && machine.items.getStackInSlot(0).getCount() == 12
                    && machine.items.getStackInSlot(1).getCount() == 7 && machine.items.getStackInSlot(2).getCount() == 9,
                    "snapshot overwrote private data, unreadable or new slots");
            machine.items.setSize(2);
            var chunk = level.getChunk(X, Z);
            chunk.setUnsaved(false);
            previous.setItem(0, new org.bukkit.inventory.ItemStack(org.bukkit.Material.EMERALD, 2));
            check(chunk.isUnsaved(), "live handler edit not marked dirty");
        }
        check(machine.energy == (WRITE ? 257 : 259), "missing private machine state " + machine.energy);
        var limited = new IItemHandler() {
            int stored = 7;
            @Override public int getSlots() { return 2; }
            @Override public int getSlotLimit(int slot) { return 64; }
            @Override public boolean isItemValid(int slot, ItemStack value) { return false; }
            @Override public ItemStack getStackInSlot(int slot) {
                return slot == 0 ? new ItemStack(Items.COAL, stored) : ItemStack.EMPTY;
            }
            @Override public ItemStack insertItem(int slot, ItemStack value, boolean simulate) { return value; }
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                if (slot == 1) return ItemStack.EMPTY;
                int taken = Math.min(2, Math.min(stored, amount));
                if (!simulate) stored -= taken;
                return new ItemStack(Items.COAL, taken);
            }
        };
        var adapter = new com.mohistmc.youer.bukkit.inventory.YouerIItemHandlerInventory(limited, machine, null);
        var bukkit = new org.bukkit.craftbukkit.inventory.CraftInventory(adapter);
        bukkit.setItem(0, new org.bukkit.inventory.ItemStack(org.bukkit.Material.GOLD_INGOT, 1));
        bukkit.clear(0);
        check(limited.stored == 7, "unsafe replacement or partial clear");
        var request = new org.bukkit.inventory.ItemStack(org.bukkit.Material.COAL, 4);
        check(bukkit.addItem(request).get(0).getAmount() == 4 && limited.stored == 7, "rejected insert miscounted");
        check(bukkit.removeItem(request).get(0).getAmount() == 2 && limited.stored == 5, "limited extraction");
        check(bukkit.removeItemAnySlot(request).get(0).getAmount() == 2 && limited.stored == 3, "limited extraction in any slot");
        System.out.println("CHUNK_PROBE MOD HANDLERS");
    }

    private void checkHopper(ServerLevel level) {
        var limited = new net.minecraft.world.SimpleContainer(1) {
            @Override public int getMaxStackSize() { return 3; }
        };
        var rest = net.minecraft.world.level.block.entity.HopperBlockEntity.addItem(
                null, limited, new ItemStack(Items.EMERALD, 9), null);
        check(rest.getCount() == 6 && limited.getItem(0).getCount() == 3, "hopper lost stack remainder");

        var chunk = level.getChunk(X, Z);
        var fault = new IllegalStateException("synthetic setItem failure");
        var hopper = new net.minecraft.world.level.block.entity.HopperBlockEntity(
                POS.above(), net.minecraft.world.level.block.Blocks.HOPPER.defaultBlockState()) {
            @Override public void setItem(int slot, ItemStack value) {
                machine.setChanged();
                check(chunk.isUnsaved(), "hopper suppressed unrelated machine");
                throw fault;
            }
        };
        chunk.setUnsaved(false);
        try {
            net.minecraft.world.level.block.entity.HopperBlockEntity.addItem(
                    null, hopper, new ItemStack(Items.EMERALD), null);
            throw new AssertionError("Missing setItem failure");
        } catch (IllegalStateException expected) {
            if (expected != fault) throw expected;
        } finally {
            chunk.setUnsaved(true);
        }
        chunk.setUnsaved(false);
        machine.setChanged();
        check(chunk.isUnsaved(), "hopper suppressed updates after throw");
        System.out.println("CHUNK_PROBE MOD HOPPER");
    }

    private static Machine snapshotSource;
    private static boolean independentSnapshots;

    private static boolean independentChest() {
        var state = net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState();
        var tile = new net.minecraft.world.level.block.entity.ChestBlockEntity(BlockPos.ZERO, state);
        return new org.bukkit.craftbukkit.block.CraftChest(null, tile).isSnapshot();
    }

    private static IItemHandler handler(Machine machine) {
        if (snapshotSource == machine) {
            snapshotSource = null;
            independentSnapshots = independentChest() && java.util.concurrent.CompletableFuture.supplyAsync(
                    MachineTest::independentChest).orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
        }
        return machine.items;
    }

    private static void templateMachines(ServerLevel level) {
        BlockPos source = POS.offset(0, 8, 2), normal = POS.offset(0, 8, 5), hooked = POS.offset(0, 8, 9);
        if (WRITE) {
            level.setBlock(source, block.get().defaultBlockState(), 18);
            var original = (Machine) level.getBlockEntity(source);
            original.energy = 802;
            original.items.setStackInSlot(0, new ItemStack(Items.DIAMOND, 12));
            original.setData(ProbeMod.TOKEN, 993);
            original.setChanged();
            snapshotSource = original;
            var live = level.getWorld().getBlockAt(source.getX(), source.getY(), source.getZ()).getState(false);
            check(snapshotSource == null && independentSnapshots && live instanceof org.bukkit.block.TileState state
                    && !state.isSnapshot(), "nested and worker snapshots must stay detached");

            level.setBlock(source.east(), net.minecraft.world.level.block.Blocks.DECORATED_POT.defaultBlockState(), 18);
            level.setBlock(source.east(2), net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState(), 18);
            var loot = net.minecraft.world.level.storage.loot.BuiltInLootTables.SHIPWRECK_SUPPLY;
            for (int i = 1; i <= 2; ++i) {
                ((net.minecraft.world.RandomizableContainer)level.getBlockEntity(source.east(i))).setLootTable(loot, 971);
            }
            var template = new StructureTemplate();
            template.fillFromWorld(level, source, new net.minecraft.core.Vec3i(3, 1, 1), false, null);
            var reader = net.minecraft.util.RandomSource.create(8041L);
            var listener = net.minecraft.util.RandomSource.create(8041L);
            var settings = new StructurePlaceSettings().setKnownShape(true).setIgnoreEntities(true);
            check(template.placeInWorld(level, normal, normal, settings, reader, 18), "control template");
            int[] visits = {0};
            org.bukkit.util.BlockTransformer pass = (region, x, y, z, current, previous) -> {
                ++visits[0];
                if (previous.getWorld().getType() != org.bukkit.Material.AIR) throw new AssertionError("saw barrier");
                return current;
            };
            var transformer = new org.bukkit.craftbukkit.util.CraftStructureTransformer(level,
                    new net.minecraft.world.level.ChunkPos(hooked), java.util.List.of(pass), java.util.List.of());
            var access = new org.bukkit.craftbukkit.util.TransformerGeneratorAccess();
            access.setHandle(level);
            access.setStructureTransformer(transformer);
            try {
                check(template.placeInWorld(access, hooked, hooked, settings, listener, 18), "hooked template");
            } finally {
                transformer.discard();
            }
            check(visits[0] == 3 && reader.nextLong() == listener.nextLong(), "template random stream or visits " + visits[0]);
            verifyTemplateProcessor(level, template);
        }
        for (BlockPos pos : java.util.List.of(normal, hooked)) {
            var result = (Machine)level.getBlockEntity(pos);
            check(result != null && result.energy == 802 && result.items.getStackInSlot(0).getCount() == 12
                    && Integer.valueOf(993).equals(result.getExistingDataOrNull(ProbeMod.TOKEN)), "template machine " + pos);
        }
        for (int i = 1; i <= 2; ++i) {
            var a = (net.minecraft.world.RandomizableContainer)level.getBlockEntity(normal.east(i));
            var b = (net.minecraft.world.RandomizableContainer)level.getBlockEntity(hooked.east(i));
            check(a.getLootTable() != null && a.getLootTable().equals(b.getLootTable())
                    && a.getLootTableSeed() != 971 && a.getLootTableSeed() == b.getLootTableSeed(), "template loot " + i);
        }
        System.out.println("CHUNK_PROBE MOD TEMPLATE_LOOT");
    }

    private static void verifyTemplateProcessor(ServerLevel level, StructureTemplate template) {
        var input = new CompoundTag();
        input.putInt("marker", 42);
        var original = new StructureTemplate.StructureEntityInfo(net.minecraft.world.phys.Vec3.ZERO, BlockPos.ZERO, input);
        var processors = new StructurePlaceSettings().addProcessor(new StructureProcessor() {
            @Override protected StructureProcessorType<?> getType() { throw new UnsupportedOperationException(); }
            @Override public StructureTemplate.StructureEntityInfo processEntity(net.minecraft.world.level.LevelReader world,
                    BlockPos origin, StructureTemplate.StructureEntityInfo raw, StructureTemplate.StructureEntityInfo current,
                    StructurePlaceSettings placement, StructureTemplate structure) {
                check(raw.nbt.getInt("marker") == 42 && current.nbt.getInt("marker") == 42, "shared input");
                raw.nbt.putInt("marker", -1);
                current.nbt.putInt("marker", origin.getX());
                return current;
            }
        });
        java.util.stream.IntStream.range(0, 256).parallel().forEach(x -> {
            var out = StructureTemplate.processEntityInfos(template, level, new BlockPos(x, 0, 0), processors, java.util.List.of(original));
            check(out.size() == 1 && out.getFirst().nbt.getInt("marker") == x && input.getInt("marker") == 42, "parallel entity NBT");
        });
    }

    private static int rejections;
    private static boolean removeFromSave;

    private static BlockPos fixture(int id) {
        return POS.offset(id + 3, 0, 0);
    }

    private static volatile net.minecraft.world.level.chunk.LevelChunk decodingOwner;
    private static int decodeMask;

    private static BlockPos decoderFixture(int id) {
        return POS.offset(0, 0, id + 1);
    }

    private static void editDuringDecode(BlockPos pos, CompoundTag tag, HolderLookup.Provider access) {
        int id = tag.getInt("Energy") - 710;
        var chunk = decodingOwner;
        check((decodeMask & (1 << id)) == 0 && pos.equals(decoderFixture(id)), "decoder re-entered " + id);
        decodeMask |= 1 << id;
        var mode = net.minecraft.world.level.chunk.LevelChunk.EntityCreationType.IMMEDIATE;
        check(chunk.getBlockEntity(pos, mode) == null, "decoder created a second machine " + id);
        if ((id & 1) != 0) {
            var data = chunk.getBlockEntityNbtForSaving(pos, access);
            check(data != null && data.getInt("Energy") == 710 + id && data.getBoolean("keepPacked"), "saving while packed");
            data.putInt("Energy", -1);
        }
        switch (id >> 1) {
            case 0 -> {
                chunk.removeBlockEntity(pos);
                throw new IllegalStateException("injected decoder failure after removal");
            }
            case 1 -> chunk.removeBlockEntity(pos);
            case 2 -> {
                var replacement = new Machine(pos, chunk.getBlockState(pos));
                replacement.energy = 900 + id;
                chunk.setBlockEntity(replacement);
            }
            case 3 -> {
                var raw = tag.copy();
                raw.putInt("Energy", 900 + id);
                chunk.setBlockEntityNbt(raw);
            }
            case 4 -> {} // Same-position query, but leave the successful result intact.
        }
    }

    private static void verifyDecoderEdits(ServerLevel level) {
        var chunk = level.getChunk(X, Z);
        for (int i = 0; i < 10; ++i) {
            var pos = decoderFixture(i);
            var result = (Machine)chunk.getBlockEntity(pos);
            if (i < 4) {
                check(result == null && chunk.getBlockEntityNbtForSaving(pos, level.registryAccess()) == null,
                        "deleted decoder record survived " + i);
            } else {
                if (result == null || result.energy != (i < 8 ? 900 : 710) + i) {
                    throw new AssertionError("Stale decoder " + i + ", live=" + (result == null ? null : result.energy)
                            + ", stored=" + chunk.getBlockEntityNbtForSaving(pos, level.registryAccess()));
                }
            }
        }
        if (WRITE) {
            check(decodeMask == 1023, "missing decoder " + decodeMask);
            decodingOwner = null;
        }
        System.out.println("CHUNK_PROBE MOD DECODE_EDITS");
    }

    private static int removals;

    private static void onUnload(net.neoforged.neoforge.event.level.ChunkEvent.Unload event) {
        if (!WRITE || !(event.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk chunk)
                || chunk.getPos().x != X || chunk.getPos().z != Z) return;
        int index = removals++;
        BlockPos pos = fixture(6 + index);
        var entity = (Machine)chunk.getBlockEntity(pos);
        check(index < 2 && entity != null && entity.energy == 617 + index, "missing outgoing fixture " + index);
        chunk.removeBlockEntity(pos);
        check(entity.isRemoved() && chunk.getBlockEntity(pos) == null && chunk.isUnsaved(), "ignored removal " + index);
        System.out.println("CHUNK_PROBE MOD UNLOAD_REMOVAL_" + index);
    }

    private static void createFixtures(ServerLevel level) {
        for (int i = 0; i < 10; ++i) {
            BlockPos pos = decoderFixture(i);
            level.setBlock(pos, block.get().defaultBlockState(), 18);
            var entity = (Machine)level.getBlockEntity(pos);
            entity.energy = 710 + i;
            entity.setChanged();
        }
        for (int i = 0; i < 2; ++i) {
            BlockPos pos = fixture(6 + i);
            level.setBlock(pos, block.get().defaultBlockState(), 18);
            var machine = (Machine)level.getBlockEntity(pos);
            machine.energy = 617 + i;
            machine.setChanged();
        }
        for (int i = 0; i < 6; ++i) {
            BlockPos pos = fixture(i);
            level.setBlock(pos, block.get().defaultBlockState(), 18);
            var machine = (Machine) level.getBlockEntity(pos);
            machine.energy = 431 + i;
            machine.items.setStackInSlot(0, new ItemStack(Items.DIAMOND, i + 1));
            machine.setData(ProbeMod.TOKEN, 901 + i);
            machine.internal.putInt("revision", 11);
            var frozen = level.getChunk(X, Z).getBlockEntityNbtForSaving(pos, level.registryAccess());
            machine.internal.putInt("revision", 12);
            check(frozen != null && frozen.getCompound("Internal").getInt("revision") == 11, "aliased machine snapshot");
            machine.setChanged();
        }
    }

    private static void onSave(net.neoforged.neoforge.event.level.ChunkDataEvent.Save event) {
        if (!WRITE || event.getChunk().getPos().x != X || event.getChunk().getPos().z != Z) return;
        var list = event.getData().getList("block_entities", 10);
        for (int i = list.size() - 1; i >= 0; --i) {
            CompoundTag tag = list.getCompound(i);
            int fixture = tag.getInt("Energy") - 710;
            if (fixture >= 0 && fixture < 10) tag.putBoolean("keepPacked", (fixture & 1) != 0);
            int id = tag.getInt("Energy") - 431;
            if (id < 0 || id >= 6) continue;
            if (id == 5 && removeFromSave) list.remove(i);
            else tag.putBoolean("keepPacked", (id & 1) != 0);
        }
    }

    private static void checkFailedDecoders(ServerLevel level) {
        var chunk = level.getChunk(X, Z);
        var immediate = net.minecraft.world.level.chunk.LevelChunk.EntityCreationType.IMMEDIATE;
        for (int i = 0; i < 6; ++i) {
            BlockPos pos = fixture(i);
            check(chunk.getBlockEntity(pos, immediate) == null && chunk.getBlockEntity(pos, immediate) == null,
                    "replaced rejected block entity " + pos);
            var raw = chunk.getBlockEntityNbtForSaving(pos, level.registryAccess());
            check(raw != null && raw.getInt("Energy") == 431 + i && raw.getBoolean("keepPacked") == ((i & 1) != 0)
                    && raw.getCompound("neoforge:attachments").getInt("youer_probe:token") == 901 + i,
                    "lost raw machine " + pos);
            raw.putInt("Energy", -2);
        }
        check(rejections == 6, "repeated machine decoding " + rejections);
        for (int i = 0; i < 2; ++i) {
            BlockPos pos = fixture(i);
            var snapshot = net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, pos, 18);
            check(snapshot.getTag() != null && snapshot.getTag().getInt("Energy") == 431 + i, "empty machine snapshot");
            check(level.setBlock(pos, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), 18), "placement");
            boolean previous = level.restoringBlockSnapshots;
            level.restoringBlockSnapshots = true;
            try {
                check(snapshot.restore(), "rollback");
            } finally {
                level.restoringBlockSnapshots = previous;
            }
            snapshot.getTag().getCompound("Internal").putInt("revision", -1);
            var raw = chunk.getBlockEntityNbtForSaving(pos, level.registryAccess());
            check(chunk.getBlockEntity(pos, immediate) == null && raw != null
                    && raw.getCompound("Internal").getInt("revision") == 12 && rejections == 6,
                    "rollback redecoded or exposed empty machine " + i);
        }
        System.out.println("CHUNK_PROBE MOD MACHINE_ROLLBACK");
        level.setBlock(fixture(0), level.getBlockState(fixture(0)).cycle(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED), 18);
        check(chunk.getBlockEntity(fixture(0), immediate) == null, "same-block change lost raw state");
        chunk.removeBlockEntity(fixture(2));
        level.setBlock(fixture(3), net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 18);
        var replacement = new Machine(fixture(4), level.getBlockState(fixture(4)));
        replacement.energy = 1234;
        chunk.setBlockEntity(replacement);
        removeFromSave = true;
        chunk.setUnsaved(true);
        System.out.println("CHUNK_PROBE MOD MACHINE_REJECTED");
    }

    private static void checkRecovery(ServerLevel level) {
        var chunk = level.getChunk(X, Z);
        for (int i = 0; i < 2; ++i) {
            var restored = (Machine) level.getBlockEntity(fixture(i));
            check(restored != null && restored.energy == 431 + i && restored.items.getStackInSlot(0).is(Items.DIAMOND)
                    && restored.items.getStackInSlot(0).getCount() == i + 1
                    && restored.internal.getInt("revision") == 12
                    && Integer.valueOf(901 + i).equals(restored.getExistingDataOrNull(ProbeMod.TOKEN)),
                    "recovery failed " + i);
        }
        for (int i : new int[] {2, 3, 5}) {
            var entity = (Machine) chunk.getBlockEntity(fixture(i));
            check(entity == null || entity.energy == 0, "resurrected removed data " + i);
        }
        check(level.getBlockState(fixture(3)).isAir() && ((Machine) level.getBlockEntity(fixture(4))).energy == 1234,
                "replaced machine came back");
        System.out.println("CHUNK_PROBE MOD MACHINE_RECOVERED");
    }

    private void tick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !level.dimension().equals(Level.OVERWORLD)) return;
        String step = System.getProperty(STEP);
        if (step == null) return;
        var world = level.getWorld();
        switch (step) {
            case "open" -> {
                check(!world.isChunkLoaded(X, Z), "unexpected warm load");
                check(world.loadChunk(X, Z, WRITE), "missing persisted chunk");
                level.setChunkForced(X, Z, true);
                if (WRITE) level.setBlockAndUpdate(POS, block.get().defaultBlockState());
                machine = (Machine)level.getBlockEntity(POS);
                check(machine != null, "missing block entity");
                cache = BlockCapabilityCache.create(Capabilities.ItemHandler.BLOCK, level, POS, null,
                        () -> true, () -> ++invalidations);
                if (WRITE) {
                    machine.items.setStackInSlot(0, new ItemStack(Items.EMERALD, 2));
                    createFixtures(level);
                    machine.setData(ProbeMod.TOKEN, 84);
                    var original = new CompoundTag();
                    original.putInt("payload", 294);
                    original.putBoolean("nextBoot", true);
                    machine.setData(ProbeMod.MUTABLE, original);
                } else {
                    check(machine.energy == 259 && machine.scheduled == 1, "shutdown state " + machine.energy + "/" + machine.scheduled);
                    verify();
                    verifyDecoderEdits(level);
                    checkRecovery(level);
                    check(level.getChunk(X, Z).getBlockEntity(fixture(6)) == null
                            && level.getChunk(X, Z).getBlockEntity(fixture(7)) == null, "removed machine survived restart");
                    check(machine.getData(ProbeMod.MUTABLE).getInt("payload") == 294,
                            "previously unreadable attachment missing after restart");
                    System.out.println("CHUNK_PROBE MOD MACHINE_RESTART");
                }
                templateMachines(level);
                System.setProperty(STEP, "warm");
            }
            case "warm" -> {
                if (machine.ticks < 2) return;
                check(cache.getCapability() == machine.items, "wrong initial handler");
                checkHopper(level);
                checkHandlers(level);
                System.setProperty(STEP, "plugin");
            }
            case "edited" -> {
                verify();
                // Start the unload with a clean snapshot so the hook itself
                // has to make the outgoing owner dirty.
                var holders = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                        .moonrise$getChunkTaskScheduler().chunkHolderManager;
                holders.getChunkHolder(X, Z).save(false);
                old = machine;
                baseline = invalidations;
                level.setChunkForced(X, Z, false);
                check(world.unloadChunkRequest(X, Z), "unload refused");
                System.setProperty(STEP, "cool");
            }
            case "cool" -> {
                var holders = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)level)
                        .moonrise$getChunkTaskScheduler().chunkHolderManager;
                if (holders.getChunkHolder(X, Z) != null) return;
                check(old.isRemoved() && old.unloads == 1 && invalidations == baseline + 1,
                        "unload lifecycle " + old.isRemoved() + "/" + old.unloads + "/" + (invalidations - baseline));
                check(cache.getCapability() == null && holders.getChunkHolder(X, Z) == null, "cold query loaded terrain");
                baseline = invalidations;
                check(world.loadChunk(X, Z, false), "cold load");
                level.setChunkForced(X, Z, true);
                machine = (Machine)level.getBlockEntity(POS);
                check(machine != null && machine != old && machine.items != old.items
                        && invalidations > baseline, "handler was not refreshed");
                if (WRITE) {
                    check(!machine.hasData(ProbeMod.MUTABLE), "rejected decoder leaked a value");
                    verifyDecoderEdits(level);
                    checkFailedDecoders(level);
                    check(removals == 1 && level.getChunk(X, Z).getBlockEntity(fixture(6)) == null, "machine survived unload");
                    machine.getData(ProbeMod.MUTABLE).putInt("payload", -294);
                    machine.setChanged();
                } else check(machine.getData(ProbeMod.MUTABLE).getInt("payload") == 294,
                        "restored attachment lost on second cold read");
                verify();
                System.setProperty(STEP, "fresh");
            }
            case "fresh" -> {
                if (machine.ticks < 3 || machine.scheduled == 0) return;
                check(machine.scheduled == 1, "wrong saved tick count");
                check(old.ticks == old.frozen && old.unloads == 1, "old instance resumed");
                previous.setItem(0, new org.bukkit.inventory.ItemStack(org.bukkit.Material.COAL));
                check(old.items.getStackInSlot(0).is(Items.EMERALD) && machine.energy == (WRITE ? 258 : 259),
                        "stale inventory was writable or machine state was reset");
                verify();
                System.setProperty(STEP, "verify");
            }
            case "verified" -> {
                level.setChunkForced(X, Z, false);
                if (WRITE) {
                    // The explicit load ticket keeps this instance through shutdown.
                    machine.heldForShutdown = true;
                    machine.setChanged();
                } else check(world.unloadChunkRequest(X, Z), "second unload refused");
                System.out.println("CHUNK_PROBE MOD MACHINE");
                System.setProperty(STEP, "done");
            }
        }
    }
}
