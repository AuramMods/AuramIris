package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.CampPlanner.Cell;
import art.arcane.iris.auram.engine.CampPlanner.Ground;
import art.arcane.iris.auram.engine.CampPlanner.Habitat;
import art.arcane.iris.auram.engine.CampPlanner.Piece;
import art.arcane.iris.auram.engine.CampPlanner.Plan;
import art.arcane.iris.generation.geometry.IrisBlockVector;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.structure.layout.GroundColumn;
import art.arcane.iris.structure.layout.GroundWorks;
import art.arcane.iris.structure.layout.LayoutSite;
import art.arcane.iris.structure.layout.LayoutTerrain;
import art.arcane.iris.structure.layout.PackPieceCatalog;
import art.arcane.iris.structure.object.ObjectAnchor;
import art.arcane.iris.structure.object.ObjectFixture;
import art.arcane.iris.structure.placement.IrisStructure;
import art.arcane.iris.structure.placement.PlacedStructurePiece;
import art.arcane.iris.world.loot.LootDraw;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.LongBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** Converts a single, already scheduled Forge start into an immutable set of site instructions. */
public final class RelicPlanner {
    public enum Kind { OLD_BURROW, PLAINS_STONE_CIRCLE }

    private static final int MAX_EARTHWORK = 2;
    private static final int MAX_INSET = 3;
    private static final String CIRCLE = "procedural/sites/circle/";
    private final IrisData data;
    private final PackPieceCatalog catalog;
    private final IrisStructure burrow;
    private final IrisStructure circle;
    private final long lootSeed;
    private final int minY;
    private final int maxY;

    public RelicPlanner(IrisEngine engine) {
        data = engine.getData();
        catalog = new PackPieceCatalog(data);
        burrow = load("generated/ruin/old-burrow");
        circle = load("generated/stone-circle/plains-stone-circle");
        lootSeed = engine.getSeedManager().getLoot();
        minY = engine.getMinHeight() + 1;
        maxY = engine.getMaxHeight() - 1;
    }

    private IrisStructure load(String key) {
        IrisStructure structure = data.load(IrisStructure.class, key, false);
        if (structure == null || structure.isCompatExcluded()) {
            throw new IllegalStateException("Cannot load " + key + " from " + data.getDataFolder());
        }
        return structure;
    }

    public Optional<Plan> plan(Kind kind, int x, int z, long layoutSeed, LongBinaryOperator columns, Habitat habitat) {
        IrisStructure structure = switch (kind) {
            case OLD_BURROW -> burrow;
            case PLAINS_STONE_CIRCLE -> circle;
        };
        Land land = new Land(x, z, columns, habitat);
        if (land.isWater(x, z) || !land.suits(x, z)) {
            return Optional.empty();
        }
        // Use the donor theme and decay exactly once. Leave unsuccessful candidates empty.
        LayoutSite site = LayoutSite.plan(data, structure, catalog, land, x, land.ground(x, z), z,
                false, layoutSeed, false).site();
        if (site == null || site.plan().known().getX() != x || site.plan().known().getZ() != z) {
            return Optional.empty();
        }
        var placed = site.pieces();
        var works = site.ground();
        var bounds = works.bounds();
        if (placed.isEmpty() || bounds == null) {
            return Optional.empty();
        }
        var footprint = new Footprint(land, works, LayoutSite.radius(structure.getMaxSizeChunks()));
        for (int bx = bounds.minX(); bx <= bounds.maxX(); bx++) {
            for (int bz = bounds.minZ(); bz <= bounds.maxZ(); bz++) {
                GroundColumn column = works.at(bx, bz);
                if (column == null || column.surface().planted() && column.y() == land.ground(bx, bz)) {
                    continue;
                }
                if (!footprint.include(bx, bz)) {
                    return Optional.empty();
                }
            }
        }

        var pieces = new ArrayList<Piece>();
        for (var object : placed) {
            Piece piece = bake(object);
            if (!footprint.include(piece)) {
                return Optional.empty();
            }
            pieces.add(piece);
        }
        if (!footprint.supportsLoot(pieces)) {
            return Optional.empty();
        }
        boolean complete = switch (kind) {
            case OLD_BURROW -> pieces.size() == 1 && footprint.burrow(placed.get(0), pieces.get(0));
            case PLAINS_STONE_CIRCLE -> footprint.circle(pieces);
        };
        if (!complete) {
            return Optional.empty();
        }
        var ground = new ArrayList<>(footprint.grades.values());
        ground.sort(Comparator.comparingInt(Ground::x).thenComparingInt(Ground::z));
        return Optional.of(new Plan(ground, pieces));
    }

