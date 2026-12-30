package art.arcane.iris.generation.runtime;

import art.arcane.iris.generation.context.GenerationStoppedException;
import art.arcane.iris.generation.hydrology.config.IrisHydrology;
import art.arcane.iris.generation.hydrology.engine.HydrologyRuntime;
import art.arcane.iris.generation.hydrology.plan.HydrologyPlanCache;
import art.arcane.iris.generation.hydrology.plan.HydrologySettings;
import art.arcane.iris.generation.hydrology.plan.RegionKey;
import art.arcane.iris.generation.hydrology.plan.RegionPlan;
import art.arcane.iris.generation.hydrology.plan.WindowKey;
import art.arcane.iris.generation.hydrology.plan.WindowPlan;
import art.arcane.iris.generation.hydrology.plan.WindowPlanner;
import art.arcane.iris.generation.hydrology.raster.ChunkWaterRaster;
import art.arcane.iris.generation.hydrology.water.Pond;
import art.arcane.iris.generation.hydrology.water.PondKind;
import art.arcane.iris.generation.hydrology.water.PondMask;
import art.arcane.iris.generation.memory.MemoryBudget;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.testsupport.FakeHydrology;
import art.arcane.iris.testsupport.TestBudgets;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

public class PreviewWaterLeaseTest {
    private static final WindowKey KEY = new WindowKey(-1, 0);
    private static final RegionKey REGION = new RegionKey(-1, 0);
    private static final HydrologySettings SETTINGS = HydrologySettings.compile(
            new IrisHydrology().setEnabled(true).setPersist(false), 1337L, 40, 0, 384);

    @Test
    public void unleasedZeroAllowanceRecomputesAfterEveryDemand() {
        try (Fixture fixture = new Fixture()) {
            fixture.prepare();
            assertEquals(81, fixture.windows.size());
            assertEquals(9, fixture.windows.stream().distinct().count());
            assertEquals(360, fixture.regions.size());
            assertEquals(4, fixture.regions.stream().distinct().count());
            assertEquals(81L, fixture.cache.windowEvictions());
            assertEquals(0L, fixture.budget.budgetBytes());
        }
    }

    @Test
    public void coldPreviewPlansEachWindowAndLakeRegionOnceAtZeroAllowance() {
        comparePreparation(-17, 23, 9, 4);
    }

    @Test
    public void crossingTwoWindowSeamsAddsOnlyNewKeys() {
        comparePreparation(96, 0, 16, 6);
    }

    @Test
    public void coldGenerationBlocksForRealWaterAndWarmRastersDoNotReplan() throws Exception {
        generateTwice(false);
    }

    @Test
    public void warmPlansSurviveLossOfAllowanceDuringGeneration() throws Exception {
        generateTwice(true);
    }

    private static void generateTwice(boolean warmPlans) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if (warmPlans) {
                fixture.budget.participants().forEach(shelf -> shelf.limit(1L << 30));
                for (int z = -1; z <= 1; z++) {
                    for (int x = -2; x <= 0; x++) {
                        fixture.cache.demandWindow(new WindowKey(x, z)).join();
                    }
                }
                assertEquals(9, fixture.windows.size());
                assertTrue(fixture.cache.windowIfReady(KEY).isPresent());
            }

            // Record real raster requests and force both plan limits to zero after every returned raster.
            List<ChunkWaterRaster> generated = new ArrayList<>();
            HydrologyRuntime water = spy(fixture.water);
            doAnswer(call -> {
                ChunkWaterRaster raster = (ChunkWaterRaster) call.callRealMethod();
                generated.add(raster);
                fixture.rebalance();
                return raster;
            }).when(water).raster(anyInt(), anyInt());

            IrisEngine engine = mock(IrisEngine.class);
            IrisComplex complex = mock(IrisComplex.class);
            EngineMode mode = mock(EngineMode.class);
            IrisDimension dimension = mock(IrisDimension.class);
            setField(IrisEngine.class, engine, "previewWork", fixture.preview);
            setField(IrisEngine.class, engine, "platformHooks", mock(EnginePlatformHooks.class));
            setField(IrisComplex.class, complex, "terrainEngine", engine);
            setField(IrisComplex.class, complex, "hydrologyRuntime", water);
            setField(IrisComplex.class, complex, "effectiveChunks", new ThreadSlots<>(() -> new EffectiveWater.Chunks(false)));
            when(engine.isPreview()).thenReturn(true);
            when(engine.previewWork()).thenReturn(fixture.preview);
            when(engine.getDimension()).thenReturn(dimension);
            when(engine.getComplex()).thenReturn(complex);
            when(complex.getHydrologyRuntime()).thenReturn(water);
            when(complex.naturalTrueHeight(anyInt(), anyInt())).thenReturn(64);
            when(engine.getMode()).thenReturn(mode);
            when(engine.acquireGenerationLease("chunk_generate")).thenReturn(GenerationSessionLease.noop());

