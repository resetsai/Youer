package io.papermc.paper.threadedregions;

import ca.spottedleaf.concurrentutil.util.Validate;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.bukkit.craftbukkit.entity.CraftEntity;

import static net.minecraft.server.MinecraftServer.LOGGER;

/**
 * An entity can move between worlds with an arbitrary tick delay, be temporarily removed
 * for players (i.e end credits), be partially removed from world state (i.e inactive but not removed),
 * teleport between ticking regions, teleport between worlds (which will change the underlying Entity object
 * for non-players), and even be removed entirely from the server. The uncertainty of an entity's state can make
 * it difficult to schedule tasks without worrying about undefined behaviors resulting from any of the states listed
 * previously.
 *
 * <p>
 * This class is designed to eliminate those states by providing an interface to run tasks only when an entity
 * is contained in a world, on the owning thread for the region, and by providing the current Entity object.
 * The scheduler also allows a task to provide a callback, the "retired" callback, that will be invoked
 * if the entity is removed before a task that was scheduled could be executed. The scheduler is also
 * completely thread-safe, allowing tasks to be scheduled from any thread context. The scheduler also indicates
 * properly whether a task was scheduled successfully (i.e scheduler not retired), thus the code scheduling any task
 * knows whether the given callbacks will be invoked eventually or not - which may be critical for off-thread
 * contexts.
 * </p>
 */
public final class EntityScheduler {

    /**
     * The Entity. Note that it is the CraftEntity, since only that class properly tracks world transfers.
     */
    public final CraftEntity entity;

    private static final record ScheduledTask(Consumer<? extends Entity> run, Consumer<? extends Entity> retired) {}

    private long tickCount = 0L;
    private static final long RETIRED_TICK_COUNT = -1L;
    private final Object stateLock = new Object();
    // Most Bukkit wrappers never receive an entity task.
    private Long2ObjectOpenHashMap<List<ScheduledTask>> oneTimeDelayed;
    private ArrayDeque<ScheduledTask> currentlyExecuting;
    private boolean registered; // guarded by stateLock
    private boolean awaitingTracking; // tick thread only

    /** Registrations can arrive from any thread. Only the server drains the queue. */
    public static final class TickList {
        private final ArrayDeque<EntityScheduler> pending = new ArrayDeque<>();
        private final ArrayDeque<EntityScheduler> active = new ArrayDeque<>();
        private final ArrayDeque<EntityScheduler> due = new ArrayDeque<>();
        private EntityScheduler executing;
        private final java.util.Set<EntityScheduler> parked = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

        private void add(EntityScheduler scheduler) {
            synchronized (pending) {
                pending.addLast(scheduler);
            }
        }

        public void tick(MinecraftServer server) {
            synchronized (pending) {
                while (!pending.isEmpty()) active.addLast(pending.removeFirst());
            }
            // Advance every active clock before invoking plugins. A task registered
            // from another entity's callback cannot run one tick early.
            for (int left = active.size(); left > 0; --left) {
                final EntityScheduler scheduler = active.removeFirst();
                if (!scheduler.isTracked(server)) {
                    park(scheduler);
                } else if (scheduler.advance()) {
                    due.addLast(scheduler);
                } else if (scheduler.hasPendingTasks()) {
                    active.addLast(scheduler);
                }
            }
            while (!due.isEmpty()) {
                final EntityScheduler scheduler = due.removeFirst();
                if (!scheduler.isTracked(server)) {
                    park(scheduler);
                    continue;
                }
                try {
                    executing = scheduler;
                    scheduler.runDue(server);
                } finally {
                    executing = null;
                    if (scheduler.hasPendingTasks()) active.addLast(scheduler);
                }
            }
        }

        private void park(EntityScheduler scheduler) {
            if (scheduler.inClosedWorld()) {
                scheduler.retire();
            } else if (scheduler.hasPendingTasks()) {
                scheduler.awaitingTracking = true;
                parked.add(scheduler);
            }
        }

