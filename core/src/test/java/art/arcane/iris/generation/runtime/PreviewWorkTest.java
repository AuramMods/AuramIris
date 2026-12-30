package art.arcane.iris.generation.runtime;

import art.arcane.iris.generation.context.GenerationStoppedException;
import art.arcane.iris.generation.hydrology.config.IrisHydrology;
import art.arcane.iris.generation.hydrology.engine.HydrologyRuntime;
import art.arcane.iris.generation.hydrology.grid.HeightLattice;
import art.arcane.iris.generation.hydrology.grid.HydrologySampleBuffer;
import art.arcane.iris.generation.hydrology.grid.HydrologyTerrainSource;
import art.arcane.iris.generation.hydrology.plan.HydrologyPlanCache;
import art.arcane.iris.generation.hydrology.plan.HydrologySettings;
import art.arcane.iris.generation.hydrology.plan.RegionKey;
import art.arcane.iris.generation.hydrology.plan.RegionPlan;
import art.arcane.iris.generation.hydrology.plan.WindowKey;
import art.arcane.iris.generation.hydrology.plan.WindowPlan;
import art.arcane.iris.testsupport.TestBudgets;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class PreviewWorkTest {
    private final HydrologySettings settings = HydrologySettings.compile(
            new IrisHydrology().setEnabled(true).setPersist(false), 1337L, 40, 0, 384);

    @Test
    public void stoppedRasterLeavesBeforeItsPlannerButCloseMustStillDrainThePlanner() throws Exception {
        PreviewWork preview = new PreviewWork();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger planned = new AtomicInteger();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        HydrologyPlanCache cache = cache(pool, preview, key -> {
            planned.incrementAndGet();
            started.countDown();
            hold(release);
            return region(key);
        });
        HydrologyRuntime water = new HydrologyRuntime(settings, cache, (key, regions) -> {
            throw new AssertionError("Demand should not use an outline");
        }, (x, z) -> 50, () -> false, System::nanoTime, TestBudgets.unbounded());
        try {
            AtomicReference<Thread> requesting = new AtomicReference<>();
            Future<?> raster = caller.submit(() -> {
                requesting.set(Thread.currentThread());
                assertThrows(GenerationStoppedException.class, () -> water.raster(-17, 23));
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            awaitWaiting(requesting);
            assertFalse(raster.isDone());
            preview.requestStop();
            preview.requestStop();
            raster.get(5, TimeUnit.SECONDS);
            assertThrows(GenerationStoppedException.class, () -> water.raster(-17, 23));
            assertThrows(IllegalStateException.class, () -> preview.awaitQuiescence(0));
            release.countDown();
            preview.awaitQuiescence(5000);
            water.close();
            pool.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertEquals(1, planned.get());
            assertEquals(0L, cache.readyRevision());
        } finally {
            release.countDown();
            stop(caller, pool);
            water.close();
        }
    }

    @Test
    public void closeDropsPendingPreviewOnceWhileGameplayOwnsTheSharedWorker() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HydrologyPlanCache gameplay = cache(pool, null, key -> {
            running.countDown();
            hold(release);
            return region(key);
        });
        PreviewWork preview = new PreviewWork();
        AtomicInteger planned = new AtomicInteger();
        AtomicInteger dropped = new AtomicInteger();
        PreviewWork replacement = new PreviewWork();
        HydrologyPlanCache nextPreview = cache(pool, replacement, PreviewWorkTest::region);
        HydrologyPlanCache cache = cache(pool, preview, key -> {
            planned.incrementAndGet();
            return region(key);
        });
        try {
            RegionKey key = new RegionKey(2, -1);
            CompletableFuture<RegionPlan> live = gameplay.demandRegion(key);
            assertTrue(running.await(5, TimeUnit.SECONDS));
            CompletableFuture<RegionPlan> fresh = nextPreview.demandRegion(key);
            CompletableFuture<RegionPlan> queued = cache.demandRegion(key);
            CompletableFuture<?> window = cache.demandWindow(new WindowKey(0, 0));
            cache.runSpeculative(planned::incrementAndGet, dropped::incrementAndGet);
            preview.requestStop();
            assertThrows(GenerationStoppedException.class, () -> cache.awaitPlan(queued));
            assertFalse(queued.isDone());
            assertFalse(live.isDone());
            assertEquals(0, dropped.get());
            preview.awaitQuiescence(0);
            cache.close();
            assertTrue(queued.isCompletedExceptionally());
            assertTrue(window.isCompletedExceptionally());
            assertTrue(cache.demandRegion(key).isCompletedExceptionally());
            assertEquals(1, dropped.get());
            release.countDown();
            assertEquals(region(key), live.get(5, TimeUnit.SECONDS));
            assertEquals(region(key), fresh.get(5, TimeUnit.SECONDS));
            assertFalse(replacement.stopped());
            RegionKey next = new RegionKey(3, 4);
            assertEquals(region(next), gameplay.demandRegion(next).get(5, TimeUnit.SECONDS));
            assertEquals(0, planned.get());
            assertEquals(1, dropped.get());
        } finally {
            release.countDown();
            stop(pool);
            cache.close();
            nextPreview.close();
            gameplay.close();
        }
    }

    @Test
    public void blockedTileFollowerLeavesWithoutWaitingForTheSampler() throws Exception {
        PreviewWork preview = new PreviewWork();
        CountDownLatch sampling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        HydrologyTerrainSource source = new HydrologyTerrainSource() {
            @Override
            public PreviewWork previewWork() {
                return preview;
            }

            @Override
            public void sample(int[] xs, int[] zs, HydrologySampleBuffer out, boolean baseOnly) {
                calls.incrementAndGet();
                sampling.countDown();
                hold(release);
            }
        };
        HeightLattice lattice = new HeightLattice(source, 4, false, TestBudgets.unbounded());
        Runnable sample = () -> assertThrows(GenerationStoppedException.class,
                () -> lattice.fill(0, 0, 1, 1, new HydrologySampleBuffer(1)));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> owner = workers.submit(sample);
            assertTrue(sampling.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> waiting = new AtomicReference<>();
            Future<?> follower = workers.submit(() -> {
                waiting.set(Thread.currentThread());
                sample.run();
            });
            awaitWaiting(waiting);
            preview.requestStop();
            follower.get(5, TimeUnit.SECONDS);
            assertFalse(owner.isDone());
            release.countDown();
            owner.get(5, TimeUnit.SECONDS);
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            stop(workers);
        }
    }

    @Test
    public void stopWakesJoinWithoutCompletingTheProducerFuture() throws Exception {
        PreviewWork preview = new PreviewWork();
        CompletableFuture<Void> producer = new CompletableFuture<>();
        AtomicReference<Thread> waiting = new AtomicReference<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> follower = caller.submit(() -> {
                waiting.set(Thread.currentThread());
                assertThrows(GenerationStoppedException.class, () -> preview.beforeJoin(producer));
            });
            awaitWaiting(waiting);
            preview.requestStop();
            follower.get(5, TimeUnit.SECONDS);
            assertFalse(producer.isDone());
        } finally {
            producer.complete(null);
            stop(caller);
        }
    }

    private HydrologyPlanCache cache(ExecutorService pool, PreviewWork preview, Function<RegionKey, RegionPlan> planner) {
        return new HydrologyPlanCache(settings, planner, (key, regions) -> new WindowPlan(key, List.of(), List.of()),
                pool, () -> false, TestBudgets.unbounded(), preview);
    }

    private static RegionPlan region(RegionKey key) {
        return new RegionPlan(key, List.of(), List.of());
    }

    private static void awaitWaiting(AtomicReference<Thread> thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.get() == null || thread.get().getState() != Thread.State.WAITING) {
            assertTrue("Caller did not reach its managed wait", System.nanoTime() < deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static void hold(CountDownLatch release) {
        try {
            assertTrue(release.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            throw new AssertionError("Stop interrupted a shared worker", interrupted);
        }
    }

    private static void stop(ExecutorService... workers) throws InterruptedException {
        for (ExecutorService pool : workers) {
            pool.shutdown();
        }
        for (ExecutorService pool : workers) {
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
