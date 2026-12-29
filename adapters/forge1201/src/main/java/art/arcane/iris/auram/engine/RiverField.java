package art.arcane.iris.auram.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiPredicate;
import java.util.function.IntBinaryOperator;

import static art.arcane.iris.auram.engine.TerrainColumn.WATER_TOP;

/** Sea-level coastal drainage. Both samplers read the original Iris terrain, never the carved result. */
final class RiverField {
    private static final int TILE = 512;
    private static final int STEP = 64;
    private static final int SIDE = TILE / STEP + 1;
    private static final int CELLS = SIDE * SIDE;
    private static final int BANK = 52;
    private static final int POOL_RADIUS = 22;
    // Center jitter 64 + half tile 256 + point jitter 16 + warped pool and bank (22 + 5 + 52).
    // Corner cutting stays inside the control points. Include overlapping owners even across negative edges.
    private static final int REACH = 416;
    private static final int CACHE_SIDE = 32;

    private final long seed;
    private final IntBinaryOperator naturalGround;
    private final BiPredicate<Integer, Integer> seaIntent;
    private final AtomicReferenceArray<Plan> plans = new AtomicReferenceArray<>(CACHE_SIDE * CACHE_SIDE);

    RiverField(long seed, IntBinaryOperator naturalGroundY, BiPredicate<Integer, Integer> seaIntent) {
        this.seed = seed;
        this.naturalGround = naturalGroundY;
        this.seaIntent = seaIntent;
    }

    long sample(int x, int z, int naturalGroundY) {
        if (naturalGroundY <= WATER_TOP - 8) {
            return TerrainColumn.pack(naturalGroundY, false);
        }
        int pool = naturalGroundY;
        int channel = naturalGroundY;
        int lastX = Math.floorDiv(x - TILE / 2 + REACH, TILE);
        int lastZ = Math.floorDiv(z - TILE / 2 + REACH, TILE);
        for (int tx = Math.floorDiv(x - TILE / 2 - REACH, TILE) + 1; tx <= lastX; tx++) {
            for (int tz = Math.floorDiv(z - TILE / 2 - REACH, TILE) + 1; tz <= lastZ; tz++) {
                List<Point> course = course(tx, tz);
                if (course.isEmpty()) {
                    continue;
                }
                pool = Math.min(pool, poolFloor(course.get(0), x, z, naturalGroundY));
                channel = Math.min(channel, channelFloor(course, x, z, naturalGroundY));
            }
        }
        // Compare whole blocks. A submerged bank, an existing sea floor, and the pool at the source
        // do not become river biomes simply because a path runs nearby.
        int ground = Math.min(pool, channel);
        boolean pond = pool < WATER_TOP && pool < naturalGroundY;
        return TerrainColumn.pack(ground, !pond && channel < WATER_TOP && channel < naturalGroundY);
    }

    private static int poolFloor(Point source, int x, int z, int natural) {
        double dx = x - source.x;
        double dz = z - source.z;
        if (Math.abs(dx) > POOL_RADIUS + BANK + 5 || Math.abs(dz) > POOL_RADIUS + BANK + 3) {
            return natural;
        }
        double distance = Math.hypot(dx + 5 * Math.sin(dz / 9), dz + 3 * Math.sin(dx / 6));
        return cut(natural, distance, POOL_RADIUS, 8);
    }

    private static int channelFloor(List<Point> course, int x, int z, int natural) {
        int ground = natural;
        int segments = course.size() - 1;
        for (int i = 0; i < segments; i++) {
            Point a = course.get(i);
            Point b = course.get(i + 1);
            // The channel widens from 5 to 9 blocks on either side of its center line.
            if (x < Math.min(a.x, b.x) - (BANK + 9) || x > Math.max(a.x, b.x) + (BANK + 9)
                    || z < Math.min(a.z, b.z) - (BANK + 9) || z > Math.max(a.z, b.z) + (BANK + 9)) {
                continue;
            }
            double dx = b.x - a.x;
            double dz = b.z - a.z;
            double projection = ((x - a.x) * dx + (z - a.z) * dz) / (dx * dx + dz * dz);
            double t = Math.max(0, Math.min(1, projection));
            double distance = Math.hypot(x - a.x - t * dx, z - a.z - t * dz);
            ground = Math.min(ground, cut(natural, distance, 5 + 4 * (i + t) / segments, 4));
        }
        return ground;
    }

    /** Parabolic bed, then a smooth bank that meets unmodified ground with zero additional slope. */
    private static int cut(int natural, double distance, double radius, int depth) {
        if (distance >= radius + BANK) {
            return natural;
        }
        if (distance <= radius) {
            double fraction = distance / radius;
            return (int) Math.round(WATER_TOP - depth * (1 - fraction * fraction));
        }
        double t = (distance - radius) / BANK;
        return (int) Math.round(WATER_TOP + (natural - WATER_TOP) * t * t * (3 - 2 * t));
    }

    private record Plan(int tileX, int tileZ, List<Point> course) {}