        public void removeLevel(ServerLevel level) {
            level.youer$unloaded = true;
            // Do not invoke user code under a registration lock or mutate a deque
            // that may currently be draining. A transferred wrapper is excluded.
            final ArrayList<EntityScheduler> snapshot;
            synchronized (pending) {
                snapshot = new ArrayList<>(pending);
            }
            snapshot.addAll(active);
            snapshot.addAll(due);
            snapshot.addAll(parked);
            if (executing != null) snapshot.add(executing);
            for (final EntityScheduler scheduler : snapshot) {
                if (scheduler.entity.getHandleRaw().level() == level) {
                    parked.remove(scheduler);
                    scheduler.retire();
                }
            }
        }
    }

    private boolean inClosedWorld() {
        return this.entity.getHandleRaw().level() instanceof ServerLevel level && level.youer$unloaded;
    }

    private boolean isTracked(MinecraftServer server) {
        final Entity current = this.entity.getHandleRaw();
        return !current.isRemoved() && current.level() instanceof net.minecraft.server.level.ServerLevel level
                && server.getLevel(level.dimension()) == level && level.getEntities().get(current.getId()) == current;
    }

    private boolean hasPendingTasks() {
        synchronized (this.stateLock) {
            if (this.tickCount != RETIRED_TICK_COUNT && (!this.oneTimeDelayed.isEmpty() || !this.currentlyExecuting.isEmpty())) {
                return true;
            }
            this.registered = false;
            return false;
        }
    }

    /** Called from the main-thread tracking transition, including a dimension transfer. */
    public void onTrackingStart(MinecraftServer server) {
        if (this.awaitingTracking) {
            this.awaitingTracking = false;
            server.youerEntityTasks.parked.remove(this);
            server.youerEntityTasks.add(this);
        }
    }

    public EntityScheduler(final CraftEntity entity) {
        this.entity = Validate.notNull(entity);
    }

    /**
     * Retires the scheduler, preventing new tasks from being scheduled and invoking the retired callback
     * on all currently scheduled tasks.
     *
     * <p>
     * Note: This should only be invoked after synchronously removing the entity from the world.
     * </p>
     *
     */
    public void retire() {
        synchronized (this.stateLock) {
            if (this.tickCount == RETIRED_TICK_COUNT) {
                return;
            }
            this.tickCount = RETIRED_TICK_COUNT;
            this.awaitingTracking = false;
            this.registered = false;
            if (this.oneTimeDelayed == null) return;
        }

        final Entity thisEntity = this.entity.getHandleRaw();

        // correctly handle and order retiring while running executeTick
        for (int i = 0, len = this.currentlyExecuting.size(); i < len; ++i) {
            final ScheduledTask task = this.currentlyExecuting.pollFirst();
            final Consumer<Entity> retireTask = (Consumer<Entity>)task.retired;
            if (retireTask == null) {
                continue;
            }

            retireTask.accept(thisEntity);
        }

        for (final List<ScheduledTask> tasks : this.oneTimeDelayed.values()) {
            for (int i = 0, len = tasks.size(); i < len; ++i) {
                final ScheduledTask task = tasks.get(i);
                final Consumer<Entity> retireTask = (Consumer<Entity>)task.retired;
                if (retireTask == null) {
                    continue;
                }

                retireTask.accept(thisEntity);
            }
        }
        this.oneTimeDelayed.clear();
    }

