package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Run standalone or from ForgeSmokeSuite with 1.20.1 vanilla registries. */
public final class ObjectAtlasSmoke {
    private ObjectAtlasSmoke() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Set<Set<BlockPos>> silhouettes = new HashSet<>();
        int total = 0;
        for (Family family : Family.values()) {
            for (int i = 0; i < family.variants(); i++) {
                Shape base = ObjectAtlas.shape(family, i, 0);
                total += base.size();
                for (int t = 0; t < 4; t++) {
                    Shape s = ObjectAtlas.shape(family, i, t);
                    require(s == ObjectAtlas.shape(family, i, t - 4), "uncached rotation");
                    require(s.family() == family && s.size() == base.size(), "wrong family or size");
                    checkTurn(s, ObjectAtlas.shape(family, i, t + 1));
                    require(silhouettes.add(checkShape(s)), "duplicate silhouette");
                }
            }
        }
        require(silhouettes.size() == 264 && total == 22847, "incomplete atlas");
        System.out.println("Iris object atlas passed: " + total + " base cells, " + silhouettes.size() + " silhouettes");
    }

    private static void checkTurn(Shape s, Shape next) {
        for (int i = 0; i < s.size(); i++) {
            require(next.dx(i) == -s.dz(i) && next.dz(i) == s.dx(i) && next.dy(i) == s.dy(i), "wrong turn");
            BlockState expected = s.state(i);
            if (s.family().tree() && i < s.solidCount()) {
                var axis = switch (expected.getValue(RotatedPillarBlock.AXIS)) {
                    case X -> Direction.Axis.Z;
                    case Y -> Direction.Axis.Y;
                    case Z -> Direction.Axis.X;
                };
                expected = expected.setValue(RotatedPillarBlock.AXIS, axis);
            }
            require(next.state(i) == expected, "wrong rotated state");
        }
    }

    private static Set<BlockPos> checkShape(Shape s) {
        Map<BlockPos, BlockState> cells = new HashMap<>();
        Set<BlockPos> solids = new HashSet<>();
        Set<BlockPos> feet = new HashSet<>();
        int leafX = 0, leafZ = 0, jungle = 0, cherry = 0, chalk = 0, axes = 0;
        int left = 16, right = -16, back = 16, front = -16, top = 0;
        for (int i = 0; i < s.size(); i++) {
            int x = s.dx(i), y = s.dy(i), z = s.dz(i);
            var pos = new BlockPos(x, y, z);
            var state = s.state(i);
            require(cells.put(pos, state) == null, "duplicate voxel");
            require(!state.isAir() && state.getFluidState().isEmpty() && !state.hasBlockEntity(), "unsafe state");
            left = Math.min(left, x);
            right = Math.max(right, x);
            back = Math.min(back, z);
            front = Math.max(front, z);
            top = Math.max(top, y);
            if (state.getBlock() instanceof LeavesBlock) {
                require(i >= s.solidCount() && s.family().tree(), "leaf order");
                require(!state.getValue(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.WATERLOGGED), "leaf flags");
                leafX += x;
                leafZ += z;
                if (state.is(Blocks.JUNGLE_LEAVES)) jungle++;
                if (state.is(Blocks.CHERRY_LEAVES)) cherry++;
            } else {
                require(i < s.solidCount() && (i < s.footCount()) == (y == 0), "foot order");
                solids.add(pos);
                if (y == 0) feet.add(pos);
                if (s.family().tree()) {
                    require(state.is(s.family() == Family.FIELD_OAK ? Blocks.OAK_WOOD : Blocks.DARK_OAK_WOOD), "wrong wood");
                    axes |= 1 << state.getValue(RotatedPillarBlock.AXIS).ordinal();
                }
                if (state.is(Blocks.CALCITE)) chalk++;
            }
        }
        require(s.minX() == left && s.maxX() == right && s.minZ() == back && s.maxZ() == front
                && s.height() == top + 1, "wrong bounds");
        for (int base = -16; base < 16; base++) {
            for (int edge : new int[]{left - 1, right + 1, back - 1, front + 1}) {
                require(Math.abs(((base + edge) >> 4) - (base >> 4)) <= 1, "edge outside writable neighbors");
            }
        }
        if (s.family().tree()) {
            require(feet.contains(BlockPos.ZERO) && axes == 7, "missing trunk or axis");
            checkLeaves(cells, solids);
            if (s.family() != Family.FIELD_OAK) {
                require(jungle >= 50 && cherry > 0, "missing wisteria bloom");
                double offset = Math.hypot(leafX, leafZ) / (cells.size() - solids.size());
                require(s.family() == Family.WISTERIA ? offset < 1.5 : offset > 2, "wrong canopy lean");
            }
        } else if (s.family() == Family.CHALK_NEEDLES || s.family() == Family.CHALK_OUTCROP) {
            require(chalk > 50 && (s.family() == Family.CHALK_NEEDLES ? s.height() >= 13 : s.height() <= 7), "chalk profile");
        }

        // Every tree connects to its trunk. Isolated rubble still has to reach solid footing.
        var queue = new ArrayDeque<>(s.family().tree() ? Set.of(BlockPos.ZERO) : feet);
        solids.removeAll(queue);
        while (!queue.isEmpty()) {
            BlockPos pos = queue.remove();
            for (Direction d : Direction.values()) {
                BlockPos next = pos.relative(d);
                if (solids.remove(next)) queue.add(next);
            }
        }
        require(solids.isEmpty(), "floating solid");
        return Set.copyOf(cells.keySet());
    }

    private static void checkLeaves(Map<BlockPos, BlockState> cells, Set<BlockPos> wood) {
        cells.forEach((pos, state) -> {
            if (wood.contains(pos)) return;
            int distance = 7;
            for (Direction d : Direction.values()) {
                BlockPos next = pos.relative(d);
                if (wood.contains(next)) distance = 1;
                else if (cells.containsKey(next)) distance = Math.min(distance, 1 + cells.get(next).getValue(LeavesBlock.DISTANCE));
            }
            require(distance <= 6 && state.getValue(LeavesBlock.DISTANCE) == distance, "unsupported leaf");
        });
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
