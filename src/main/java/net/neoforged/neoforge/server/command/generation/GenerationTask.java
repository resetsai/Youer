/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.server.command.generation;

import java.util.Comparator;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Special thanks to Jasmine and Gegy for allowing us to use their pregenerator mod as a model to use in NeoForge!
 * Original code: <a href="https://github.com/jaskarth/fabric-chunkpregenerator">https://github.com/jaskarth/fabric-chunkpregenerator</a>
 */
public class GenerationTask {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final int BATCH_SIZE = 32;
    private static final int QUEUE_THRESHOLD = 8;
    private static final int COARSE_CELL_SIZE = 4;

    private final MinecraftServer server;
    private final ServerChunkCache chunkSource;
    private final ServerLevel serverLevel;

    private final Iterator<ChunkPos> iterator;
    private final int x;
    private final int z;
    private final int radius;

    private final int totalCount;

    private final java.util.Set<java.util.concurrent.CompletableFuture<Boolean>> inFlight =
            new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>(BATCH_SIZE);
    private int queuedCount;
    private boolean refillPending;
    private final AtomicInteger okCount = new AtomicInteger();
    private final AtomicInteger errorCount = new AtomicInteger();
    private final AtomicInteger skippedCount = new AtomicInteger();

    private volatile Listener listener;
    private volatile boolean stopped;

    public static final TicketType<ChunkPos> NEOFORGE_GENERATE_FORCED = TicketType.create("neoforge_generate_forced", Comparator.comparingLong(ChunkPos::toLong));

    public GenerationTask(ServerLevel serverLevel, int x, int z, int radius) {
        this.server = serverLevel.getServer();
        this.chunkSource = serverLevel.getChunkSource();
        this.serverLevel = serverLevel;

        this.iterator = new CoarseOnionIterator(radius, COARSE_CELL_SIZE);
        this.x = x;
        this.z = z;
        this.radius = radius;

        int diameter = radius * 2 + 1;
        this.totalCount = diameter * diameter;
    }

    public int getOkCount() {
        return this.okCount.get();
    }

    public int getErrorCount() {
        return this.errorCount.get();
    }

    public int getSkippedCount() {
        return this.skippedCount.get();
    }

    public int getTotalCount() {
        return this.totalCount;
    }

    public void run(Listener listener) {
        if (this.listener != null || this.stopped) throw new IllegalStateException("Task already started");
        this.listener = java.util.Objects.requireNonNull(listener);
        this.server.scheduleOnMain(this::fillQueue);
    }

    public boolean targets(ServerChunkCache source) {
        return source == this.chunkSource;
    }

    public void stop() {
        this.stopped = true;
        if (this.server.isSameThread()) this.cancelPending();
        else this.server.scheduleOnMain(this::cancelPending);
    }

    private void cancelPending() {
        this.listener = null;
        if (this.inFlight.isEmpty()) return;
        // Cancellation completes inline and removes the entry. Only this task's own tickets are released.
        for (var request : java.util.List.copyOf(this.inFlight)) request.cancel(false);
    }

    // Only the server thread touches the iterator and listener. Completion may be inline
    // for a warm chunk, so always queue refills rather than recursively dispatching them.
    private void fillQueue() {
        this.refillPending = false;
        if (this.stopped || this.server.hasStopped()) return;
        int budget = BATCH_SIZE - this.queuedCount;
        while (!this.stopped && budget-- > 0 && this.iterator.hasNext()) {
            ChunkPos local = this.iterator.next();
            ChunkPos pos = new ChunkPos(this.x + local.x, this.z + local.z);
            ++this.queuedCount;
            if (this.chunkSource.getChunkAtIfLoadedImmediately(pos.x, pos.z) != null) {
                this.finished(pos, true, null);
                continue;
            }
            try {
                var scheduler = ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel)(Object)this.serverLevel).moonrise$getChunkTaskScheduler();
                var request = this.chunkSource.youerRequests.preGenerate(scheduler, pos.x, pos.z, () -> this.stopped);
                this.inFlight.add(request);
                request.whenComplete((skipped, failure) -> {
                    this.inFlight.remove(request);
                    this.finished(pos, Boolean.TRUE.equals(skipped), failure);
                });
            } catch (RuntimeException failure) {
                this.finished(pos, false, failure);
            }
        }
        this.checkProgress();
    }

    private void finished(ChunkPos pos, boolean skipped, Throwable failure) {
        if (this.stopped) return;
        --this.queuedCount;
        if (failure != null) {
            LOGGER.warn("Failed to generate chunk {}", pos, failure);
            this.errorCount.incrementAndGet();
        } else if (skipped) {
            this.skippedCount.incrementAndGet();
        } else if (this.okCount.incrementAndGet() % 1000 == 0 && !this.serverLevel.noSave && !this.serverLevel.youerNoSave) {
            this.server.scheduleOnMain(() -> {
                if (!this.stopped && !this.serverLevel.noSave && !this.serverLevel.youerNoSave) {
                    this.serverLevel.save(null, false, false);
                }
            });
        }
        this.listener.update(this.okCount.get(), this.errorCount.get(), this.skippedCount.get(), this.totalCount);
        this.checkProgress();
    }

    private void checkProgress() {
        if (this.stopped || this.queuedCount > QUEUE_THRESHOLD || this.refillPending) return;
        if (this.iterator.hasNext()) {
            this.refillPending = true;
            this.server.scheduleOnMain(this::fillQueue);
        } else if (this.queuedCount == 0) {
            Listener done = this.listener;
            this.stop();
            done.complete(this.errorCount.get());
        }
    }

    public interface Listener {
        void update(int ok, int error, int skipped, int total);

        void complete(int error);
    }
}
