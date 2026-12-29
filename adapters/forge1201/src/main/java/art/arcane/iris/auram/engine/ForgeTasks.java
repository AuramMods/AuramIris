package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.concurrent.MultiBurst;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.spi.PlatformScheduler;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;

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
    private volatile boolean closed;
    private volatile long tick;

    void start(Engine engine) {
        listener = event -> {
            if (event.phase == TickEvent.Phase.END && !closed) {
                tick();
                if (tick % 20 == 0) {
                    engine.getWorldManager().onTick();
                }
            }
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ServerTickEvent.class, listener);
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
        pending.clear();
    }
}
