package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.memory.HeapHeadroomMonitor;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.generation.runtime.EngineMaintenance;
import art.arcane.iris.generation.runtime.EngineWorldManager;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.volmlib.util.mantle.ForgePlateWarmup;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.matter.Matter;

import java.util.LinkedHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Sample Minecraft's own spawn state on the server thread. Iris maintenance may do disk I/O. */
final class ForgeWorldManager implements EngineWorldManager {
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(15);
    private record Plate(int x, int z) {}
    private record Warmup(Mantle<Matter> mantle, int x, int z, boolean speculative) {}

    private final Engine engine;
    private final IrisResources resources;
    private final ScheduledExecutorService maintenance;
    private final HeapHeadroomMonitor heap;
    private final LongSupplier nanoTime;
    private final LinkedHashMap<Plate, Long> prefetches = new LinkedHashMap<>();
    private final LinkedHashMap<Plate, Long> tileRequests = new LinkedHashMap<>();
    private Warmup queued;
    private volatile boolean reading;
    private volatile int entities;
    private volatile int chunks;
    private volatile double saturation;
    private volatile long savedAt = System.nanoTime();

    ForgeWorldManager(Engine engine, IrisResources resources) {
        this(engine, resources, Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Auram Iris maintenance");
            thread.setDaemon(true);
            return thread;
        }), HeapHeadroomMonitor.get(), System::nanoTime);
    }

    ForgeWorldManager(Engine engine, IrisResources resources, ScheduledExecutorService maintenance,
                      HeapHeadroomMonitor heap, LongSupplier nanoTime) {
        this.engine = engine;
        this.resources = resources;
        this.maintenance = maintenance;
        this.heap = heap;
        this.nanoTime = nanoTime;
    }

    @Override
    public void start() {
        maintenance.scheduleWithFixedDelay(this::maintain, 2, 2, TimeUnit.SECONDS);
    }

    boolean underPressure() {
        return heap.pressure() > 0;
    }

    // Player/forced hints and marker scans can revisit different chunks of one plate every tick.
    // Only the owner touches this history. Rejected hints never move the retry deadline.
    synchronized void prefetch(Mantle<Matter> expected, int x, int z) {
        if (queued != null || reading || maintenance.isShutdown() || underPressure()) return;
        if (admit(prefetches, x, z)) submit(new Warmup(expected, x, z, true));
    }

    // Multiple live tiles can ask about one plate. Cap retries even for a missing payload.
    // A previous speculative attempt must not throttle the first real interaction.
    synchronized boolean warmTile(Mantle<Matter> expected, int x, int z) {
        if (reading || maintenance.isShutdown() || queued != null && !queued.speculative()
                || !admit(tileRequests, x, z)) return false;
        warm(expected, x, z);
        return true;
    }

    private boolean admit(LinkedHashMap<Plate, Long> history, int x, int z) {
        var plate = new Plate(x >> 5, z >> 5);
        long now = nanoTime.getAsLong();
        Long last = history.get(plate);
        if (last != null && now - last < RETRY_NANOS) return false;
        history.remove(plate);
        history.put(plate, now);
        if (history.size() > 512) history.remove(history.keySet().iterator().next());
        return true;
    }

    // A queued hint may be discarded under pressure. Give its slot to an interaction or
    // confirmed invalidation, even when it needs the very same plate.
    synchronized void warm(Mantle<Matter> expected, int x, int z) {
        if (reading || maintenance.isShutdown()) return;
        if (queued == null) submit(new Warmup(expected, x, z, false));
        else if (queued.speculative()) queued = new Warmup(expected, x, z, false);
    }

    private void submit(Warmup request) {
        queued = request;
        try {
            maintenance.execute(this::readPlate);
        } catch (RejectedExecutionException stopped) {
            queued = null;
            if (!maintenance.isShutdown()) throw stopped;
        }
    }

    // One queued or running read. Release the lock before acquiring a lease or doing disk I/O.
    private void readPlate() {
        Warmup request;
        synchronized (this) {
            request = queued;
            queued = null;
            reading = true;
        }
        var expected = request.mantle();
        int x = request.x();
        int z = request.z();
        try {
            EngineLifecycleTasks.run(engine, "auram_deferred_warm", () -> {
                if (engine.getWorldManager() == this && EngineMaintenance.isAvailable(engine)
                        && engine.getMantle().getMantle() == expected && !expected.isChunkLoaded(x, z)
                        && (!request.speculative() || !underPressure())) {
                    ForgePlateWarmup.existing(expected, x, z);
                }
            });
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Iris mantle warm-up failed at " + x + "," + z, failure);
        } finally {
            reading = false;
        }
    }

    private void maintain() {
        try {
            EngineLifecycleTasks.run(engine, "auram_maintenance", () -> {
                if (!EngineMaintenance.isAvailable(engine)) {
                    return;
                }
                if (System.nanoTime() - savedAt >= TimeUnit.MINUTES.toNanos(1)) {
                    engine.save();
                }
                if (EngineMaintenance.shouldRun(engine)) {
                    EngineMaintenance.run(engine);
                }
            });
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Iris maintenance failed", failure);
        }
    }

    @Override
    public void onTick() {
        var source = ForgePlatform.server().overworld().getChunkSource();
        chunks = source.getLoadedChunksCount();
        var state = source.getLastSpawnState();
        if (state != null) {
            entities = state.getMobCategoryCounts().values().intStream().sum();
            saturation = entities * 1.28 / (state.getSpawnableChunkCount() + 1.0);
        }
    }

    @Override
    public void onSave() {
        savedAt = System.nanoTime();
        resources.dereference();
    }

    @Override public int getEntityCount() { return entities; }
    @Override public int getChunkCount() { return chunks; }
    @Override public double getEntitySaturation() { return saturation; }

    @Override
    public void close() {
        // Iris drains any already admitted maintenance lease in EngineShutdownSequence.
        maintenance.shutdown();
    }
}
