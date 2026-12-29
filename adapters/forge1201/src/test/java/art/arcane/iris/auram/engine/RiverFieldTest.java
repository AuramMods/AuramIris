package art.arcane.iris.auram.engine;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static art.arcane.iris.auram.engine.TerrainColumn.WATER_TOP;

/** Standalone Java 17 regression tests. The sloping coast deliberately straddles negative tile edges. */
public final class RiverFieldTest {
    private static final long SEED = 104729L;
    private static final int MIN_X = -576;
    private static final int MIN_Z = -144;
    private static final int WIDTH = 448;
    private static final int HEIGHT = 224;

    public static void main(String[] args) throws Exception {
        connectedCoast();
        windingReach();
        cacheAndEviction();
        simultaneousMisses();
        System.out.println("PASS RiverField connected coast, bends, roles, seams, eviction and concurrent queries");
    }

    private static int natural(int x, int z) {
        return Math.min(79, Math.max(38, WATER_TOP - Math.floorDiv(x + 225, 8)));
    }

    private static boolean sea(int x, int z) {
        return x >= -225;
    }

    private static long sample(RiverField field, int x, int z) {
        return field.sample(x, z, natural(x, z));
    }

    private static void connectedCoast() {
        RiverField field = new RiverField(SEED, RiverFieldTest::natural, RiverFieldTest::sea);
        long[] columns = new long[WIDTH * HEIGHT];
        int channels = 0;
        for (int i = 0; i < columns.length; i++) {
            int x = MIN_X + i % WIDTH;
            int z = MIN_Z + i / WIDTH;
            long column = columns[i] = sample(field, x, z);
            int ground = TerrainColumn.groundY(column);
            require(ground <= natural(x, z), "raised natural ground");
            require(TerrainColumn.waterY(column) == Math.max(WATER_TOP, ground), "wrong surface");
            if (TerrainColumn.channel(column)) {
                require(ground < WATER_TOP && ground < natural(x, z), "dry or unchanged channel");
                channels++;
            }
            if (i % WIDTH != 0) checkSlope(column, columns[i - 1]);
            if (i >= WIDTH) checkSlope(column, columns[i - WIDTH]);
        }
        require(channels > 1000, "no sustained channel");
        require(sample(field, -490, -24) == TerrainColumn.pack(54, false), "pond");
        require(sample(field, -390, -21) == TerrainColumn.pack(58, true), "channel");
        require(sample(field, -400, 0) == TerrainColumn.pack(63, false), "bank");
        require(sample(field, -166, -10) == TerrainColumn.pack(55, false), "uncut sea");
        require(field.sample(-390, -21, -43) == TerrainColumn.pack(-43, false), "deep floor");

        // Walk from the bowl to natural deep sea through actual source water, never diagonal corners.
        boolean[] reached = new boolean[columns.length];
        var queue = new ArrayDeque<Integer>();
        int start = (-24 - MIN_Z) * WIDTH + (-490 - MIN_X);
        reached[start] = true;
        queue.add(start);
        while (!queue.isEmpty()) {
            int i = queue.remove();
            if (i % WIDTH > 0) visit(i - 1, columns, reached, queue);
            if (i % WIDTH < WIDTH - 1) visit(i + 1, columns, reached, queue);
            if (i >= WIDTH) visit(i - WIDTH, columns, reached, queue);
            if (i < columns.length - WIDTH) visit(i + WIDTH, columns, reached, queue);
        }
        require(reached[(-10 - MIN_Z) * WIDTH + (-140 - MIN_X)], "pond stops short of deep sea");
        RiverField reverse = new RiverField(SEED, RiverFieldTest::natural, RiverFieldTest::sea);
        for (int i = columns.length - 1; i >= 0; i--) {
            int x = MIN_X + i % WIDTH;
            int z = MIN_Z + i / WIDTH;
            require(columns[i] == sample(reverse, x, z), "reordered samples changed the field");
            require(!TerrainColumn.channel(columns[i]) || reached[i], "disconnected channel");
        }
        RiverField other = new RiverField(-9876L, RiverFieldTest::natural, RiverFieldTest::sea);
        require(sample(other, -390, -21) != sample(field, -390, -21), "seed ignored");
        RiverField lakeOnly = new RiverField(SEED, RiverFieldTest::natural, (x, z) -> false);
        require(sample(lakeOnly, -390, -21) == TerrainColumn.pack(79, false), "missing sea intent");
    }

    // This seed has a single channel here. Measure its midpoint, not the varying width of the banks.
    private static void windingReach() {
        RiverField field = new RiverField(-9876L, RiverFieldTest::natural, RiverFieldTest::sea);
        int low = Integer.MAX_VALUE;
        int high = Integer.MIN_VALUE;
        int previous = 0;
        int travel = 0;
        for (int x = -440; x < -280; x++) {
            int first = Integer.MAX_VALUE;
            int last = Integer.MIN_VALUE;
            int count = 0;
            for (int z = MIN_Z; z < MIN_Z + HEIGHT; z++) {
                if (TerrainColumn.channel(sample(field, x, z))) {
                    first = Math.min(first, z);
                    last = z;
                    count++;
                }
            }
            require(count >= 5 && count == last - first + 1, "missing or split channel");
            int twiceCenter = first + last;
            low = Math.min(low, twiceCenter);
            high = Math.max(high, twiceCenter);
            if (x > -440) travel += Math.abs(twiceCenter - previous);
            previous = twiceCenter;
        }
        require(high - low >= 32 && travel - (high - low) >= 24, "straightened 160-block reach");
    }

    private static void visit(int i, long[] columns, boolean[] reached, ArrayDeque<Integer> queue) {
        if (!reached[i] && TerrainColumn.groundY(columns[i]) < WATER_TOP) {
            reached[i] = true;
            queue.add(i);
        }
    }

    private static void checkSlope(long a, long b) {
        require(Math.abs(TerrainColumn.groundY(a) - TerrainColumn.groundY(b)) <= 2, "abrupt bank or tile seam");
    }

    private static void cacheAndEviction() {
        AtomicInteger calls = new AtomicInteger();
        RiverField field = new RiverField(SEED, (x, z) -> {
            calls.incrementAndGet();
            return natural(x, z);
        }, RiverFieldTest::sea);
        long expected = sample(field, -390, -21);
        int cold = calls.get();
        require(cold > 0 && cold < 3000, "unbounded cold sampling");
        require(expected == sample(field, -390, -21) && calls.get() == cold, "cache hit recomputed");
        // One full cache period in Z conflicts with every owner of the first query.
        sample(field, -390, -21 + 512 * 32);
        int afterConflict = calls.get();
        require(expected == sample(field, -390, -21) && calls.get() > afterConflict, "eviction drift");
    }

    private static void simultaneousMisses() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        RiverField field = new RiverField(SEED, (x, z) -> {
            if (entered.getCount() > 0) {
                entered.countDown();
                try {
                    require(entered.await(10, TimeUnit.SECONDS), "locked while calling terrain");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            return natural(x, z);
        }, RiverFieldTest::sea);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> sample(field, -390, -21));
            var second = pool.submit(() -> sample(field, -390, -21));
            long expected = TerrainColumn.pack(58, true);
            require(first.get() == expected && second.get() == expected, "racing miss changed channel");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
