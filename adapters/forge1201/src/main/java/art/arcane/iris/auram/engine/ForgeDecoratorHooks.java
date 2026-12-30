package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.decoration.DecoratorPlatformHooks;
import art.arcane.iris.generation.mantle.EngineMantle;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.hunk.Hunk;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** DecoratorCore's attachment rules over the current hunk and planned mantle, without live chunk reads. */
record ForgeDecoratorHooks(Function<BlockState, NativeBlockState> wrap)
        implements DecoratorPlatformHooks.FaceFixer, DecoratorPlatformHooks.SurfaceSturdiness {
    @Override
    public boolean canGoOn(NativeBlockState surface, boolean upward) {
        return sturdy(surface, upward ? Direction.UP : Direction.DOWN);
    }

    @Override
    public NativeBlockState fixFaces(NativeBlockState block, Hunk<NativeBlockState> hunk, int localX, int localZ,
                                     int x, int y, int z, EngineMantle mantle) {
        if (!block.isVineBlock() || !(block.nativeHandle() instanceof BlockState original)) return block;
        var neighbors = new Neighbors(hunk, localX, localZ, x, y, z, mantle);
        boolean ceiling = neighbors.supports(Direction.UP);
        boolean vine = original.is(Blocks.VINE);
        boolean side = false;
        BlockState kept = original;
        BlockState rebuilt = original;
        for (Direction face : Direction.Plane.HORIZONTAL) {
            var property = MultifaceBlock.getFaceProperty(face);
            if (!original.hasProperty(property)) continue;
            boolean support = neighbors.supports(face);
            boolean keep = original.getValue(property) && (support || vine && (ceiling || neighbors.carries(face)));
            kept = kept.setValue(property, keep);
            rebuilt = rebuilt.setValue(property, support);
            side |= keep;
        }

        // Only add new sides if none of the requested sides survived.
        BlockState result = side ? kept : rebuilt;
        if (result.hasProperty(BlockStateProperties.UP)) result = result.setValue(BlockStateProperties.UP, ceiling);
        if (result.hasProperty(BlockStateProperties.DOWN)) {
            boolean floor = (!side || original.getValue(BlockStateProperties.DOWN)) && neighbors.supports(Direction.DOWN);
            result = result.setValue(BlockStateProperties.DOWN, floor);
        }
        if (!side && !hasFace(result)) {
            var fallback = result.hasProperty(BlockStateProperties.DOWN) ? BlockStateProperties.DOWN : BlockStateProperties.UP;
            if (result.hasProperty(fallback)) result = result.setValue(fallback, true);
        }
        return result == original ? block : wrap.apply(result);
    }

    private static boolean hasFace(BlockState state) {
        for (Direction face : Direction.values()) {
            if (MultifaceBlock.hasFace(state, face)) return true;
        }
        return false;
    }

    private static boolean sturdy(NativeBlockState block, Direction face) {
        return block != null && block.nativeHandle() instanceof BlockState state
                && state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
    }

    private record Neighbors(Hunk<NativeBlockState> hunk, int localX, int localZ, int x, int y, int z, EngineMantle mantle) {
        boolean supports(Direction face) {
            Direction attached = face.getOpposite();
            return sturdy(planned(face), attached) || sturdy(local(face), attached);
        }

        boolean carries(Direction side) {
            return carries(planned(Direction.UP), side) || carries(local(Direction.UP), side);
        }

        private static boolean carries(NativeBlockState block, Direction side) {
            return block != null && block.nativeHandle() instanceof BlockState state
                    && state.is(Blocks.VINE) && MultifaceBlock.hasFace(state, side);
        }

        private NativeBlockState planned(Direction face) {
            int yy = y + face.getStepY();
            if (mantle == null || yy < 0 || yy >= hunk.getHeight()) return null;
            return mantle.getMantle().get(x + face.getStepX(), yy, z + face.getStepZ(), NativeBlockState.class);
        }

        private NativeBlockState local(Direction face) {
            int xx = localX + face.getStepX();
            int yy = y + face.getStepY();
            int zz = localZ + face.getStepZ();
            return xx < 0 || xx >= hunk.getWidth() || yy < 0 || yy >= hunk.getHeight() || zz < 0 || zz >= hunk.getDepth()
                    ? null : hunk.get(xx, yy, zz);
        }
    }
}
