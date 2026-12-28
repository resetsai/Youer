package com.mohistmc.youer.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import java.io.IOException;
import java.io.Writer;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.CsvOutput;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.Visibility;

/** Local, on-demand reports. Never request chunks or wait on generation from a dump. */
public final class ChunkDiagnostics {
    private ChunkDiagnostics() {}

    private static ChunkHolderManager manager(ServerLevel level) {
        return ((ChunkSystemServerLevel)(Object)level).moonrise$getChunkTaskScheduler().chunkHolderManager;
    }

    public static ReportedException failure(ServerLevel level, IllegalStateException cause, String details) {
        var report = CrashReport.forThrowable(cause, "Chunk loading");
        var category = report.addCategory("Chunk loading");
        category.setDetail("Details", details);
        var manager = manager(level);
        category.setDetail("Moonrise holders", manager.size());
        category.setDetail("Ticketed chunks", manager.ticketedChunkCount());
        return new ReportedException(report);
    }

    private static String readiness(FullChunkStatus ready, FullChunkStatus requested, FullChunkStatus stage) {
        if (ready.isOrAfter(stage)) return "done";
        return requested.isOrAfter(stage) ? "not completed" : "unloaded";
    }

    public static void chunks(ServerLevel level, ChunkMap map, Writer writer) throws IOException {
        var csv = CsvOutput.builder()
                .addColumn("x").addColumn("z").addColumn("level").addColumn("in_memory")
                .addColumn("status").addColumn("full_status").addColumn("accessible_ready")
                .addColumn("ticking_ready").addColumn("entity_ticking_ready").addColumn("ticket")
                .addColumn("spawning").addColumn("block_entity_count").addColumn("ticking_ticket")
                .addColumn("ticking_level").addColumn("block_ticks").addColumn("fluid_ticks").build(writer);
        var manager = manager(level);
        for (var holder : manager.getChunkHolders()) {
            var pos = new ChunkPos(holder.chunkX, holder.chunkZ);
            var completed = holder.getLastChunkCompletion();
            var chunk = completed == null ? null : completed.chunk();
            var full = chunk instanceof LevelChunk loaded ? loaded : null;
            // Moonrise uses a single ticket level for loading and ticking.
            int ticketLevel = holder.getTicketLevel();
            var ready = holder.getChunkStatus();
            var requested = ChunkLevel.fullStatus(ticketLevel);
            String ticket = manager.getTicketDebugString(pos.toLong());
            csv.writeRow(pos.x, pos.z, ticketLevel, chunk != null,
                    chunk == null ? null : chunk.getPersistedStatus(), full == null ? null : ready,
                    readiness(ready, requested, FullChunkStatus.FULL),
                    readiness(ready, requested, FullChunkStatus.BLOCK_TICKING),
                    readiness(ready, requested, FullChunkStatus.ENTITY_TICKING),
                    ticket, map.anyPlayerCloseEnoughForSpawning(pos),
                    full == null ? 0 : full.getBlockEntities().size(), ticket, ticketLevel,
                    full == null ? 0 : full.getBlockTicks().count(), full == null ? 0 : full.getFluidTicks().count());
        }
    }

    public static void entities(ServerLevel level, Writer writer) throws IOException {
        var csv = CsvOutput.builder().addColumn("x").addColumn("y").addColumn("z")
                .addColumn("visibility").addColumn("load_status").addColumn("entity_count").build(writer);
        var lookup = ((ChunkSystemServerLevel)(Object)level).moonrise$getEntityLookup();
        for (var holder : manager(level).getChunkHolders()) {
            var slices = lookup.getChunk(holder.chunkX, holder.chunkZ);
            if (slices == null || slices.isEmpty()) continue;
            var visibility = Visibility.fromFullChunkStatus(slices.status);
            String state = !slices.isTransient() ? "LOADED" : holder.getEntityDataLoadTask() == null ? "FRESH" : "PENDING";
            for (int y = slices.minSection; y <= slices.maxSection; ++y) {
                int count = slices.youer$entityCount(y);
                if (count != 0) csv.writeRow(holder.chunkX, y, holder.chunkZ, visibility, state, count);
            }
        }
    }
}
