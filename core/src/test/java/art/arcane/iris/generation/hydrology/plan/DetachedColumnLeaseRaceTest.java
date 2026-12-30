package art.arcane.iris.generation.hydrology.plan;

import art.arcane.iris.generation.hydrology.config.IrisHydrology;
import art.arcane.iris.generation.memory.MemoryBudget;
import art.arcane.iris.testsupport.FakeHydrology;
import org.junit.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DetachedColumnLeaseRaceTest {
    private static final WindowKey KEY = new WindowKey(-1, 0);
    private static final RegionKey OTHER = new RegionKey(20, -20);
    private static final HydrologySettings SETTINGS = HydrologySettings.compile(
            new IrisHydrology().setEnabled(true).setPersist(true), FakeHydrology.SEED, 40, 0, 384);

    @Test(timeout = 60_000L)
    public void originalReaderLeavesFirst() throws Exception {
        overlap(true);
    }

    @Test(timeout = 60_000L)
    public void joiningReaderLeavesFirst() throws Exception {
        overlap(false);
    }

    private static void overlap(boolean originalLeavesFirst) throws Exception {
        var started = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var releaseOriginal = new CountDownLatch(1);
        var windows = new AtomicInteger();
        var regions = new AtomicInteger();
        var budget = new MemoryBudget(() -> 32L << 20);
        // One reader, one gated planner and a free worker for the independent region.
        var pool = Executors.newFixedThreadPool(3, task -> {
            Thread thread = new Thread(task, "detached-column-test");
            thread.setDaemon(true);
            return thread;
        });
        var detached = new HydrologyPlanCache(SETTINGS, key -> {
            regions.incrementAndGet();
            return new RegionPlan(key, List.of(), List.of());
        }, (key, lakes) -> {
            windows.incrementAndGet();
            started.countDown();
            await(publish);
            return new WindowPlan(key, List.of(), List.of());
        }, pool, () -> false, budget);
        var primary = new HydrologyPlanCache(SETTINGS, key -> {
            throw new AssertionError("unexpected primary region");
        }, (key, lakes) -> {
            throw new AssertionError("expected a stored window");
        }, pool, () -> false, budget);

        try {
            var store = mock(HydrologyPlanStore.class);
            when(store.readWindow(KEY)).thenReturn(Optional.of(new WindowPlan(KEY, List.of(), List.of())));
            primary.attachStore(store);
            assertNull(primary.detachedColumnLease());
            var live = primary.demandWindow(KEY).get(10, TimeUnit.SECONDS);
            assertSame(live, primary.windowIfReady(KEY).orElseThrow());

            var original = pool.submit(() -> {
                try (var lease = detached.detachedColumnLease()) {
                    assertNotNull(lease);
                    var pending = detached.demandWindow(KEY);
                    await(releaseOriginal);
                    return pending.get(10, TimeUnit.SECONDS);
                }
            });
            await(started);
            IndexedWindow shared;
            try (var joining = detached.detachedColumnLease()) {
                assertNotNull(joining);
                var pending = detached.demandWindow(KEY);
                assertFalse(pending.isDone());
                var other = detached.demandRegion(OTHER).get(10, TimeUnit.SECONDS);

                // The dependencies are already ready. The window itself will publish at zero.
                budget.participants().forEach(shelf -> shelf.limit(0L));
                assertTrue(primary.windowIfReady(KEY).isEmpty());
                assertSame(other, detached.regionIfReady(OTHER).orElseThrow());
                publish.countDown();
                shared = pending.get(10, TimeUnit.SECONDS);
                assertNotSame(live, shared);
                if (originalLeavesFirst) {
                    releaseOriginal.countDown();
                    assertSame(shared, original.get(10, TimeUnit.SECONDS));
                    assertRetained(detached, shared);
                }
            }
            if (!originalLeavesFirst) {
                assertRetained(detached, shared);
                releaseOriginal.countDown();
                assertSame(shared, original.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, windows.get());
            assertEquals(WindowPlanner.lakeRegions(KEY).size() + 1, regions.get());
            assertEquals(1L, detached.windowEvictions());
            assertTrue(detached.windowIfReady(KEY).isEmpty());
            assertTrue(detached.regionIfReady(OTHER).isEmpty());
            for (var shelf : budget.participants()) {
                assertEquals(shelf.name(), 0L, shelf.weightBytes());
            }
            verify(store).readWindow(KEY);
        } finally {
            publish.countDown();
            releaseOriginal.countDown();
            pool.shutdownNow();
            try {
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            } finally {
                detached.close();
                primary.close();
            }
        }
        assertTrue(budget.participants().isEmpty());
    }

    private static void assertRetained(HydrologyPlanCache cache, IndexedWindow shared) {
        // Observe before another demand can reattach or recompute a missing plan.
        cache.windowParticipant().limit(0L);
        cache.regionParticipant().limit(0L);
        assertSame(shared, cache.windowIfReady(KEY).orElseThrow());
        assertTrue(cache.regionIfReady(OTHER).isPresent());
        for (var region : WindowPlanner.lakeRegions(KEY)) {
            assertTrue(cache.regionIfReady(region).isPresent());
        }
    }

    private static void await(CountDownLatch gate) {
        try {
            assertTrue("column worker did not reach its checkpoint", gate.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
