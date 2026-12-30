package art.arcane.iris.generation.runtime;

import art.arcane.iris.generation.hydrology.config.IrisHydrology;
import art.arcane.iris.generation.hydrology.engine.HydrologyRuntime;
import art.arcane.iris.generation.hydrology.plan.HydrologyPlanCache;
import art.arcane.iris.generation.hydrology.plan.HydrologyPlanStore;
import art.arcane.iris.generation.hydrology.plan.HydrologySettings;
import art.arcane.iris.generation.hydrology.plan.RegionKey;
import art.arcane.iris.generation.hydrology.plan.RegionPlan;
import art.arcane.iris.generation.hydrology.plan.WindowKey;
import art.arcane.iris.generation.hydrology.plan.WindowPlan;
import art.arcane.iris.generation.hydrology.plan.WindowPlanner;
import art.arcane.iris.generation.memory.MemoryBudget;
import art.arcane.iris.testsupport.FakeHydrology;
import art.arcane.iris.testsupport.TestBudgets;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

public class DetachedColumnLeaseTest {
    private static final WindowKey WINDOW = new WindowKey(-1, 0);
    private static final RegionKey REGION = new RegionKey(-1, 0);
    private static final HydrologySettings PERSISTENT = HydrologySettings.compile(
            new IrisHydrology().setEnabled(true).setPersist(true), FakeHydrology.SEED, 40, 0, 384);

    @Test
    public void ceilingRasterAndWaterCavesSharePlansUntilTheColumnReturns() {
        try (Fixture f = new Fixture()) {
            try (var lease = f.water.detachedColumnLease()) {
                assertNotNull(lease);
                assertFalse(f.water.raster(-17, 23).provisional());
                assertEquals(9, f.windows.size());
                assertEquals(4, f.regions.size());
                f.limit(0);
                f.water.waterCaves(-17, 23, 0);
                f.water.waterCaves(-16, 23, 0);
                assertEquals(9, f.windows.size());
                assertEquals(4, f.regions.size());
                assertEquals(0L, f.cache.windowEvictions());
                for (var shelf : f.budget.participants()) {
                    assertTrue(shelf.name(), shelf.weightBytes() > 0);
                }
            }
            f.assertTrimmed();
            assertEquals(9L, f.cache.windowEvictions());
            try (var next = f.water.detachedColumnLease()) {
                f.water.waterCaves(-17, 23, 0);
                assertEquals(18, f.windows.size());
                assertEquals(8, f.regions.size());
            }
            f.assertTrimmed();
        }
    }

    @Test
    public void nestedReadersKeepOnlyDemandedReadyEntriesAcrossABudgetCut() {
        try (Fixture f = new Fixture()) {
            f.limit(Long.MAX_VALUE);
            var window = f.cache.window(WINDOW);
            var region = f.cache.regionIfReady(REGION).orElseThrow();
            RegionKey unrelated = new RegionKey(20, 20);
            f.cache.demandRegion(unrelated).join();
            try (var first = f.water.detachedColumnLease(); var second = f.cache.detachedColumnLease()) {
                assertNotNull(second);
                assertSame(window, f.cache.window(WINDOW));
                assertSame(region, f.cache.demandRegion(REGION).join());
                first.close();
                first.close();
                f.limit(0);
                assertTrue(f.cache.regionIfReady(unrelated).isEmpty());
                assertSame(window, f.cache.windowIfReady(WINDOW).orElseThrow());
                assertSame(region, f.cache.regionIfReady(REGION).orElseThrow());
            }
            f.assertTrimmed();
            assertNotSame(window, f.cache.window(WINDOW));
            f.assertTrimmed();
        }
    }

