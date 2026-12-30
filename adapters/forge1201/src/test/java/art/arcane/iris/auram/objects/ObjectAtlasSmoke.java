package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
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
        MessageDigest fingerprint = sha256();
        int variants = 0, total = 0, feet = 0;
        for (Family family : Family.values()) {
            append(fingerprint, family + " " + family.seed() + " " + family.variants());
            for (int i = 0; i < family.variants(); i++) {
                Shape base = ObjectAtlas.shape(family, i, 0);
                variants++;
                total += base.size();
                feet += base.footCount();
                fingerprint(base, fingerprint);
                for (int t = 0; t < 4; t++) {
                    Shape s = ObjectAtlas.shape(family, i, t);
                    require(s == ObjectAtlas.shape(family, i, t - 4), "uncached rotation");
                    require(s.family() == family && s.size() == base.size(), "wrong family or size");
                    checkTurn(s, ObjectAtlas.shape(family, i, t + 1));
                    require(silhouettes.add(checkShape(s)), "duplicate silhouette");
                }
            }
            if (family == Family.CHALK_OUTCROP) {
                require(variants == 66 && total == 22847, "incomplete legacy atlas");
                checkDigest(fingerprint, "f58c4008e7e6c8a2de99a62ab4288de82d3d0eede63a371166aa5572002b0c7a");
            }
        }
        checkDigest(fingerprint, "66ba3db1169ea3f6a15210eeceff15b8b6cedc7a6f6e340b3723bc8979409eef");
        require(variants == 169 && silhouettes.size() == 676 && total == 63582 && feet == 6080, "incomplete atlas");
        System.out.println("Iris object atlas passed: " + variants + " shapes, " + total + " base cells, "
                + feet + " feet, " + silhouettes.size() + " silhouettes");
    }

    // Compare the actual decoded state and cell order to the independent IOA1 bake.
    // Registry names are stable across environments, unlike numeric registry IDs.
    private static void fingerprint(Shape shape, MessageDigest digest) {
        append(digest, Integer.toString(shape.size()));
        for (int i = 0; i < shape.size(); i++) {
            BlockState state = shape.state(i);
            String block = state.getBlockHolder().unwrapKey().orElseThrow().location().toString();
            if (state.getBlock() instanceof LeavesBlock) {
                block += " " + state.getValue(LeavesBlock.DISTANCE);
            } else if (shape.family().tree()) {
                block += " " + state.getValue(RotatedPillarBlock.AXIS).getName();
            }
            append(digest, shape.dx(i) + " " + shape.dy(i) + " " + shape.dz(i) + " " + block);
        }
    }

    private static void append(MessageDigest digest, String line) {
        digest.update(line.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static void checkDigest(MessageDigest digest, String expected) {
        String actual = HexFormat.of().formatHex(digest.digest());
        require(actual.equals(expected), "unexpected decoded atlas digest " + actual);
    }

    private static void checkTurn(Shape s, Shape next) {
        require(s.footCount() == next.footCount() && s.solidCount() == next.solidCount(), "rotated support counts");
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
                    require(switch (s.family()) {
                        case FIELD_OAK, MANGO_TREE -> state.is(Blocks.OAK_WOOD);
                        case WISTERIA, LEANING_WISTERIA -> state.is(Blocks.DARK_OAK_WOOD);
                        case UMBRELLA_THORN, YOUNG_UMBRELLA_THORN -> state.is(Blocks.ACACIA_WOOD);
                        case SKYREACH_PINE, GOLDEN_LARCH, YOUNG_LARCH -> state.is(Blocks.SPRUCE_WOOD);
                        case DRIFT_MAST, SNAPPED_DRIFT_MAST ->
                                state.is(Blocks.DARK_OAK_WOOD) || state.is(Blocks.STRIPPED_DARK_OAK_WOOD);
                        default -> false;
                    }, "wrong wood in " + s.family());
                    axes |= 1 << state.getValue(RotatedPillarBlock.AXIS).ordinal();
                } else {
                    require(state == state.getBlock().defaultBlockState(), "non-default rock state");
                }
                if (state.is(Blocks.CALCITE)) chalk++;
            }
        }
        require(!feet.isEmpty() && feet.size() == s.footCount() && solids.size() == s.solidCount(), "bad footing");
        require(s.minX() == left && s.maxX() == right && s.minZ() == back && s.maxZ() == front
                && s.height() == top + 1, "wrong bounds");
        for (int base = -16; base < 16; base++) {
            for (int edge : new int[]{left - 1, right + 1, back - 1, front + 1}) {
                require(Math.abs(((base + edge) >> 4) - (base >> 4)) <= 1, "edge outside writable neighbors");
            }
        }
        if (s.family().tree()) {
            require(feet.contains(BlockPos.ZERO) && cells.size() > solids.size(), "missing trunk or foliage");
            require(axes == 7 || s.family() == Family.YOUNG_UMBRELLA_THORN, "missing timber axis");
            checkLeaves(cells, solids);
            if (s.family() == Family.WISTERIA || s.family() == Family.LEANING_WISTERIA) {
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