    /**
     * Schedules a task with the given delay. If the task failed to schedule because the scheduler is retired (entity
     * removed), then returns {@code false}. Otherwise, either the run callback will be invoked after the specified delay,
     * or the retired callback will be invoked if the scheduler is retired.
     * Note that the retired callback is invoked in critical code, so it should not attempt to remove the entity, remove
     * other entities, load chunks, load worlds, modify ticket levels, etc.
     *
     * <p>
     * It is guaranteed that the run and retired callback are invoked on the region which owns the entity.
     * </p>
     * <p>
     * The run and retired callback take an Entity parameter representing the current object entity that the scheduler
     * is tied to. Since the scheduler is transferred when an entity changes dimensions, it is possible the entity parameter
     * is not the same when the task was first scheduled. Thus, <b>only</b> the parameter provided should be used.
     * </p>
     * @param run The callback to run after the specified delay, may not be null.
     * @param retired Retire callback to run if the entity is retired before the run callback can be invoked, may be null.
     * @param delay The delay in ticks before the run callback is invoked. Any value less-than 1 is treated as 1.
     * @return {@code true} if the task was scheduled, which means that either the run function or the retired function
     *         will be invoked (but never both), or {@code false} indicating neither the run nor retired function will be invoked
     *         since the scheduler has been retired.
     */
    public boolean schedule(final Consumer<? extends Entity> run, final Consumer<? extends Entity> retired, final long delay) {
        Validate.notNull(run, "Run task may not be null");

        final ScheduledTask task = new ScheduledTask(run, retired);
        synchronized (this.stateLock) {
            if (this.tickCount == RETIRED_TICK_COUNT || this.inClosedWorld()) {
                return false;
            }
            if (this.oneTimeDelayed == null) {
                this.oneTimeDelayed = new Long2ObjectOpenHashMap<>(2);
                this.currentlyExecuting = new ArrayDeque<>(2);
            }
            this.oneTimeDelayed.computeIfAbsent(this.tickCount + Math.max(1L, delay), (final long keyInMap) -> {
                return new ArrayList<>(1);
            }).add(task);
            if (!this.registered) {
                this.registered = true;
                MinecraftServer.getServer().youerEntityTasks.add(this);
            }
        }

        return true;
    }

    /** Remove cancelled delayed work without waiting for its deadline. */
    public void cancelDelayed(final Consumer<? extends Entity> run) {
        synchronized (this.stateLock) {
            if (this.tickCount == RETIRED_TICK_COUNT || this.oneTimeDelayed == null) return;
            final var buckets = this.oneTimeDelayed.long2ObjectEntrySet().fastIterator();
            while (buckets.hasNext()) {
                final List<ScheduledTask> tasks = buckets.next().getValue();
                for (int i = 0; i < tasks.size(); ++i) {
                    if (tasks.get(i).run != run) continue;
                    tasks.remove(i);
                    if (tasks.isEmpty()) buckets.remove();
                    return;
                }
            }
        }
    }

    /**
     * Executes a tick for the scheduler.
     *
     */
    public void executeTick() {
        final MinecraftServer server = MinecraftServer.getServer();

        if (Thread.currentThread() != MinecraftServer.getServer().serverThread) {
            LOGGER.error("Thread {} failed main thread check: May not tick entity scheduler asynchronously", Thread.currentThread().getName(), new Throwable());
            throw new IllegalStateException("May not tick entity scheduler asynchronously");
        }
        if (this.advance()) this.runDue(server);
    }

    private boolean advance() {
        final List<ScheduledTask> toRun;
        synchronized (this.stateLock) {
            if (this.tickCount == RETIRED_TICK_COUNT || this.oneTimeDelayed == null) return false;
            ++this.tickCount;
            if (this.oneTimeDelayed.isEmpty()) {
                toRun = null;
            } else {
                toRun = this.oneTimeDelayed.remove(this.tickCount);
            }
        }

        if (toRun != null) {
            for (int i = 0, len = toRun.size(); i < len; ++i) {
                this.currentlyExecuting.addLast(toRun.get(i));
            }
        }

        return !this.currentlyExecuting.isEmpty();
    }

    private void runDue(final MinecraftServer server) {
        // Note: It is allowed for the tasks executed to retire the entity in a given task.
        for (int i = 0, len = this.currentlyExecuting.size(); i < len; ++i) {
            if (this.tickCount == RETIRED_TICK_COUNT) break;
            // A previous callback may have transferred the wrapper or detached
            // it for part of a tick. Do not pass an old NMS entity to its successor.
            if (i != 0 && !this.isTracked(server)) break;
            final ScheduledTask task = this.currentlyExecuting.removeFirst();
            ((Consumer<Entity>)task.run).accept(this.entity.getHandleRaw());
        }
    }
}
