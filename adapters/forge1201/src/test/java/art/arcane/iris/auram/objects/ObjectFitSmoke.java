package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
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
        int count = 0;
        for (Family family : Family.values()) {
            for (int i = 0; i < family.variants(); i++) {
                for (int turn = 0; turn < 4; turn++) {
                    Shape s = ObjectAtlas.shape(family, i, turn);
                    checkShape(s, (turn & 1) == 0 ? -16 : -1, (turn & 2) == 0 ? 0 : 15);
                    count++;
                }
            }
        }
        require(count == 264, "atlas coverage");
        checkFailure();
        for (ObjectSchedule schedule : ObjectSchedule.values()) {
            int total = 0;
            for (long seed : new long[]{104729, -123456789, 8675309}) {
                Map<Long, Integer> first = run(schedule, seed, false);
                require(!first.isEmpty() && first.equals(run(schedule, seed, true)), "order dependence");
                total += first.size();
            }
            System.out.println("Iris object flat sites " + schedule + " " + total + "/768");
        }
        System.out.println("Iris object fit passed " + count + " shapes");
    }

    private static void checkShape(Shape s, int x, int z) {
        ChunkPos center = new ChunkPos(x >> 4, z >> 4);
        Pad flat = new Pad(center);
        require(ObjectFit.place(flat, center, s, x, z) && flat.cells.size() == s.size(), "flat fit");
        for (int i = 0; i < s.size(); i++) {
            BlockPos pos = new BlockPos(x + s.dx(i), 80 + s.dy(i), z + s.dz(i));
            require(flat.cells.get(pos) == s.state(i), "altered shape");
        }
        Pad step = new Pad(center);
        step.low = new BlockPos(x + s.dx(0), 0, z + s.dz(0));
        step.drop = 2;
        require(ObjectFit.place(step, center, s, x, z) && step.cells.size() == s.size() + 2, "step fit");
        for (int y = 78; y < 80; y++) {
            BlockState state = step.cells.get(step.low.above(y));
            if (s.family().tree()) {
                require(state == s.state(0).setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y), "mixed timber");
            } else {
                require(state.is(Blocks.STONE) || state.is(Blocks.CALCITE), "rock footing");
            }
        }
        step.cells.clear();
        step.drop = 3;
        reject(step, s, x, z);

        Pad occupied = new Pad(center);
        int last = s.size() - 1;
        occupied.obstacle = new BlockPos(x + s.dx(last), 80 + s.dy(last), z + s.dz(last));
        for (var block : new net.minecraft.world.level.block.Block[]{Blocks.CHEST, Blocks.OAK_LOG,
                Blocks.OAK_LEAVES, Blocks.WATER, Blocks.OAK_SAPLING, Blocks.POPPY, Blocks.STONE}) {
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
        occupied.obstacle = null;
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
        require(!ObjectFit.place(site, site.center, shape, x, z) && site.cells.isEmpty(), "partial rejection");
    }

    private static void checkFailure() {
        ChunkPos center = new ChunkPos(-1, -1);
        Pad site = new Pad(center);
        site.failAt = 4;
        try {
            ObjectFit.place(site, center, ObjectAtlas.shape(Family.WISTERIA, 0, 0), -8, -8);
            throw new AssertionError("swallowed write error");
        } catch (IllegalStateException expected) {
            require(site.cells.size() == 4 && site.calls == 5, "retried failed commit");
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
        int drop, calls, failAt = -1;
        boolean structure, unavailable, foliage;
        boolean sturdy = true;

        Pad(ChunkPos center) { this.center = center; }

        public boolean available(int cx, int cz) {
            require(Math.abs(cx - center.x) <= 1 && Math.abs(cz - center.z) <= 1, "far chunk");
            return !unavailable;
        }

        public int firstAir(int x, int z) {
            require(available(x >> 4, z >> 4), "unavailable access");
            return low != null && x == low.getX() && z == low.getZ() ? 80 - drop : 80;
        }

        public boolean permitted(BlockPos pos) {
            return !pos.equals(denied) && pos.getY() >= -64 && pos.getY() < 320;
        }

        public BlockState state(BlockPos pos) {
            require(permitted(pos), "illegal read");
            if (pos.equals(obstacle)) return block;
            return (pos.getY() < firstAir(pos.getX(), pos.getZ()) ? Blocks.GRASS_BLOCK : Blocks.AIR).defaultBlockState();
        }

        public boolean sturdy(BlockPos pos, BlockState ground, boolean tree) { return sturdy; }
        public boolean clearOfStructures(BoundingBox box) { return !structure; }

        public boolean write(BlockPos pos, BlockState state) {
            if (calls++ == failAt) return false;
            require(permitted(pos) && available(pos.getX() >> 4, pos.getZ() >> 4), "illegal write");
            if (state.getBlock() instanceof LeavesBlock) foliage = true;
            else require(!foliage, "solid after foliage");
            require(cells.put(pos, state) == null, "duplicate write");
            return true;
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
