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
    private record Plate(int x, int z) {
        static Plate ofChunk(int x, int z) {
            return new Plate(x >> 5, z >> 5);
        }
    }
    enum TileDemand { HALL, PASSIVE }
    private enum ReadKind { PREFETCH, PASSIVE, EXPLICIT }
    private record Warmup(Mantle<Matter> mantle, int x, int z, ReadKind kind) {}

    private final Engine engine;
    private final IrisResources resources;
    private final ScheduledExecutorService maintenance;
    private final HeapHeadroomMonitor heap;
    private final LongSupplier nanoTime;
    private final LinkedHashMap<Plate, Long> prefetches = new LinkedHashMap<>();
    private final LinkedHashMap<Plate, Long> passiveRequests = new LinkedHashMap<>();
    private final LinkedHashMap<Plate, Long> hallRequests = new LinkedHashMap<>();
    private Warmup queued;
    private volatile ReadKind reading;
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
        if (queued != null || reading != null || maintenance.isShutdown() || underPressure()) return;
        if (admit(prefetches, x, z)) submit(new Warmup(expected, x, z, ReadKind.PREFETCH));
    }

    // A nearby stamped tile may have no payload. Its retry budget must never spend the
    // first key use or eligible Hall spawner request on the same plate.
    synchronized boolean warmTile(Mantle<Matter> expected, int x, int z, TileDemand demand) {
        boolean hall = demand == TileDemand.HALL;
        var kind = hall ? ReadKind.EXPLICIT : ReadKind.PASSIVE;
        if (!availableFor(kind) || !admit(hall ? hallRequests : passiveRequests, x, z)) return false;
        submit(new Warmup(expected, x, z, kind));
        return true;
    }

    private boolean admit(LinkedHashMap<Plate, Long> history, int x, int z) {
        var plate = Plate.ofChunk(x, z);
        long now = nanoTime.getAsLong();
        Long last = history.get(plate);
        if (last != null && now - last < RETRY_NANOS) return false;
        history.remove(plate);
        history.put(plate, now);
        if (history.size() > 512) history.remove(history.keySet().iterator().next());
        return true;
    }

    synchronized void warm(Mantle<Matter> expected, int x, int z) {
        if (availableFor(ReadKind.EXPLICIT)) submit(new Warmup(expected, x, z, ReadKind.EXPLICIT));
    }

    // Explicit demand takes a queued probe's slot. If the probe is already doing I/O,
    // reserve one follow-up on the same serial worker. The worker rechecks residency.
    private boolean availableFor(ReadKind kind) {
        if (maintenance.isShutdown()) return false;
        var active = reading;
        if (active != null && !(active == ReadKind.PASSIVE && kind == ReadKind.EXPLICIT)) return false;
        return queued == null || queued.kind() == ReadKind.PREFETCH
                || queued.kind() == ReadKind.PASSIVE && kind == ReadKind.EXPLICIT;
    }

    private void submit(Warmup request) {
        if (queued != null) {
            // A replacement serves a probe on the same plate. Otherwise the probe never ran.
            if (queued.kind() == ReadKind.PASSIVE) {
                var displaced = Plate.ofChunk(queued.x(), queued.z());
                if (!displaced.equals(Plate.ofChunk(request.x(), request.z()))) passiveRequests.remove(displaced);
            }
            queued = request;
            return;
        }
        queued = request;
        try {
            maintenance.execute(this::readPlate);
        } catch (RejectedExecutionException stopped) {
            queued = null;
            if (!maintenance.isShutdown()) throw stopped;
        }
    }

    // Release the lock before acquiring a lease or doing disk I/O.
    private void readPlate() {
        Warmup request;
        synchronized (this) {
            request = queued;
            queued = null;
            reading = request.kind();
        }
        var expected = request.mantle();
        int x = request.x();
        int z = request.z();
        try {
            EngineLifecycleTasks.run(engine, "auram_deferred_warm", () -> {
                if (engine.getWorldManager() == this && EngineMaintenance.isAvailable(engine)
                        && engine.getMantle().getMantle() == expected && !expected.isChunkLoaded(x, z)
                        && (request.kind() != ReadKind.PREFETCH || !underPressure())) {
                    ForgePlateWarmup.existing(expected, x, z);
                }
            });
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Iris mantle warm-up failed at " + x + "," + z, failure);
        } finally {
            reading = null;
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