    private Piece bake(PlacedStructurePiece placed) {
        var object = placed.getObject();
        var details = object.getDetails();
        var front = placed.getRotation().rotate(new IrisBlockVector(0, 0, 1));
        Rotation turn = front.getBlockX() < 0 ? Rotation.CLOCKWISE_90
                : front.getBlockX() > 0 ? Rotation.COUNTERCLOCKWISE_90
                : front.getBlockZ() < 0 ? Rotation.CLOCKWISE_180 : Rotation.NONE;
        var cells = new ArrayList<Cell>();
        for (var local : details.cleared()) {
            BlockPos pos = world(placed, local);
            cells.add(new Cell(pos.getX(), pos.getY(), pos.getZ(), Blocks.AIR.defaultBlockState(), null, 0));
        }
        object.getBlocks().forEach((local, block) -> {
            BlockState state = ((BlockState) block.nativeHandle()).rotate(turn);
            cells.add(cell(world(placed, local), state, details.fixtures().get(local)));
        });
        cells.sort(Comparator.comparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z));
        return new Piece(object.getLoadKey(), cells);
    }

    private static BlockPos world(PlacedStructurePiece placed, IrisBlockVector local) {
        var pos = placed.getRotation().rotate(local.clone());
        return new BlockPos(placed.getX() + pos.getBlockX(), placed.getY() + pos.getBlockY(), placed.getZ() + pos.getBlockZ());
    }

    private Cell cell(BlockPos pos, BlockState state, ObjectFixture fixture) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (fixture == null || fixture.loot().isEmpty()) {
            return new Cell(x, y, z, state, null, 0);
        }
        long roll = LootDraw.containerSeed(lootSeed ^ 0x5F1D36C5L, x, y, z);
        String table = fixture.loot().get(Math.floorMod(roll, fixture.loot().size()));
        String id = ObjectFixture.isGameTable(table) ? table : "irisworldgen:chests/" + table;
        return new Cell(x, y, z, state, id, (roll & 0xFFFFFFFFFFFFL) | 1L);
    }

    /** Includes object overhangs and intentional air, even where the ground below remains at its original height. */
    private final class Footprint {
        private final Land land;
        private final GroundWorks works;
        private final int reach;
        private final Long2ObjectOpenHashMap<Ground> grades = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<BlockState> blocks = new Long2ObjectOpenHashMap<>();

        Footprint(Land land, GroundWorks works, int reach) {
            this.land = land;
            this.works = works;
            this.reach = reach;
        }

        boolean include(int x, int z) {
            long key = GroundWorks.key(x, z);
            if (grades.containsKey(key)) {
                return true;
            }
            if (Math.abs(x - land.centerX) > reach || Math.abs(z - land.centerZ) > reach || land.isWater(x, z)) {
                return false;
            }
            GroundColumn column = works.at(x, z);
            int natural = land.ground(x, z);
            int y = column == null ? natural : column.y();
            int room = column == null ? 0 : column.headroom();
            if (column != null && column.kind() != GroundColumn.Kind.GROUND
                    || Math.abs(natural - y) > MAX_EARTHWORK || Math.min(y, natural) < minY
                    || Math.max(natural, y + room) > maxY || !land.suitsEdge(x, z)) {
                return false;
            }
            grades.put(key, new Ground(x, z, natural, y, room, null));
            return true;
        }

        boolean include(Piece piece) {
            boolean grounded = false;
            for (Cell c : piece.cells()) {
                if (!include(c.x(), c.z()) || c.y() < minY || c.y() > maxY
                        || blocks.put(BlockPos.asLong(c.x(), c.y(), c.z()), c.state()) != null) {
                    return false;
                }
                int offset = c.y() - grades.get(GroundWorks.key(c.x(), c.z())).y();
                if (offset < -MAX_INSET) {
                    return false;
                }
                grounded |= !c.state().isAir() && offset <= 1;
            }
            return grounded;
        }

        // Model the shaped soil only where the object has not explicitly placed or cleared a block.
        private BlockState at(BlockPos pos) {
            BlockState state = blocks.get(pos.asLong());
            if (state != null) {
                return state;
            }
            int x = pos.getX(), z = pos.getZ();
            Ground grade = grades.get(GroundWorks.key(x, z));
            int y = grade == null ? land.ground(x, z) : grade.y();
            return (pos.getY() <= y ? Blocks.DIRT : Blocks.AIR).defaultBlockState();
        }

        boolean supportsLoot(List<Piece> pieces) {
            for (Piece piece : pieces) {
                for (Cell c : piece.cells()) {
                    if (c.loot() == null) {
                        continue;
                    }
                    var pos = new BlockPos(c.x(), c.y(), c.z());
                    BlockState below = at(pos.below());
                    if (below.canBeReplaced() || !below.getFluidState().isEmpty()) {
                        return false;
                    }
                    if (c.state().is(Blocks.SUSPICIOUS_GRAVEL)) {
                        if (FallingBlock.isFree(below)) return false;
                    } else if (!c.state().is(Blocks.CHEST) && !c.state().is(Blocks.BARREL)) {
                        return false;
                    }
                }
            }
            return true;
        }

        boolean burrow(PlacedStructurePiece placed, Piece piece) {
            ObjectAnchor entrance = placed.getObject().getDetails().anchor(ObjectAnchor.ENTRANCE);
            // One deep-cot cache is intentionally capped with turf. Another chest must open as placed.
            if (entrance == null || piece.cells().stream().noneMatch(this::openChest)) {
                return false;
            }
            BlockPos feet = world(placed, entrance.position());
            return !at(feet.below()).canBeReplaced() && at(feet).canBeReplaced() && at(feet.above()).canBeReplaced();
        }

        private boolean openChest(Cell cell) {
            if (cell.loot() == null || !cell.state().is(Blocks.CHEST)) return false;
            var lid = new BlockPos(cell.x(), cell.y() + 1, cell.z());
            return !at(lid).isRedstoneConductor(EmptyBlockGetter.INSTANCE, lid);
        }

        boolean circle(List<Piece> pieces) {
            int upright = 0, offerings = 0;
            boolean altar = false;
            for (Piece piece : pieces) {
                switch (piece.key()) {
                    case CIRCLE + "stone-altar" -> altar = piece.cells().stream().anyMatch(c ->
                            c.x() == land.centerX && c.z() == land.centerZ && !c.state().canBeReplaced());
                    case CIRCLE + "standing-stone" -> {
                        if (piece.cells().stream().anyMatch(c -> !c.state().canBeReplaced()
                                && c.y() >= grades.get(GroundWorks.key(c.x(), c.z())).y() + 2)) upright++;
                    }
                    case CIRCLE + "offering" -> offerings++;
                }
            }
            return altar && upright >= 3 && offerings >= 2;
        }
    }

    /** One memoized, post-channel scalar sample per column for this candidate, with no lateral relocation. */
    private final class Land implements LayoutTerrain {
        private final int centerX;
        private final int centerZ;
        private final LongBinaryOperator columns;
        private final Habitat habitat;
        private final Long2LongOpenHashMap samples = new Long2LongOpenHashMap();

        Land(int x, int z, LongBinaryOperator columns, Habitat habitat) {
            centerX = x;
            centerZ = z;
            this.columns = columns;
            this.habitat = habitat;
        }

        private long column(int x, int z) {
            return samples.computeIfAbsent(GroundWorks.key(x, z), key -> columns.applyAsLong(x, z));
        }

        @Override public int minY() { return minY; }
        @Override public int maxY() { return maxY; }
        @Override public int ground(int x, int z) { return TerrainColumn.groundY(column(x, z)); }

        @Override public int waterSurface(int x, int z) {
            long packed = column(x, z);
            return TerrainColumn.waterY(packed) > TerrainColumn.groundY(packed) ? TerrainColumn.waterY(packed) : DRY;
        }

        @Override public boolean suits(int x, int z) {
            return x == centerX && z == centerZ && suitsEdge(x, z);
        }

        @Override public boolean suitsEdge(int x, int z) {
            return habitat.allows(x, ground(x, z), z);
        }
    }
}
