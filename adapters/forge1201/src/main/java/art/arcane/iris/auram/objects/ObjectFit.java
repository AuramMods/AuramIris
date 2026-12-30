package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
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
    private static final int NO_SURFACE = Integer.MIN_VALUE;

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
        Family family = shape.family();
        int start = surface(site, x, z, family);
        if (start == NO_SURFACE) return false;
        int bottom = start, base = start;
        int[] feet = new int[shape.footCount()];
        for (int i = 0; i < feet.length; i++) {
            int fx = x + shape.dx(i), fz = z + shape.dz(i);
            int y = surface(site, fx, fz, family);
            if (y == NO_SURFACE) return false;
            bottom = Math.min(bottom, y);
            base = Math.max(base, y);
            if (base - bottom > 2) return false;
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
            BlockState support = family.tree()
                    ? shape.state(i).setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y)
                    : switch (family) {
                        case CHALK_NEEDLES, CHALK_OUTCROP -> Blocks.CALCITE.defaultBlockState();
                        case HOODOOS, WINDOW_ARCH -> shape.state(i);
                        default -> Blocks.STONE.defaultBlockState();
                    };
            for (int y = feet[i]; y < base; y++) {
                plan.put(new BlockPos(x + shape.dx(i), y, z + shape.dz(i)), support);
            }
        }
        for (int i = 0; i < shape.size(); i++) {
            plan.put(new BlockPos(x + shape.dx(i), base + shape.dy(i), z + shape.dz(i)), shape.state(i));
        }
        BlockState[] before = new BlockState[plan.size()];
        int index = 0;
        for (BlockPos pos : plan.keySet()) {
            if (!site.permitted(pos)) return false;
            BlockState old = site.state(pos);
            if (!safe(old)) return false;
            before[index++] = old;
            if (old.is(Blocks.TALL_GRASS)) {
                boolean lower = old.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER;
                if (!plan.containsKey(lower ? pos.above() : pos.below())) return false;
            } else if (old.is(Blocks.SNOW)) {
                // A heightmap may ignore thin snow. Only clear it directly over viable ground.
                BlockPos ground = pos.below();
                if (!cold(family) || !site.permitted(ground)
                        || !supported(site, ground, site.state(ground), family)) return false;
            } else if (!old.is(Blocks.AIR) && !old.is(Blocks.GRASS) && !old.is(Blocks.FERN)) {
                return false;
            }
        }

        commit(site, plan, before);
        return true;
    }

    // Foundation, solids, then foliage. No edge-update pass may write to unvalidated neighbors.
    private static void commit(Site site, Map<BlockPos, BlockState> plan, BlockState[] before) {
        int attempted = 0;
        try {
            for (var cell : plan.entrySet()) {
                attempted++;
                if (!site.write(cell.getKey(), cell.getValue())) {
                    throw new IllegalStateException("Rejected validated Iris object write at " + cell.getKey());
                }
            }
        } catch (RuntimeException failure) {
            // Never try a second anchor. Restore only our own attempted cells, including a write
            // which threw after changing its block. A newly protected or changed block wins.
            int i = 0;
            for (var cell : plan.entrySet()) {
                if (i == attempted) break;
                BlockPos pos = cell.getKey();
                BlockState original = before[i++];
                try {
                    if (!site.permitted(pos)) throw new IllegalStateException("Protected during restore at " + pos);
                    BlockState current = site.state(pos);
                    if (current == original) continue;
                    if (current != cell.getValue() || !site.write(pos, original)) {
                        throw new IllegalStateException("Could not restore Iris object cell at " + pos);
                    }
                } catch (RuntimeException restore) {
                    if (restore != failure) failure.addSuppressed(restore);
                }
            }
            throw failure;
        }
    }

    private static boolean cold(Family family) {
        return switch (family) {
            case SKYREACH_PINE, HIGHLAND_NEEDLES, GOLDEN_LARCH, YOUNG_LARCH -> true;
            default -> false;
        };
    }

    private static int surface(Site site, int x, int z, Family family) {
        int y = site.firstAir(x, z);
        BlockPos ground = new BlockPos(x, y - 1, z);
        if (!site.permitted(ground)) return NO_SURFACE;
        BlockState top = site.state(ground);
        if (cold(family) && top.is(Blocks.SNOW)) {
            if (!safe(top)) return NO_SURFACE;
            ground = ground.below();
            if (!site.permitted(ground)) return NO_SURFACE;
            top = site.state(ground);
        } else if (!site.permitted(ground.above())) {
            return NO_SURFACE;
        }
        return supported(site, ground, top, family) ? ground.getY() + 1 : NO_SURFACE;
    }

    private static boolean supported(Site site, BlockPos pos, BlockState state, Family family) {
        boolean mesa = family == Family.HOODOOS || family == Family.WINDOW_ARCH;
        // Sand stays in place. Follow short natural caps to a stable bed, never fill with sand.
        if (mesa) {
            for (int depth = 0; state.is(Blocks.RED_SAND); depth++) {
                if (depth >= 8 || !safe(state) || !site.sturdy(pos, state, false)) return false;
                pos = pos.below();
                if (!site.permitted(pos)) return false;
                state = site.state(pos);
            }
        }
        boolean soil = state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT) || state.is(Blocks.PODZOL) || state.is(Blocks.MOSS_BLOCK);
        boolean rock = state.is(Blocks.STONE) || state.is(Blocks.ANDESITE) || state.is(Blocks.DIORITE)
                || state.is(Blocks.GRANITE) || state.is(Blocks.CALCITE) || state.is(Blocks.TUFF);
        boolean badlands = mesa && (state.is(Blocks.RED_SANDSTONE) || state.is(Blocks.TERRACOTTA)
                || state.is(Blocks.ORANGE_TERRACOTTA) || state.is(Blocks.RED_TERRACOTTA)
                || state.is(Blocks.WHITE_TERRACOTTA) || state.is(Blocks.LIGHT_GRAY_TERRACOTTA)
                || state.is(Blocks.YELLOW_TERRACOTTA) || state.is(Blocks.BROWN_TERRACOTTA));
        return (soil || (!family.tree() && rock) || badlands
                || groundedSupport(family, BuiltInRegistries.BLOCK.getKey(state.getBlock())))
                && safe(state) && site.sturdy(pos, state, family.tree());
    }

    // Match the actual support block's ID. Looking up an absent optional block can return air.
    static boolean groundedSupport(Family family, ResourceLocation id) {
        if (id == null || !"grounded".equals(id.getNamespace())) return false;
        return switch (family) {
            case UMBRELLA_THORN, YOUNG_UMBRELLA_THORN, HOODOOS, WINDOW_ARCH ->
                    id.getPath().equals("grassy_earthen_clay");
            case DRIFT_MAST, MANGO_TREE -> id.getPath().equals("loam");
            case GOLDEN_LARCH, YOUNG_LARCH -> id.getPath().equals("grassy_permafrost");
            default -> false;
        };
    }

    private static boolean safe(BlockState state) {
        return !state.hasBlockEntity() && state.getFluidState().isEmpty()
                && !state.is(BlockTags.FEATURES_CANNOT_REPLACE)
                && !state.is(BlockTags.LOGS) && !state.is(BlockTags.LEAVES);
    }
}
