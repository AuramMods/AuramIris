package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Fit a rigid surface cut without excavating terrain or leaving unsupported rubble. */
final class ObjectFit {
    private ObjectFit() {}

    interface Site {
        boolean available(int cx, int cz);
        int firstAir(int x, int z);
        boolean permitted(BlockPos pos);
        BlockState state(BlockPos pos);
        boolean sturdy(BlockPos ground, BlockState state, boolean tree);
        boolean clearOfStructures(BoundingBox box);
        boolean write(BlockPos pos, BlockState state);
    }

    static boolean place(Site site, ChunkPos center, Shape shape, int x, int z) {
        if (x >> 4 != center.x || z >> 4 != center.z) return false;
        int left = x + shape.minX(), right = x + shape.maxX();
        int back = z + shape.minZ(), front = z + shape.maxZ();
        for (int cx = Math.min(x, left) >> 4; cx <= Math.max(x, right) >> 4; cx++) {
            for (int cz = Math.min(z, back) >> 4; cz <= Math.max(z, front) >> 4; cz++) {
                if (Math.abs(cx - center.x) > 1 || Math.abs(cz - center.z) > 1
                        || !site.available(cx, cz)) return false;
            }
        }

        // A cluster may have an empty origin, so check the actual anchor separately.
        int start = site.firstAir(x, z);
        boolean tree = shape.family().tree();
        if (!supported(site, new BlockPos(x, start - 1, z), tree)) return false;
        int bottom = start, base = start;
        int[] feet = new int[shape.footCount()];
        for (int i = 0; i < feet.length; i++) {
            int fx = x + shape.dx(i), fz = z + shape.dz(i);
            int y = site.firstAir(fx, fz);
            bottom = Math.min(bottom, y);
            base = Math.max(base, y);
            if (base - bottom > 2 || !supported(site, new BlockPos(fx, y - 1, fz), tree)) return false;
            feet[i] = y;
        }
        if (!site.permitted(new BlockPos(x, base, z))
                || !site.clearOfStructures(new BoundingBox(left, bottom - 1, back,
                        right, base + shape.height() - 1, front))) return false;

        // Atlas feet are unique columns. Added wood below them cannot shorten a leaf path:
        // no foliage exists below the base, and the first step back up already hits wood.
        Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
        for (int i = 0; i < feet.length; i++) {
            if (feet[i] == base) continue;
            BlockState support = tree
                    ? shape.state(i).setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y)
                    : switch (shape.family()) {
                        case CHALK_NEEDLES, CHALK_OUTCROP -> Blocks.CALCITE.defaultBlockState();
                        default -> Blocks.STONE.defaultBlockState();
                    };
            for (int y = feet[i]; y < base; y++) {
                plan.put(new BlockPos(x + shape.dx(i), y, z + shape.dz(i)), support);
            }
        }
        for (int i = 0; i < shape.size(); i++) {
            plan.put(new BlockPos(x + shape.dx(i), base + shape.dy(i), z + shape.dz(i)), shape.state(i));
        }
        for (BlockPos pos : plan.keySet()) {
            if (!site.permitted(pos)) return false;
            BlockState old = site.state(pos);
            if (!safe(old)) return false;
            if (old.is(Blocks.TALL_GRASS)) {
                boolean lower = old.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER;
                if (!plan.containsKey(lower ? pos.above() : pos.below())) return false;
            } else if (!old.is(Blocks.AIR) && !old.is(Blocks.GRASS) && !old.is(Blocks.FERN)) {
                return false;
            }
        }

        // Foundation, solids, then foliage. No edge-update pass may write to unvalidated neighbors.
        for (var cell : plan.entrySet()) {
            if (!site.write(cell.getKey(), cell.getValue())) {
                throw new IllegalStateException("Rejected validated Iris object write at " + cell.getKey());
            }
        }
        return true;
    }

    private static boolean supported(Site site, BlockPos pos, boolean tree) {
        if (!site.permitted(pos) || !site.permitted(pos.above())) return false;
        BlockState state = site.state(pos);
        boolean soil = state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT) || state.is(Blocks.PODZOL) || state.is(Blocks.MOSS_BLOCK);
        boolean rock = state.is(Blocks.STONE) || state.is(Blocks.ANDESITE) || state.is(Blocks.DIORITE)
                || state.is(Blocks.GRANITE) || state.is(Blocks.CALCITE) || state.is(Blocks.TUFF);
        return (soil || (!tree && rock)) && safe(state) && site.sturdy(pos, state, tree);
    }

    private static boolean safe(BlockState state) {
        return !state.hasBlockEntity() && state.getFluidState().isEmpty()
                && !state.is(BlockTags.FEATURES_CANNOT_REPLACE)
                && !state.is(BlockTags.LOGS) && !state.is(BlockTags.LEAVES);
    }
}
