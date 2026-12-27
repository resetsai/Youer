package ci.benchmark;

import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;

/** Separate from the timed benchmark. Never touch a live save or tick the sampled terrain. */
final class TerrainCheck {
    private static final int[][] CENTERS = {
            {256, 256}, {-256, -256}, {96, -160}, {-32, 192}, {520, -33}, {-97, 4096}
    };
    private final String phase = System.getProperty("bench.phase");
    private final boolean write = "write".equals(phase);
    private final List<String> rows = new ArrayList<>();
    private final Set<Long> newlyGenerated = new HashSet<>();
    private final List<ChunkPos> targets = new ArrayList<>();
    private final List<CompletableFuture<ChunkResult<ChunkAccess>>> pending = new ArrayList<>();
    private final IdentityHashMap<BlockState, byte[]> names = new IdentityHashMap<>();
    private int index;
    private int wait = 20;
    private boolean done;
    private ChunkStatus stage;

    TerrainCheck() {
        NeoForge.EVENT_BUS.addListener(this::loaded);
    }

    private void loaded(ChunkEvent.Load event) {
        if (!write && event.isNewChunk() && event.getLevel() instanceof ServerLevel level
                && level == level.getServer().overworld()) newlyGenerated.add(event.getChunk().getPos().toLong());
    }

    private static int distance(ChunkStatus target) { return 33 - ChunkLevel.byStatus(target); }

    private void release(ServerChunkCache source) {
        for (ChunkPos pos : targets) source.removeRegionTicket(TicketType.FORCED, pos, distance(stage), pos);
    }

    @SuppressWarnings("unchecked")
    private void start(ServerChunkCache source, ChunkStatus next, MethodHandle future, Runnable publish) throws Throwable {
        // Publish an entire group, with no ENTITY_TICKING or BLOCK_TICKING tickets.
        for (ChunkPos pos : targets) source.addRegionTicket(TicketType.FORCED, pos, distance(next), pos);
        if (stage != null) release(source);
        stage = next;
        publish.run();
        pending.clear();
        for (ChunkPos pos : targets) {
            var task = (CompletableFuture<ChunkResult<ChunkAccess>>)future.invokeExact(source, pos.x, pos.z, stage, true);
            pending.add(task);
        }
    }

    void tick(ServerLevel level, MethodHandle future, Runnable publish) {
        if (done || wait-- > 0) return;
        try {
            var source = level.getChunkSource();
            if (stage == null) {
                if (index == CENTERS.length) {
                    done = true;
                    Files.write(Path.of(phase + ".tsv"), rows, StandardCharsets.UTF_8);
                    System.out.println("TERRAIN PASS " + phase + " samples=" + rows.size());
                    level.getServer().halt(false);
                    return;
                }
                int[] center = CENTERS[index];
                targets.clear();
                for (int z = -3; z <= 3; ++z) {
                    for (int x = -3; x <= 3; ++x) targets.add(new ChunkPos(center[0] + x, center[1] + z));
                }
                start(source, write ? ChunkStatus.SURFACE : ChunkStatus.FULL, future, publish);
                return;
            }
            for (var task : pending) if (!task.isDone()) return;
            for (int i = 0; i < targets.size(); ++i) {
                ChunkPos pos = targets.get(i);
                ChunkAccess chunk = pending.get(i).join().orElse(null);
                if (chunk == null || !chunk.getPos().equals(pos) || !chunk.getPersistedStatus().isOrAfter(stage)
                        || (!write && newlyGenerated.contains(pos.toLong()))) {
                    throw new AssertionError("Missing or regenerated chunk " + pos + " during " + phase + " " + stage);
                }
                // Omit the rim to avoid features spilling in from partially complete neighbours.
                if (i % 7 != 0 && i % 7 != 6 && i / 7 != 0 && i / 7 != 6) sample(level, chunk);
            }
            if (stage == ChunkStatus.SURFACE) {
                start(source, ChunkStatus.FULL, future, publish);
            } else {
                System.out.println("TERRAIN group=" + index + " samples=" + rows.size());
                release(source);
                pending.clear();
                stage = null;
                ++index;
                wait = 15;
            }
        } catch (Throwable failure) {
            done = true;
            System.out.println("TERRAIN FAIL " + phase + " " + failure);
            failure.printStackTrace();
            level.getServer().halt(false);
        }
    }

    private static String hex(MessageDigest digest) { return HexFormat.of().formatHex(digest.digest()); }

    private void sample(ServerLevel level, ChunkAccess chunk) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ChunkPos pos = chunk.getPos();
        int x0 = pos.getMinBlockX(), z0 = pos.getMinBlockZ();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        // State names and biome keys, never numerical registry IDs.
        for (int y = chunk.getMinBuildHeight(); y < chunk.getMaxBuildHeight(); ++y) {
            for (int z = z0; z < z0 + 16; ++z) {
                for (int x = x0; x < x0 + 16; ++x) {
                    var state = chunk.getBlockState(cursor.set(x, y, z));
                    digest.update(names.computeIfAbsent(state, s -> (s + "\n").getBytes(StandardCharsets.UTF_8)));
                }
            }
        }
        String blocks = hex(digest);
        for (int y = chunk.getMinBuildHeight() >> 2; y < (chunk.getMaxBuildHeight() >> 2); ++y) {
            for (int z = z0 >> 2; z < (z0 >> 2) + 4; ++z) {
                for (int x = x0 >> 2; x < (x0 >> 2) + 4; ++x) {
                    var key = chunk.getNoiseBiome(x, y, z).unwrapKey().orElseThrow().location();
                    digest.update((key + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        String biomes = hex(digest);
        List<String> structures = new ArrayList<>();
        var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        chunk.getAllStarts().forEach((type, start) -> {
            if (start.isValid()) {
                var box = start.getBoundingBox();
                structures.add(registry.getKey(type) + ":" + box.minX() + "," + box.minY() + "," + box.minZ()
                        + "," + box.maxX() + "," + box.maxY() + "," + box.maxZ());
            }
        });
        chunk.getAllReferences().forEach((type, chunks) -> {
            if (chunks.isEmpty()) return;
            var refs = chunks.toLongArray();
            Arrays.sort(refs);
            structures.add(registry.getKey(type) + "@" + Arrays.toString(refs));
        });
        structures.sort(String::compareTo);
        for (String value : structures) digest.update((value + "\n").getBytes(StandardCharsets.UTF_8));
        String starts = hex(digest);
        for (var offsets : chunk.getPostProcessing()) {
            short[] values = offsets == null ? new short[0] : offsets.toShortArray();
            Arrays.sort(values);
            for (short value : values) {
                digest.update((byte)(value >>> 8));
                digest.update((byte)value);
            }
            digest.update((byte)255);
        }
        rows.add(String.join("\t", stage == ChunkStatus.SURFACE ? "surface" : "full",
                Integer.toString(pos.x), Integer.toString(pos.z), blocks, biomes, starts, hex(digest), Integer.toString(structures.size())));
    }
}