    @Test
    public void speculativeAndEpochOnlyRequestsCannotOccupyTheColumnLease() {
        try (Fixture f = new Fixture(); var lease = f.water.detachedColumnLease()) {
            f.cache.prefetchWindow(WINDOW).join();
            f.cache.demandWindowsAround(-17, 23, -17, 23, 0, new Object()).join();
            f.assertTrimmed();
            assertEquals(List.of(WINDOW, WINDOW), f.windows);
            assertSame(f.cache.window(WINDOW), f.cache.window(WINDOW));
        }
    }

    @Test
    public void withdrawnEpochCanBeReplacedAndPromotedDemandSurvivesBothCancellations() {
        try (Fixture f = new Fixture(); var lease = f.water.detachedColumnLease()) {
            f.paused = true;
            Object stale = new Object();
            var withdrawn = f.cache.demandWindowsAround(-17, 23, -17, 23, 0, stale);
            f.cache.cancel(stale);
            assertTrue(withdrawn.isCompletedExceptionally());

            Object current = new Object();
            var prepared = f.cache.prepareWindowsAround(-17, 23, -17, 23, 0, current);
            var cancelled = f.cache.demandWindow(WINDOW);
            var joined = f.cache.demandWindow(WINDOW);
            f.cache.cancel(current);
            assertTrue(cancelled.cancel(false));
            assertFalse(joined.isDone());
            f.drain();
            assertTrue(joined.isDone());
            assertTrue(prepared.isDone());
            prepared.join();
            assertSame(joined.join(), f.cache.window(WINDOW));
            for (RegionKey key : WindowPlanner.lakeRegions(WINDOW)) {
                assertTrue(f.cache.regionIfReady(key).isPresent());
            }
            assertEquals(List.of(WINDOW), f.windows);
            assertEquals(WindowPlanner.lakeRegions(WINDOW).size(), f.regions.size());
        }
    }

    @Test
    public void latePublicationStaysUnpinnedDuringTheNextColumn() {
        try (Fixture f = new Fixture(); var first = f.water.detachedColumnLease()) {
            f.paused = true;
            var pending = f.cache.demandRegion(REGION);
            assertFalse(pending.isDone());
            first.close();
            try (var next = f.water.detachedColumnLease()) {
                f.drain();
                assertTrue(pending.isDone());
                f.assertTrimmed();
                var replacement = f.cache.demandRegion(REGION).join();
                assertNotSame(pending.join(), replacement);
                assertSame(replacement, f.cache.regionIfReady(REGION).orElseThrow());
            }
            f.assertTrimmed();
        }
    }

