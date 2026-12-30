package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.concurrent.MultiBurst;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.spi.PlatformScheduler;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraft.server.MinecraftServer;

import java.util.Comparator;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Tick delays follow the server, including when a single-player session pauses. */
final class ForgeTasks implements PlatformScheduler, AutoCloseable {
    private record Delayed(long due, long order, Runnable task) {}

    private final PriorityBlockingQueue<Delayed> pending = new PriorityBlockingQueue<>(16,
            Comparator.comparingLong(Delayed::due).thenComparingLong(Delayed::order));
    private final AtomicLong order = new AtomicLong();
    private Consumer<TickEvent.ServerTickEvent> listener;
    private Consumer<ServerStoppingEvent> stopping;
    private Consumer<ServerStoppedEvent> stopped;
    private MinecraftServer owner;
    private ForgeDeferredWrites writes;
    private ForgeMarkerLoot.Session markerLoot;
    private volatile boolean closed;
    private volatile long tick;

    void start(Engine engine) {
        var server = ForgePlatform.server();
        owner = server;
        if (engine.getWorld().platformWorld() instanceof ForgeNativeWorld world) {
            writes = new ForgeDeferredWrites(engine, world);
            MinecraftForge.EVENT_BUS.register(writes);
            markerLoot = ForgeMarkerLoot.Session.open(engine, world);
            // Stop admitting updates before Forge saves the levels. The engine itself must stay
            // open through the subsequent chunk drain and is retired by AuramGenerators.stopped.
            stopping = event -> {
                if (event.getServer() == server && server.isSameThread()) retireWrites();
            };
            MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, ServerStoppingEvent.class, stopping);
            // A crash/abnormal stop can bypass ServerStoppingEvent. Retire only the live
            // write hooks here, on the owner thread, and leave normal generator release intact.
            stopped = event -> {
                if (event.getServer() == server && server.isSameThread()) {
                    try {
                        retireWrites();
                    } finally {
                        unregisterStopListeners();
                    }
                }
            };
            MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, ServerStoppedEvent.class, stopped);
        }
        listener = event -> {
            if (event.phase == TickEvent.Phase.END && event.getServer() == server && server.isSameThread()
                    && !closed && !engine.isShuttingDown() && !engine.hasFailed()) {
                tick();
                if (writes != null) writes.tick(server);
                if (tick % 20 == 0) {
                    engine.getWorldManager().onTick();
                }
            }
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ServerTickEvent.class, listener);
    }

    ForgeDeferredWrites deferredWrites() {
        return closed ? null : writes;
    }

    ForgeMarkerLoot.Session markerLoot() {
        return closed ? null : markerLoot;
    }

    private void retireWrites() {
        if (owner == null || !owner.isSameThread()) return;
        markerLoot = null;
        if (writes != null) {
            MinecraftForge.EVENT_BUS.unregister(writes);
            writes.close();
            writes = null;
        }
    }

    private void unregisterStopListeners() {
        if (owner == null || !owner.isSameThread()) return;
        if (stopping != null) {
            MinecraftForge.EVENT_BUS.unregister(stopping);
            stopping = null;
        }
        if (stopped != null) {
            MinecraftForge.EVENT_BUS.unregister(stopped);
            stopped = null;
        }
    }

    private void tick() {
        tick++;
        Delayed next;
        while ((next = pending.peek()) != null && next.due() <= tick) {
            Delayed ready = pending.poll();
            if (ready != null) {
                run(ready.task());
            }
        }
    }

    private void run(Runnable task) {
        if (!closed) {
            try {
                task.run();
            } catch (RuntimeException failure) {
                IrisLogging.reportError("Iris scheduled task failed", failure);
            }
        }
    }

    @Override
    public void global(Runnable task) {
        if (!closed) {
            ForgePlatform.server().execute(() -> run(task));
        }
    }

    @Override
    public void async(Runnable task) {
        if (!closed) {
            MultiBurst.burst.lazy(() -> run(task));
        }
    }

    @Override public void region(NativeWorld world, int x, int z, Runnable task) { global(task); }

    @Override
    public void laterGlobal(Runnable task, int ticks) {
        if (ticks <= 0) {
            global(task);
        } else if (!closed) {
            pending.add(new Delayed(tick + ticks, order.getAndIncrement(), task));
        }
    }

    @Override
    public void laterRegion(NativeWorld world, int x, int z, Runnable task, int ticks) {
        laterGlobal(task, ticks);
    }

    @Override
    public void close() {
        closed = true;
        if (listener != null) {
            MinecraftForge.EVENT_BUS.unregister(listener);
            listener = null;
        }
        boolean ownerThread = owner != null && owner.isSameThread();
        if (ownerThread) unregisterStopListeners();
        pending.clear();
        if (ownerThread) retireWrites();
    }
}
