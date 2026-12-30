package art.arcane.iris.auram.engine;

import art.arcane.iris.structure.object.IrisObjectRotation;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.Direction;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.WallSide;

/** Iris turns X, then Z, then Y. Positive Iris yaw takes north to west. */
record ForgeStateRotator(Function<BlockState, NativeBlockState> wrap) implements IrisObjectRotation.StateRotator {
    private static final Map<Direction, EnumProperty<WallSide>> WALL = Map.of(
            Direction.NORTH, BlockStateProperties.NORTH_WALL, Direction.SOUTH, BlockStateProperties.SOUTH_WALL,
            Direction.EAST, BlockStateProperties.EAST_WALL, Direction.WEST, BlockStateProperties.WEST_WALL);

    @Override
    public NativeBlockState rotate(IrisObjectRotation rotation, NativeBlockState block, int sx, int sy, int sz) {
        if (!rotation.canRotate() || !(block.nativeHandle() instanceof BlockState original)) return block;
        int x = quarter(rotation.getXRotation(spin(sx)));
        int z = quarter(rotation.getZRotation(spin(sz)));
        int y = quarter(rotation.getYRotation(spin(sy)));
        BlockState state = original;
        if (x == 2 && z == 2) {
            y = (y + 2) & 3;
        } else if (x != 0 || z != 0) {
            if ((x == 2 && z == 0) || (x == 0 && z == 2)) {
                state = upsideDown(state.mirror(x == 2 ? Mirror.LEFT_RIGHT : Mirror.FRONT_BACK));
            } else {
                state = tilt(state, x, z, block.isSolid());
                if (state == null) return null;
            }
        }
        // Delegate yaw to the block, including mod-specific shapes, rails, wire and 16-way signs.
        state = switch (y) {
            case 1 -> state.rotate(Rotation.COUNTERCLOCKWISE_90);
            case 2 -> state.rotate(Rotation.CLOCKWISE_180);
            case 3 -> state.rotate(Rotation.CLOCKWISE_90);
            default -> state;
        };
        return state == original ? block : wrap.apply(state);
    }

    // Match ModdedStateRotator's spin inputs before applying the pack's locked angles or clamps.
    private static int spin(int degrees) {
        return 90 * (int) Math.ceil(Math.abs(degrees % 360) / 90.0);
    }

    private static int quarter(double radians) {
        return IrisObjectRotation.nearestQuarter(Math.toDegrees(radians));
    }

    private static BlockState upsideDown(BlockState state) {
        if (state.hasProperty(BlockStateProperties.HALF)) state = state.cycle(BlockStateProperties.HALF);
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) state = state.cycle(BlockStateProperties.DOUBLE_BLOCK_HALF);
        if (state.hasProperty(BlockStateProperties.HANGING)) state = state.cycle(BlockStateProperties.HANGING);
        if (state.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)) state = state.cycle(BlockStateProperties.VERTICAL_DIRECTION);
        if (state.hasProperty(BlockStateProperties.FACING)) {
            Direction facing = state.getValue(BlockStateProperties.FACING);
            if (facing.getAxis().isVertical()) state = state.setValue(BlockStateProperties.FACING, facing.getOpposite());
        }
        if (state.hasProperty(BlockStateProperties.SLAB_TYPE)) {
            SlabType slab = state.getValue(BlockStateProperties.SLAB_TYPE);
            if (slab != SlabType.DOUBLE) {
                state = state.setValue(BlockStateProperties.SLAB_TYPE, slab == SlabType.TOP ? SlabType.BOTTOM : SlabType.TOP);
            }
        }
        if (state.hasProperty(BlockStateProperties.ATTACH_FACE)) {
            AttachFace face = state.getValue(BlockStateProperties.ATTACH_FACE);
            if (face != AttachFace.WALL) {
                state = state.setValue(BlockStateProperties.ATTACH_FACE,
                        face == AttachFace.FLOOR ? AttachFace.CEILING : AttachFace.FLOOR);
            }
        }
        if (state.hasProperty(BlockStateProperties.UP) && state.hasProperty(BlockStateProperties.DOWN)) {
            state = state.setValue(BlockStateProperties.UP, state.getValue(BlockStateProperties.DOWN))
                    .setValue(BlockStateProperties.DOWN, state.getValue(BlockStateProperties.UP));
        }
        return state;
    }

    // Minecraft's Rotation only turns around Y. Tilt the representable faces and axes in object space.
    private static BlockState tilt(BlockState original, int x, int z, boolean solid) {
        BlockState result = original;
        for (var property : original.getProperties()) {
            if (property instanceof DirectionProperty direction) {
                Direction target = turn(original.getValue(direction), x, z);
                if (direction.getPossibleValues().contains(target)) result = result.setValue(direction, target);
                else if (!solid) return null;
            }
        }
        var axis = original.hasProperty(BlockStateProperties.AXIS)
                ? BlockStateProperties.AXIS : BlockStateProperties.HORIZONTAL_AXIS;
        if (original.hasProperty(axis)) {
            Direction normal = Direction.fromAxisAndDirection(original.getValue(axis), Direction.AxisDirection.POSITIVE);
            Direction.Axis target = turn(normal, x, z).getAxis();
            if (axis.getPossibleValues().contains(target)) result = result.setValue(axis, target);
        }
        // A wall's "up" is its center post, independent of the four side heights.
        if (original.hasProperty(BlockStateProperties.NORTH_WALL)) {
            return connections(original, result, WALL, WallSide.NONE, x, z);
        }
        if (original.hasProperty(BlockStateProperties.NORTH_REDSTONE)) {
            return connections(original, result, RedStoneWireBlock.PROPERTY_BY_DIRECTION, RedstoneSide.NONE, x, z);
        }
        for (Direction face : Direction.values()) {
            var target = MultifaceBlock.getFaceProperty(face);
            if (!original.hasProperty(target)) continue;
            Direction source = reverse(face, x, z);
            result = result.setValue(target, original.getOptionalValue(MultifaceBlock.getFaceProperty(source)).orElse(false));
        }
        return result;
    }

    private static <T extends Enum<T> & StringRepresentable> BlockState connections(
            BlockState original, BlockState result, Map<Direction, EnumProperty<T>> properties, T none, int x, int z) {
        for (Direction face : Direction.Plane.HORIZONTAL) {
            var target = properties.get(face);
            if (!original.hasProperty(target)) continue;
            var source = properties.get(reverse(face, x, z));
            result = result.setValue(target, source == null ? none : original.getOptionalValue(source).orElse(none));
        }
        return result;
    }

    private static Direction turn(Direction face, int x, int z) {
        for (int i = 0; i < x; i++) face = face.getCounterClockWise(Direction.Axis.X);
        for (int i = 0; i < z; i++) face = face.getCounterClockWise(Direction.Axis.Z);
        return face;
    }

    private static Direction reverse(Direction face, int x, int z) {
        for (int i = 0; i < z; i++) face = face.getClockWise(Direction.Axis.Z);
        for (int i = 0; i < x; i++) face = face.getClockWise(Direction.Axis.X);
        return face;
    }
}