    @Test
    public void failingPlannerUnwindsBothShelvesAndTheNextColumnCanRetry() {
        try (Fixture f = new Fixture()) {
            var failure = new IllegalStateException("column plan failed");
            f.failure = failure;
            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                try (var lease = f.water.detachedColumnLease()) {
                    f.cache.window(WINDOW);
                }
            }));
            f.assertTrimmed();
            f.failure = null;
            try (var retry = f.water.detachedColumnLease()) {
                assertSame(f.cache.window(WINDOW), f.cache.window(WINDOW));
                assertEquals(List.of(WINDOW, WINDOW), f.windows);
            }
            f.assertTrimmed();
        }
    }

    @Test
    public void cacheCloseDropsQueuedWorkAndLateLeaseCloseIsHarmless() {
        try (Fixture f = new Fixture(); var lease = f.water.detachedColumnLease()) {
            f.cache.window(WINDOW);
            f.paused = true;
            var pending = f.cache.demandRegion(new RegionKey(20, 20));
            assertFalse(pending.isDone());
            int before = f.regions.size();
            f.water.close();
            assertTrue(pending.isCompletedExceptionally());
            assertNull(f.water.detachedColumnLease());
            lease.close();
            f.drain();
            assertEquals(before, f.regions.size());
            assertTrue(f.cache.windowIfReady(WINDOW).isEmpty());
            assertTrue(f.cache.regionIfReady(REGION).isEmpty());
            assertTrue(f.budget.participants().isEmpty());
        }
    }

    @Test
    public void overlappingColumnsShareOneCapAcrossWindowsAndRegions() {
        try (Fixture f = new Fixture()) {
            try (var outer = f.water.detachedColumnLease()) {
                var window = f.cache.window(WINDOW);
                int remaining = 64 - 1 - WindowPlanner.lakeRegions(WINDOW).size();
                try (var inner = f.water.detachedColumnLease()) {
                    for (int i = 0; i < remaining; i++) {
                        RegionKey key = new RegionKey(100 + i, 20);
                        assertSame(f.cache.demandRegion(key).join(), f.cache.regionIfReady(key).orElseThrow());
                    }
                    RegionKey overflow = new RegionKey(99, 20);
                    assertNotSame(f.cache.demandRegion(overflow).join(), f.cache.demandRegion(overflow).join());
                    assertTrue(f.cache.regionIfReady(overflow).isEmpty());
                }
                assertSame(window, f.cache.window(WINDOW));
                assertTrue(f.cache.regionIfReady(new RegionKey(100, 20)).isPresent());
            }
            f.assertTrimmed();
        }
    }

    @Test
    public void explicitOptInExcludesPublishedPreviewAndNonpersistentCaches() {
        try (Fixture live = new Fixture();
             Fixture preview = new Fixture(PERSISTENT, new PreviewWork());
             Fixture transientWater = new Fixture(FakeHydrology.settings(40), null)) {
            assertNull(live.water.generationLease());
            assertNotSame(live.cache.window(WINDOW), live.cache.window(WINDOW));
            live.assertTrimmed();
            live.cache.attachStore(mock(HydrologyPlanStore.class));
            assertNull(live.water.detachedColumnLease());
            assertNull(preview.water.detachedColumnLease());
            try (var original = preview.water.generationLease()) {
                assertNotNull(original);
            }
            assertNull(transientWater.water.detachedColumnLease());
            assertNull(FakeHydrology.disabled().detachedColumnLease());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final MemoryBudget budget = new MemoryBudget(() -> 0L);
        final List<WindowKey> windows = new ArrayList<>();
        final List<RegionKey> regions = new ArrayList<>();
        final ArrayDeque<Runnable> tickets = new ArrayDeque<>();
        final HydrologyPlanCache cache;
        final HydrologyRuntime water;
        boolean paused;
        IllegalStateException failure;

        Fixture() {
            this(PERSISTENT, null);
        }

        Fixture(HydrologySettings settings, PreviewWork preview) {
            // Complete publication and eviction inline unless the test needs a queued request.
            ExecutorService pool = mock(ExecutorService.class);
            doAnswer(call -> {
                Runnable ticket = call.getArgument(0, Runnable.class);
                if (paused) tickets.addLast(ticket);
                else ticket.run();
                return null;
            }).when(pool).execute(any(Runnable.class));
            cache = new HydrologyPlanCache(settings, key -> {
                regions.add(key);
                return new RegionPlan(key, List.of(), List.of());
            }, (key, lakes) -> {
                windows.add(key);
                if (failure != null) throw failure;
                return new WindowPlan(key, List.of(), List.of());
            }, pool, () -> false, budget, preview);
            water = new HydrologyRuntime(settings, cache, (key, plans) -> {
                throw new AssertionError("unexpected outline");
            }, (x, z) -> 64, () -> false, System::nanoTime, TestBudgets.unbounded());
        }

        void drain() {
            paused = false;
            while (!tickets.isEmpty()) tickets.removeFirst().run();
        }

        void limit(long bytes) {
            budget.participants().forEach(shelf -> shelf.limit(bytes));
        }

        void assertTrimmed() {
            assertEquals(2, budget.participants().size());
            for (var shelf : budget.participants()) {
                assertEquals(shelf.name(), 0L, shelf.weightBytes());
            }
        }

        @Override
        public void close() {
            water.close();
        }
    }
}