            // Stop at the water boundary, before block painting. Keep both generation scopes real.
            doCallRealMethod().when(complex).prepareGenerationWater(-17, 23);
            doAnswer(call -> {
                complex.prepareGenerationWater(-17, 23);
                return null;
            }).when(mode).generateLand(eq(-17 << 4), eq(23 << 4), any(), isNull(), eq(false), eq(0L), isNull());
            doCallRealMethod().when(engine).generateLand(-17 << 4, 23 << 4, null, null, null);
            for (int pass = 0; pass < 2; pass++) {
                generated.clear();
                engine.generateLand(-17 << 4, 23 << 4, null, null, null);
                assertEquals(9, generated.size());
                for (ChunkWaterRaster raster : generated) {
                    assertFalse("Generation cannot consume provisional map previews", raster.provisional());
                }
                assertEquals(70, generated.get(4).waterHead(8, 8));
                assertEquals(9, fixture.windows.size());
                assertEquals(4, fixture.regions.size());
                fixture.assertReleased();
            }
        }
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    public void nestedMapPreviewsStayNonblockingAndRestoreBlockingDemand() {
        try (Fixture fixture = new Fixture()) {
            try (var outer = fixture.water.preview()) {
                assertSame(ChunkWaterRaster.PROVISIONAL, fixture.water.raster(-18, 22));
                try (var inner = fixture.water.preview()) {
                    assertSame(ChunkWaterRaster.PROVISIONAL, fixture.water.raster(-17, 22));
                }
                assertSame(ChunkWaterRaster.PROVISIONAL, fixture.water.raster(-16, 22));
                fixture.assertReleased();
            }
            assertEquals(70, fixture.water.raster(-17, 23).waterHead(8, 8));
            fixture.assertReleased();
        }
    }

    @Test
    public void overlappingCallersKeepProtectionUntilTheLastHandleCloses() throws Exception {
        ExecutorService peer = Executors.newSingleThreadExecutor();
        try (Fixture fixture = new Fixture()) {
            try (var first = fixture.water.generationLease()) {
                var window = fixture.cache.demandWindow(KEY).join();
                try (var second = peer.submit(fixture.water::generationLease).get(5, TimeUnit.SECONDS)) {
                    assertNotNull(first);
                    assertNotNull(second);
                    assertNotSame(first, second);
                    assertSame(ChunkWaterRaster.PROVISIONAL, peer.submit(() -> {
                        try (var map = fixture.water.preview()) {
                            return fixture.water.raster(-18, 22);
                        }
                    }).get(5, TimeUnit.SECONDS));
                    first.close();
                    first.close();
                    assertSame(window, peer.submit(() -> fixture.cache.demandWindow(KEY).join()).get(5, TimeUnit.SECONDS));
                    try (var nested = fixture.water.generationLease()) {
                        assertSame(window, fixture.cache.demandWindow(KEY).join());
                    }
                    assertSame(window, fixture.cache.demandWindow(KEY).join());
                }
                fixture.assertReleased();
            }
        } finally {
            peer.shutdownNow();
        }
    }

    @Test
    public void closingReleasesBothShelvesAndAnotherPreviewCannotBorrowThePlans() {
        try (Fixture first = new Fixture(); Fixture revision = new Fixture()) {
            try (var lease = first.cache.previewLease(); var other = revision.cache.previewLease()) {
                var window = first.cache.demandWindow(KEY).join();
                var lake = first.cache.demandRegion(REGION).join();
                assertSame(window, first.cache.previewWindow(KEY).join());
                assertSame(lake, first.cache.previewRegion(REGION).join());
                assertNotSame(window, revision.cache.demandWindow(KEY).join());
                assertNotSame(lake, revision.cache.demandRegion(REGION).join());
                assertEquals(List.of(KEY), revision.windows);
            }
            first.assertReleased();
            revision.assertReleased();
            try (var next = first.cache.previewLease()) {
                first.cache.demandWindow(KEY).join();
                assertEquals(List.of(KEY, KEY), first.windows);
                assertEquals(2, first.regions.stream().filter(REGION::equals).count());
            }
        }
    }

    @Test
    public void failedWindowsAndCancelledRegionDependenciesCanRetryInsideTheLease() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            IllegalStateException failure = new IllegalStateException("failed window");
            fixture.failWindow = failure;
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> fixture.cache.awaitPlan(fixture.cache.demandWindow(KEY))));
            var recovered = fixture.cache.demandWindow(KEY).join();
            assertSame(recovered, fixture.cache.demandWindow(KEY).join());
            assertEquals(List.of(KEY, KEY), fixture.windows);

            WindowKey far = new WindowKey(32, -32);
            RegionKey dependency = WindowPlanner.lakeRegions(far).getFirst();
            fixture.cancelRegion = dependency;
            assertThrows(CancellationException.class, () -> fixture.cache.awaitPlan(fixture.cache.demandWindow(far)));
            assertFalse(fixture.cache.windowIfReady(far).isPresent());
            assertFalse(fixture.cache.regionIfReady(dependency).isPresent());
            assertEquals(far, fixture.cache.demandWindow(far).join().plan().key());
            assertEquals(2, fixture.regions.stream().filter(dependency::equals).count());
            assertEquals(List.of(KEY, KEY, far), fixture.windows);
        }
    }

    @Test
    public void cancellingOneDemandDoesNotPoisonTheOtherWaiter() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            fixture.paused = true;
            var cancelled = fixture.cache.demandRegion(REGION);
            var waiting = fixture.cache.demandRegion(REGION);
            assertTrue(cancelled.cancel(false));
            assertFalse(waiting.isDone());
            fixture.drain();
            assertTrue(waiting.isDone());
            assertSame(waiting.join(), fixture.cache.demandRegion(REGION).join());
            assertEquals(List.of(REGION), fixture.regions);
        }
    }

    @Test
    public void withdrawnDemandAndItsRegionsCanBeReplacedBeforeOldTicketsRun() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            fixture.paused = true;
            Object epoch = new Object();
            var withdrawn = fixture.cache.demandWindowsAround(-17, 23, -17, 23, 0, epoch);
            assertFalse(withdrawn.isDone());
            fixture.cache.cancel(epoch);
            assertTrue(withdrawn.isCompletedExceptionally());

            var replacement = fixture.cache.demandWindow(KEY);
            assertFalse(replacement.isDone());
            fixture.drain();
            assertTrue(replacement.isDone());
            assertSame(replacement.join(), fixture.cache.demandWindow(KEY).join());
            assertEquals(List.of(KEY), fixture.windows);
            assertEquals(WindowPlanner.lakeRegions(KEY), fixture.regions);
        }
    }

    @Test
    public void promotingQueuedPrefetchRetainsItsRegionDependencies() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            fixture.paused = true;
            var speculative = fixture.cache.prefetchWindow(KEY);
            var wanted = fixture.cache.demandWindow(KEY);
            assertFalse(wanted.isDone());
            fixture.drain();
            assertTrue(wanted.isDone());
            assertTrue(speculative.isDone());
            assertSame(wanted.join(), speculative.join());
            assertSame(wanted.join(), fixture.cache.demandWindow(KEY).join());
            for (RegionKey key : WindowPlanner.lakeRegions(KEY)) {
                fixture.cache.demandRegion(key).join();
            }
            assertEquals(WindowPlanner.lakeRegions(KEY), fixture.regions);
        }
    }

    @Test(timeout = 60_000L)
    public void stopRejectsReadyPlansAndCloseCancelsOutstandingWork() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            fixture.cache.demandWindow(KEY).join();
            fixture.paused = true;
            var pending = fixture.cache.demandRegion(new RegionKey(8, -8));
            assertFalse(pending.isDone());
            assertEquals(1, fixture.tickets.size());
            fixture.preview.requestStop();
            assertNull(fixture.water.generationLease());
            assertThrows(GenerationStoppedException.class, () -> fixture.cache.awaitPlan(pending));
            assertThrows(GenerationStoppedException.class, () -> fixture.water.raster(-17, 23));
            assertTrue(fixture.cache.demandWindow(KEY).isCompletedExceptionally());
            assertTrue(fixture.cache.demandRegion(REGION).isCompletedExceptionally());
            fixture.preview.awaitQuiescence(0);
            fixture.cache.close();
            assertNull(fixture.cache.previewLease());
            assertTrue(pending.isCompletedExceptionally());
            int started = fixture.regions.size();
            fixture.drain();
            assertEquals(started, fixture.regions.size());
            assertFalse(fixture.cache.windowIfReady(KEY).isPresent());
            assertTrue(fixture.budget.participants().isEmpty());
        }
    }

    @Test
    public void theSixtyFourPlanLimitIsSharedByWindowsAndTheirRegions() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            var first = fixture.cache.demandWindow(KEY).join();
            int remaining = 64 - 1 - WindowPlanner.lakeRegions(KEY).size();
            for (int i = 0; i < remaining; i++) {
                fixture.cache.demandRegion(new RegionKey(100 + i, 0)).join();
            }
            RegionKey last = new RegionKey(100 + remaining - 1, 0);
            RegionKey overflow = new RegionKey(100 + remaining, 0);
            assertSame(fixture.cache.demandRegion(last).join(), fixture.cache.demandRegion(last).join());
            try (var overlapping = fixture.water.generationLease()) {
                assertNotSame(fixture.cache.demandRegion(overflow).join(), fixture.cache.demandRegion(overflow).join());
            }
            assertSame(first, fixture.cache.demandWindow(KEY).join());
            assertEquals(65, fixture.regions.size());
        }
    }

    @Test
    public void speculativeRequestsDoNotConsumeLeaseSlots() {
        try (Fixture fixture = new Fixture(); var lease = fixture.cache.previewLease()) {
            fixture.cache.previewRegion(REGION).join();
            assertFalse(fixture.cache.regionIfReady(REGION).isPresent());
            fixture.cache.prefetchRegion(REGION).join();
            assertFalse(fixture.cache.regionIfReady(REGION).isPresent());
            var demanded = fixture.cache.demandRegion(REGION).join();
            assertSame(demanded, fixture.cache.demandRegion(REGION).join());
            assertEquals(List.of(REGION, REGION, REGION), fixture.regions);
        }
    }

    @Test
    public void gameplayStillEvictsAtZeroAllowance() {
        try (Fixture game = new Fixture(-17, 23, true, null); var ignored = game.cache.previewLease()) {
            assertNull(ignored);
            assertNull(game.water.generationLease());
            assertNull(FakeHydrology.disabled().generationLease());
            assertNotSame(game.cache.demandWindow(KEY).join(), game.cache.demandWindow(KEY).join());
            assertEquals(List.of(KEY, KEY), game.windows);
            game.assertReleased();
        }
    }

    private static void comparePreparation(int x, int z, int windows, int regions) {
        try (Fixture ample = new Fixture(x, z, false, new PreviewWork());
             Fixture pressure = new Fixture(x, z, true, new PreviewWork())) {
            List<ChunkWaterRaster> expected = ample.prepare();
            List<ChunkWaterRaster> actual;
            try (var lease = pressure.water.generationLease()) {
                actual = pressure.prepare();
            }
            pressure.assertReleased();
            assertEquals(90, expected.getFirst().waterHead(8, 8));
            assertEquals(70, expected.get(4).waterHead(8, 8));
            for (int i = 0; i < 9; i++) {
                assertRasterEquals(expected.get(i), actual.get(i));
            }
            assertEquals(windows, ample.windows.size());
            assertEquals(windows, ample.windows.stream().distinct().count());
            assertEquals(regions, ample.regions.size());
            assertEquals(regions, ample.regions.stream().distinct().count());
            assertEquals("window starts, region starts=" + pressure.regions.size(), windows, pressure.windows.size());
            assertEquals("region starts", regions, pressure.regions.size());
            assertEquals(ample.windows, pressure.windows);
            assertEquals(ample.regions, pressure.regions);
        }
    }

    private static void assertRasterEquals(ChunkWaterRaster expected, ChunkWaterRaster actual) {
        assertFalse(expected.provisional());
        assertFalse(actual.provisional());
        assertEquals(expected.empty(), actual.empty());
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if (!expected.empty()) {
                    assertEquals(expected.terrainHeight(x, z), actual.terrainHeight(x, z));
                }
                assertEquals(expected.bankOffset(x, z), actual.bankOffset(x, z), 0D);
                assertEquals(expected.waterHead(x, z), actual.waterHead(x, z));
                assertEquals(expected.role(x, z), actual.role(x, z));
                assertEquals(expected.tier(x, z), actual.tier(x, z));
                assertEquals(expected.featureId(x, z), actual.featureId(x, z));
                assertEquals(expected.fluid(x, z), actual.fluid(x, z));
                assertEquals(expected.rock(x, z), actual.rock(x, z));
                assertEquals(expected.caveCeiling(x, z), actual.caveCeiling(x, z));
                assertEquals(expected.valleyCaveCeiling(x, z), actual.valleyCaveCeiling(x, z));
                assertEquals(expected.shoreDistance(x, z), actual.shoreDistance(x, z));
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final int x;
        private final int z;
        private final MemoryBudget budget;
        private final PreviewWork preview;
        private final boolean pressure;
        private final List<Runnable> tickets = new ArrayList<>();
        private boolean paused;
        private IllegalStateException failWindow;
        private RegionKey cancelRegion;
        private final List<WindowKey> windows = new ArrayList<>();
        private final List<RegionKey> regions = new ArrayList<>();
        private final HydrologyPlanCache cache;
        private final HydrologyRuntime water;

        Fixture() {
            this(-17, 23, true, new PreviewWork());
        }

        Fixture(int x, int z, boolean pressure, PreviewWork preview) {
            this.x = x;
            this.z = z;
            this.preview = preview;
            this.pressure = pressure;
            budget = pressure ? new MemoryBudget(() -> 0L) : TestBudgets.unbounded();
            // Run every ticket to completion, including post-publication eviction, before the next demand.
            ExecutorService direct = mock(ExecutorService.class);
            doAnswer(call -> {
                Runnable ticket = call.getArgument(0, Runnable.class);
                if (paused) {
                    tickets.add(ticket);
                } else {
                    ticket.run();
                }
                return null;
            }).when(direct).execute(any(Runnable.class));
            cache = new HydrologyPlanCache(SETTINGS, this::region, this::window, direct, () -> false, budget, preview);
            water = new HydrologyRuntime(SETTINGS, cache, (key, plans) -> {
                throw new AssertionError("A generated raster must use demanded plans");
            }, (bx, bz) -> 64, () -> false, System::nanoTime, TestBudgets.unbounded());
        }

        private RegionPlan region(RegionKey key) {
            regions.add(key);
            if (key.equals(cancelRegion)) {
                cancelRegion = null;
                throw new CancellationException("cancelled region");
            }
            int bx = (x - 1) << 4;
            int bz = (z - 1) << 4;
            List<Pond> lakes = key.equals(RegionKey.containing(bx, bz))
                    ? List.of(pond(1L, PondKind.LAKE, 90, bx, bz)) : List.of();
            return new RegionPlan(key, List.of(), lakes);
        }

        private WindowPlan window(WindowKey key, List<RegionPlan> plans) {
            windows.add(key);
            if (failWindow != null) {
                IllegalStateException failure = failWindow;
                failWindow = null;
                throw failure;
            }
            assertEquals(WindowPlanner.lakeRegions(key), plans.stream().map(RegionPlan::key).toList());
            List<Pond> ponds = key.equals(WindowKey.containing(x << 4, z << 4))
                    ? List.of(pond(2L, PondKind.NATURAL, 70, x << 4, z << 4)) : List.of();
            return new WindowPlan(key, List.of(), ponds);
        }

        private static Pond pond(long id, PondKind kind, int level, int x, int z) {
            PondMask mask = new PondMask(x + 2, z + 2, 4, 4, 4, new long[]{0xffffL});
            return new Pond(id, kind, level, level - 6, x + 18, z + 2, level + 1f, mask, 0L, 0,
                    "water", x + 8, z + 8);
        }

        List<ChunkWaterRaster> prepare() {
            List<ChunkWaterRaster> rasters = new ArrayList<>();
            for (int i = 0; i < 9; i++) {
                rasters.add(water.raster(x + i % 3 - 1, z + i / 3 - 1));
                rebalance();
            }
            return rasters;
        }

        void drain() {
            paused = false;
            tickets.forEach(Runnable::run);
            tickets.clear();
        }

        void rebalance() {
            budget.startWindow();
            budget.rebalance();
            if (pressure) {
                // Rebalancing can grant neededBytes to a shelf that now holds leased entries.
                budget.participants().forEach(shelf -> shelf.limit(0L));
            }
        }

        void assertReleased() {
            assertEquals(2, budget.participants().size());
            for (MemoryBudget.Participant shelf : budget.participants()) {
                assertEquals(shelf.name(), 0L, shelf.weightBytes());
            }
        }

        @Override
        public void close() {
            water.close();
            assertTrue(budget.participants().isEmpty());
        }
    }
}