    private List<Point> course(int tx, int tz) {
        int slot = Math.floorMod(tz, CACHE_SIDE) * CACHE_SIDE + Math.floorMod(tx, CACHE_SIDE);
        Plan cached = plans.get(slot);
        if (cached != null && cached.tileX == tx && cached.tileZ == tz) {
            return cached.course;
        }
        // Concurrent misses may repeat work. Never hold a cache lock during engine callbacks.
        List<Point> course = plan(tx, tz);
        plans.set(slot, new Plan(tx, tz, course));
        return course;
    }

    private List<Point> plan(int tx, int tz) {
        var random = new SplittableRandom(seed ^ 341873128712L * tx ^ 132897987541L * tz);
        int originX = tx * TILE + random.nextInt(-64, 65);
        int originZ = tz * TILE + random.nextInt(-64, 65);
        Point[] points = new Point[CELLS];
        int[] heights = new int[CELLS];
        double[] costs = new double[CELLS];
        Arrays.fill(costs, Double.POSITIVE_INFINITY);
        boolean hasSea = false;
        boolean hasSource = false;
        for (int i = 0; i < CELLS; i++) {
            int x = originX + i % SIDE * STEP + random.nextInt(-16, 17);
            int z = originZ + i / SIDE * STEP + random.nextInt(-16, 17);
            points[i] = new Point(x, z);
            heights[i] = naturalGround.applyAsInt(x, z);
            if (heights[i] <= WATER_TOP - 10 && seaIntent.test(x, z)) {
                costs[i] = 0;
                hasSea = true;
            }
            hasSource |= sourceHeight(heights[i]);
        }
        if (!hasSea || !hasSource) {
            return List.of();
        }
        List<Point> course = route(points, heights, costs);
        if (course.isEmpty()) {
            return course;
        }
        course = smooth(smooth(course));
        // A coarse edge can cross a ridge between samples. Reject the entire course, never a segment.
        Point previous = course.get(0);
        for (Point point : course) {
            if (high(point) || high(previous.mix(point, 0.5))) {
                return List.of();
            }
            previous = point;
        }
        return List.copyOf(course);
    }

    private boolean high(Point point) {
        return naturalGround.applyAsInt((int) Math.round(point.x), (int) Math.round(point.z)) > 96;
    }

    private static boolean sourceHeight(int y) {
        return y >= 68 && y <= 84;
    }

    /** Multi-source Dijkstra from deep sea. Prefer a long inland reach with little excavation.
     * Scanning the small lattice in row order breaks equal-cost ties independently of query order. */
    private static List<Point> route(Point[] points, int[] heights, double[] costs) {
        int[] downstream = new int[CELLS];
        Arrays.fill(downstream, -1);
        double[] inland = new double[CELLS];
        boolean[] visited = new boolean[CELLS];
        int source = -1;
        double bestScore = 0;
        while (true) {
            int next = -1;
            double cheapest = Double.POSITIVE_INFINITY;
            for (int i = 0; i < CELLS; i++) {
                if (!visited[i] && costs[i] < cheapest) {
                    cheapest = costs[i];
                    next = i;
                }
            }
            if (next < 0) {
                break;
            }
            visited[next] = true;
            if (sourceHeight(heights[next]) && inland[next] >= 225 && inland[next] <= 600) {
                double score = inland[next] - 0.65 * (cheapest - inland[next]);
                if (score > bestScore) {
                    source = next;
                    bestScore = score;
                }
            }
            int col = next % SIDE;
            int row = next / SIDE;
            for (int z = Math.max(0, row - 1); z <= Math.min(SIDE - 1, row + 1); z++) {
                for (int x = Math.max(0, col - 1); x <= Math.min(SIDE - 1, col + 1); x++) {
                    int i = z * SIDE + x;
                    if (visited[i] || heights[i] > 88 || (heights[next] > WATER_TOP && heights[i] <= WATER_TOP)) {
                        continue;
                    }
                    double step = points[i].distance(points[next]);
                    double cost = cheapest + step + 2 * Math.max(0, heights[i] - 68)
                            + 4 * Math.max(0, heights[next] - heights[i]);
                    if (cost < costs[i]) {
                        costs[i] = cost;
                        downstream[i] = next;
                        inland[i] = inland[next] + (heights[i] > WATER_TOP ? step : 0);
                    }
                }
            }
        }
        if (source < 0) {
            return List.of();
        }
        List<Point> course = new ArrayList<>();
        for (int i = source; i >= 0; i = downstream[i]) {
            course.add(points[i]);
        }
        return course;
    }

    private record Point(double x, double z) {
        double distance(Point other) {
            return Math.hypot(x - other.x, z - other.z);
        }

        Point mix(Point other, double t) {
            return new Point(x + t * (other.x - x), z + t * (other.z - z));
        }
    }

    private static List<Point> smooth(List<Point> course) {
        List<Point> result = new ArrayList<>(course.size() * 2);
        result.add(course.get(0));
        for (int i = 1; i < course.size(); i++) {
            Point a = course.get(i - 1);
            Point b = course.get(i);
            result.add(a.mix(b, 0.25));
            result.add(a.mix(b, 0.75));
        }
        result.add(course.get(course.size() - 1));
        return result;
    }
}
