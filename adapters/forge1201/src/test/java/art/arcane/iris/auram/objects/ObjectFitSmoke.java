package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Real atlas and vanilla block states. A finite test site replaces WorldGenRegion. */
public final class ObjectFitSmoke {
    private ObjectFitSmoke() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkGroundedSupport();
        int count = 0;
        for (Family family : Family.values()) {
            checkTerrain(ObjectAtlas.shape(family, 0, 0));
            for (int i = 0; i < family.variants(); i++) {
                for (int turn = 0; turn < 4; turn++) {
                    Shape s = ObjectAtlas.shape(family, i, turn);
                    checkShape(s, (turn & 1) == 0 ? -16 : -1, (turn & 2) == 0 ? 0 : 15);
                    count++;
                }
            }
        }
        require(count == 676, "atlas coverage");
        checkBoundaries();
        checkFailure(false);
        checkFailure(true);
        EnumSet<ObjectSchedule> seen = EnumSet.noneOf(ObjectSchedule.class);
        for (Habitat habitat : Habitat.values()) {
            ObjectSchedule schedule = ObjectSchedule.forHabitat(habitat);
            require(seen.add(schedule), "duplicate schedule");
            int[] expected = switch (schedule) {
                case PLAINS -> new int[]{52, 48, 46};
                case OSAKA -> new int[]{170, 167, 166};
                case PEAKS -> new int[]{96, 102, 99};
                case UMBRELLA_SAVANNA -> new int[]{99, 110, 99};
                case SKYREACH_PINES -> new int[]{135, 145, 141};
                case CAMBIAN_DRIFT -> new int[]{149, 127, 139};
                case TROPICAL_PLAINS -> new int[]{74, 90, 89};
                case MESA_HOODOOS -> new int[]{91, 104, 91};
                case AUTUMN_TUNDRA -> new int[]{196, 190, 203};
            };
            Block sapling = switch (habitat) {
                case UMBRELLA_SAVANNA -> Blocks.ACACIA_SAPLING;
                case CAMBIAN_DRIFT -> Blocks.DARK_OAK_SAPLING;
                case AUTUMN_TUNDRA, SKYREACH_PINES -> Blocks.SPRUCE_SAPLING;
                default -> Blocks.OAK_SAPLING;
            };
            require(ObjectRegion.saplingFor(habitat.biome()) == sapling, "sapling " + habitat);
            int total = 0, i = 0;
            for (long seed : new long[]{104729, -123456789, 8675309}) {
                Map<Long, Integer> first = run(schedule, seed, false);
                require(first.size() == expected[i++], "flat count " + schedule + " " + seed);
                require(first.equals(run(schedule, seed, true)), "order dependence");
                total += first.size();
            }
            System.out.println("Iris object flat sites " + schedule + " " + total + "/768");
        }
        require(seen.size() == ObjectSchedule.values().length, "missing schedule");
        System.out.println("Iris object fit passed " + count + " shapes");
    }

    // Exercise optional IDs directly. Vanilla bootstrap has no Grounded blocks to place on the pad.
    private static void checkGroundedSupport() {
        var allowed = Map.of(
                "grounded:grassy_earthen_clay", EnumSet.of(Family.UMBRELLA_THORN, Family.YOUNG_UMBRELLA_THORN,
                        Family.HOODOOS, Family.WINDOW_ARCH),
                "grounded:loam", EnumSet.of(Family.DRIFT_MAST, Family.MANGO_TREE),
                "grounded:grassy_permafrost", EnumSet.of(Family.GOLDEN_LARCH, Family.YOUNG_LARCH));
        for (Family family : Family.values()) {
            require(!ObjectFit.groundedSupport(family, null), "unknown block " + family);
            for (var entry : allowed.entrySet()) {
                var id = ResourceLocation.tryParse(entry.getKey());
                require(ObjectFit.groundedSupport(family, id) == entry.getValue().contains(family),
                        "soil scope " + family + " on " + id);
                var alien = ResourceLocation.tryBuild("other", id.getPath());
                require(!ObjectFit.groundedSupport(family, alien), "foreign soil " + family + " on " + alien);
            }
            for (String id : new String[]{"grounded:earthen_clay", "grounded:grassy_loam", "grounded:permafrost",
                    "grounded:dirt", "minecraft:air"}) {
                require(!ObjectFit.groundedSupport(family, ResourceLocation.tryParse(id)), "unexpected soil " + id);
            }
        }
    }

    private static void checkShape(Shape s, int x, int z) {
        ChunkPos center = new ChunkPos(x >> 4, z >> 4);
        Pad flat = new Pad(center);
        require(ObjectFit.place(flat, center, s, x, z) && flat.cells.size() == s.size(), "flat fit");
        for (int i = 0; i < s.size(); i++) {
            BlockPos pos = new BlockPos(x + s.dx(i), 80 + s.dy(i), z + s.dz(i));
            require(flat.cells.get(pos) == s.state(i), "altered shape");
        }
        require(flat.treeChecks == (s.family().tree() ? s.footCount() + 1 : 0), "sapling checks");
        Pad step = new Pad(center);
        if (s.footCount() == 1) {
            // A single central foot sets the whole base. There is no other foot to bridge to.
            step.level = 78;
            require(ObjectFit.place(step, center, s, x, z) && step.cells.size() == s.size()
                    && step.cells.get(new BlockPos(x, 78, z)) == s.state(0), "single foot");
        } else {
            step.low = new BlockPos(x + s.dx(0), 0, z + s.dz(0));
            step.drop = 2;
            require(ObjectFit.place(step, center, s, x, z) && step.cells.size() == s.size() + 2, "step fit");
            BlockState support = s.family().tree()
                    ? s.state(0).setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y)
                    : switch (s.family()) {
                        case CHALK_NEEDLES, CHALK_OUTCROP -> Blocks.CALCITE.defaultBlockState();
                        case WINDOW_ARCH, HOODOOS -> s.state(0);
                        default -> Blocks.STONE.defaultBlockState();
                    };
            for (int y = 78; y < 80; y++) {
                require(step.cells.get(step.low.above(y)) == support, "footing " + s.family());
            }
            step.cells.clear();
            step.calls = 0;
            step.drop = 3;
            reject(step, s, x, z);
        }

        Pad occupied = new Pad(center);
        int last = s.size() - 1;
        occupied.obstacle = new BlockPos(x + s.dx(last), 80 + s.dy(last), z + s.dz(last));
        for (var block : new Block[]{Blocks.CHEST, Blocks.OAK_LOG,
                Blocks.OAK_LEAVES, Blocks.WATER, Blocks.LAVA, Blocks.OAK_SAPLING, Blocks.POPPY, Blocks.STONE,
                Blocks.POWDER_SNOW, Blocks.SNOW_BLOCK, Blocks.DIRT, Blocks.GRASS_BLOCK}) {
            occupied.block = block.defaultBlockState();
            reject(occupied, s, x, z);
        }
        occupied.denied = occupied.obstacle;
        occupied.obstacle = null;
        reject(occupied, s, x, z);
        occupied.denied = new BlockPos(x, 80, z);
        reject(occupied, s, x, z);
        occupied.denied = null;
        occupied.obstacle = new BlockPos(x + s.dx(0), 79, z + s.dz(0));
        occupied.block = Blocks.WATER.defaultBlockState();
        reject(occupied, s, x, z);
        occupied.denied = occupied.obstacle;
        occupied.obstacle = null;
        reject(occupied, s, x, z);
        occupied.denied = null;
        occupied.sturdy = false;
        reject(occupied, s, x, z);
        occupied.sturdy = true;
        occupied.structure = true;
        reject(occupied, s, x, z);
        occupied.structure = false;
        occupied.unavailable = true;
        reject(occupied, s, x, z);
    }

    private static void reject(Pad site, Shape shape, int x, int z) {
        require(!ObjectFit.place(site, site.center, shape, x, z) && site.cells.isEmpty()
                && site.calls == 0, "partial rejection " + shape.family());
    }

    private static void checkTerrain(Shape s) {
        ChunkPos center = new ChunkPos(-1, -1);
        boolean mesa = s.family() == Family.HOODOOS || s.family() == Family.WINDOW_ARCH;
        boolean cold = switch (s.family()) {
            case SKYREACH_PINE, HIGHLAND_NEEDLES, GOLDEN_LARCH, YOUNG_LARCH -> true;
            default -> false;
        };
        for (Block top : new Block[]{Blocks.STONE, Blocks.TERRACOTTA, Blocks.RED_TERRACOTTA,
                Blocks.ORANGE_TERRACOTTA, Blocks.YELLOW_TERRACOTTA, Blocks.LIGHT_GRAY_TERRACOTTA,
                Blocks.BROWN_TERRACOTTA, Blocks.WHITE_TERRACOTTA, Blocks.RED_SAND, Blocks.RED_SANDSTONE}) {
            Pad pad = new Pad(center);
            pad.ground = top;
            pad.bed = Blocks.ORANGE_TERRACOTTA;
            pad.saplings = s.family().tree();
            if (mesa || (top == Blocks.STONE && !s.family().tree())) {
                require(ObjectFit.place(pad, center, s, -8, -8) && pad.cells.size() == s.size(), "rock " + top);
            } else {
                reject(pad, s, -8, -8);
            }
        }
        for (Block top : new Block[]{Blocks.AIR, Blocks.SAND, Blocks.GRAVEL, Blocks.WATER, Blocks.LAVA, Blocks.CHEST,
                Blocks.POWDER_SNOW, Blocks.SNOW_BLOCK, Blocks.OAK_LOG, Blocks.OAK_LEAVES, Blocks.RED_GLAZED_TERRACOTTA,
                Blocks.CLAY, Blocks.MUD, Blocks.MYCELIUM, Blocks.BEDROCK}) {
            Pad pad = new Pad(center);
            pad.ground = top;
            reject(pad, s, -8, -8);
        }
        if (mesa) {
            for (Block bed : new Block[]{Blocks.AIR, Blocks.WATER, Blocks.RED_SAND, Blocks.CHEST}) {
                Pad pad = new Pad(center);
                pad.ground = Blocks.RED_SAND;
                pad.bed = bed;
                reject(pad, s, -8, -8);
            }
        }
        if (s.family().tree()) {
            Pad pad = new Pad(center);
            pad.saplings = false;
            reject(pad, s, -8, -8);
        }
        for (boolean counted : new boolean[]{true, false}) {
            Pad pad = new Pad(center);
            pad.snow = true;
            pad.countSnow = counted;
            pad.ground = Blocks.PODZOL;
            if (cold) {
                require(ObjectFit.place(pad, center, s, -8, -8) && pad.cells.size() == s.size()
                        && pad.cells.get(new BlockPos(-8 + s.dx(0), 80, -8 + s.dz(0))) == s.state(0), "snow");
                pad.cells.clear();
                pad.calls = 0;
                pad.ground = s.family().tree() ? Blocks.STONE : Blocks.POWDER_SNOW;
            }
            reject(pad, s, -8, -8);
        }
    }

    private static void checkBoundaries() {
        ChunkPos center = new ChunkPos(-1, 0);
        Shape arch = ObjectAtlas.shape(Family.WINDOW_ARCH, 0, 0);
        Pad edge = new Pad(center);
        reject(edge, arch, 0, 0);
        require(edge.reads == 0, "foreign owner read");
        // A 17+ block arch must touch at least one neighboring chunk on every turn.
        int x = -8, z = 8;
        for (int i = 0; i < arch.size(); i++) {
            BlockPos cell = new BlockPos(x + arch.dx(i), 80 + arch.dy(i), z + arch.dz(i));
            ChunkPos chunk = new ChunkPos(cell);
            if (!chunk.equals(center)) {
                edge.missing = chunk;
                reject(edge, arch, x, z);
                require(edge.reads == 0, "read before all chunks available");
                edge.missing = null;
                edge.denied = cell;
                reject(edge, arch, x, z);
                edge.denied = null;
                edge.border = center;
                reject(edge, arch, x, z);
                break;
            }
        }
        require(edge.border != null, "arch seam not exercised");
        Shape hollow = ObjectAtlas.shape(Family.HOODOOS, 0, 0);
        Pad pit = new Pad(center);
        pit.obstacle = new BlockPos(x, 79, z);
        pit.block = Blocks.WATER.defaultBlockState();
        reject(pit, hollow, x, z);
        Pad high = new Pad(center);
        high.level = 319;
        reject(high, ObjectAtlas.shape(Family.DRIFT_MAST, 0, 0), x, z);
    }

    private static void checkFailure(boolean throwAfterWrite) {
        ChunkPos center = new ChunkPos(-1, -1);
        Pad site = new Pad(center);
        Shape shape = ObjectAtlas.shape(Family.SKYREACH_PINE, 0, 0);
        site.snow = true;
        site.failAt = throwAfterWrite ? shape.size() - 1 : 4;
        site.throwAfterWrite = throwAfterWrite;
        try {
            ObjectFit.place(site, center, shape, -8, -8);
            throw new AssertionError("swallowed write error");
        } catch (IllegalStateException expected) {
            require(expected.getSuppressed().length == 0 && site.cells.isEmpty(), "failed restore");
            require(site.calls == 2 * site.failAt + (throwAfterWrite ? 2 : 1), "retried failed commit");
        }
    }

    private static Map<Long, Integer> run(ObjectSchedule schedule, long seed, boolean reverse) {
        Map<Long, Integer> result = new HashMap<>();
        Map<Long, Long> owners = new HashMap<>();
        for (int n = 0; n < 256; n++) {
            int i = reverse ? 255 - n : n;
            ChunkPos center = new ChunkPos((i & 15) - 8, (i >> 4) - 8);
            Pad pad = new Pad(center);
            boolean placed = schedule.place(seed, center, pad);
            require(placed == !pad.cells.isEmpty(), "feature result");
            if (!placed) continue;
            result.put(center.toLong(), pad.cells.hashCode());
            for (BlockPos pos : pad.cells.keySet()) {
                long column = ChunkPos.asLong(pos.getX(), pos.getZ());
                Long previous = owners.put(column, center.toLong());
                require(previous == null || previous == center.toLong(), "competing footprints");
            }
        }
        return result;
    }

    private static final class Pad implements ObjectFit.Site {
        final ChunkPos center;
        final Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
        BlockPos low, obstacle, denied;
        BlockState block;
        Block ground = Blocks.GRASS_BLOCK, bed = Blocks.STONE;
        ChunkPos missing, border;
        BoundingBox checked;
        int drop, calls, reads, treeChecks, failAt = -1, level = 80;
        boolean structure, unavailable, foliage, snow, countSnow, throwAfterWrite;
        boolean sturdy = true, saplings = true;

        Pad(ChunkPos center) { this.center = center; }

        public boolean available(int cx, int cz) {
            require(Math.abs(cx - center.x) <= 1 && Math.abs(cz - center.z) <= 1, "far chunk");
            return !unavailable && (missing == null || missing.x != cx || missing.z != cz);
        }

        private int surface(int x, int z) {
            return low != null && x == low.getX() && z == low.getZ() ? level - drop : level;
        }

        public int firstAir(int x, int z) {
            reads++;
            require(available(x >> 4, z >> 4), "unavailable access");
            return surface(x, z) + (snow && countSnow ? 1 : 0);
        }

        public boolean permitted(BlockPos pos) {
            return !pos.equals(denied) && pos.getY() >= -64 && pos.getY() < 320
                    && (border == null || border.equals(new ChunkPos(pos)));
        }

        private BlockState original(BlockPos pos) {
            if (pos.equals(obstacle)) return block;
            int dy = pos.getY() - surface(pos.getX(), pos.getZ());
            if (dy == 0 && snow) return Blocks.SNOW.defaultBlockState();
            return (dy < -1 ? bed : dy == -1 ? ground : Blocks.AIR).defaultBlockState();
        }

        public BlockState state(BlockPos pos) {
            reads++;
            require(permitted(pos) && available(pos.getX() >> 4, pos.getZ() >> 4), "illegal read");
            BlockState written = cells.get(pos);
            return written != null ? written : original(pos);
        }

        public boolean sturdy(BlockPos pos, BlockState ground, boolean tree) {
            if (tree) treeChecks++;
            return sturdy && (!tree || saplings);
        }

        public boolean clearOfStructures(BoundingBox box) {
            checked = box;
            return !structure;
        }

        public boolean write(BlockPos pos, BlockState state) {
            require(permitted(pos) && available(pos.getX() >> 4, pos.getZ() >> 4), "illegal write");
            require(checked != null && checked.isInside(pos), "outside checked box");
            boolean fail = calls++ == failAt;
            if (fail && !throwAfterWrite) return false;
            if (cells.containsKey(pos)) {
                require(failAt >= 0 && calls > failAt && state == original(pos), "duplicate or bad restore");
                cells.remove(pos);
                return true;
            }
            if (state.getBlock() instanceof LeavesBlock) foliage = true;
            else require(!foliage, "solid after foliage");
            cells.put(pos, state);
            if (fail) throw new IllegalStateException("fixture write failed after mutation");
            return true;
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
