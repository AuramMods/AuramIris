package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.generation.runtime.EngineMaintenance;
import art.arcane.iris.generation.runtime.EngineWorldManager;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.volmlib.util.mantle.ForgePlateWarmup;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.matter.Matter;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Sample Minecraft's own spawn state on the server thread. Iris maintenance may do disk I/O. */
final class ForgeWorldManager implements EngineWorldManager {
    private final Engine engine;
    private final IrisResources resources;
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Auram Iris maintenance");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean warming;
    private volatile int entities;
    private volatile int chunks;
    private volatile double saturation;
    private volatile long savedAt = System.nanoTime();

    ForgeWorldManager(Engine engine, IrisResources resources) {
        this.engine = engine;
        this.resources = resources;
    }

    @Override
    public void start() {
        maintenance.scheduleWithFixedDelay(this::maintain, 2, 2, TimeUnit.SECONDS);
    }

    // One queued or running disk read per runtime, shared with its existing maintenance worker.
    // The owner supplies only coordinates that were already FULL. Never touch the level here.
    void warm(Mantle<Matter> expected, int x, int z) {
        if (warming || maintenance.isShutdown()) return;
        warming = true;
        try {
            maintenance.execute(() -> {
                try {
                    EngineLifecycleTasks.run(engine, "auram_deferred_warm", () -> {
                        if (engine.getWorldManager() == this && EngineMaintenance.isAvailable(engine)
                                && engine.getMantle().getMantle() == expected && !expected.isChunkLoaded(x, z)) {
                            ForgePlateWarmup.existing(expected, x, z);
                        }
                    });
                } catch (RuntimeException failure) {
                    IrisLogging.reportError("Iris mantle warm-up failed at " + x + "," + z, failure);
                } finally {
                    warming = false;
                }
            });
        } catch (RejectedExecutionException stopped) {
            warming = false;
            if (!maintenance.isShutdown()) throw stopped;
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
