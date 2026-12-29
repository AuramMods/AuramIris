package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.geometry.IrisBlockVector;
import art.arcane.iris.generation.procedural.ObjectBuilder;
import art.arcane.iris.generation.procedural.ProceduralInputs;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.structure.layout.GroundColumn;
import art.arcane.iris.structure.layout.GroundWorks;
import art.arcane.iris.structure.layout.JoinLog;
import art.arcane.iris.structure.layout.LayoutSite;
import art.arcane.iris.structure.layout.LayoutTerrain;
import art.arcane.iris.structure.layout.PackPieceCatalog;
import art.arcane.iris.structure.object.ObjectFixture;
import art.arcane.iris.structure.placement.IrisStructure;
import art.arcane.iris.structure.placement.PlacedStructurePiece;
import art.arcane.iris.world.loot.LootDraw;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.LongBinaryOperator;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Bakes one Forge candidate from the pack. No world reads, placement grid or mantle writes. */
public final class CampPlanner {
    private static final String CAMP = "generated/camp/plains-camp";
    private static final String OBJECTS = "procedural/sites/camp/";
    private static final int MAX_EARTHWORK = 2;
    private final IrisData data;
    private final IrisStructure camp;
    private final PackPieceCatalog catalog;
    private final int minY;
    private final int maxY;
    private final long paletteSeed;
    private final long lootSeed;

    public CampPlanner(IrisEngine engine) {
        data = engine.getData();
        camp = data.load(IrisStructure.class, CAMP, false);
        if (camp == null || camp.isCompatExcluded()) {
            throw new IllegalStateException("Cannot load " + CAMP + " from " + data.getDataFolder());
        }
        catalog = new PackPieceCatalog(data);
        minY = engine.getMinHeight() + 1;
        maxY = engine.getMaxHeight() - 1;
        paletteSeed = engine.getSeedManager().getMantle();
        lootSeed = engine.getSeedManager().getLoot();
    }

    @FunctionalInterface
    public interface Habitat {
        boolean allows(int x, int groundY, int z);
    }

    /** Ground first, then objects in Iris placement order. All coordinates are absolute. */
    public record Plan(List<Ground> ground, List<Piece> pieces) {
        public Plan {
            ground = List.copyOf(ground);
            pieces = List.copyOf(pieces);
        }
    }

    /** Occupied heights before and after shaping. A null path keeps the local soil. */
    public record Ground(int x, int z, int naturalY, int y, int headroom, BlockState path) {}

    public record Piece(String key, List<Cell> cells) {
        public Piece {
            cells = List.copyOf(cells);
        }
    }

    /** A null loot id means the block carries no table, including decorative barrels. */
    public record Cell(int x, int y, int z, BlockState state, String loot, long lootSeed) {}

    public Optional<Plan> plan(int x, int z, long layoutSeed, LongBinaryOperator columns, Habitat habitat) {
        Land land = new Land(x, z, columns, habitat);
        if (land.isWater(x, z) || !land.suits(x, z)) {
            return Optional.empty();
        }
        var style = camp.requireLayout().style(layoutSeed);
        LayoutSite site = bake(x, z, layoutSeed, land, style);
        if (site == null) {
            return Optional.empty();
        }
        List<Piece> pieces = pieces(site);
        // Wear can leave little more than a pallet where the chest or cart belonged.
        // Keep the same candidate, seed, theme and recipes, but let Iris rebuild them intact.
        if (!complete(pieces, x, z) && style.decay().orElse(0) > 0) {
            var intact = new ProceduralInputs(style.params(), style.theme(), OptionalDouble.of(0));
            site = bake(x, z, layoutSeed, land, intact);
            if (site == null) {
                return Optional.empty();
            }
            pieces = pieces(site);
        }
        if (!complete(pieces, x, z)) {
            return Optional.empty();
        }
        List<Ground> ground = ground(site, land);
        if (ground.stream().noneMatch(g -> g.path() != null)) {
            return Optional.empty();
        }
        return Optional.of(new Plan(ground, pieces));
    }

    private LayoutSite bake(int x, int z, long seed, Land land, ProceduralInputs style) {
        return LayoutSite.plan(data, camp, catalog, land, x, land.ground(x, z), z,
                seed, false, style, JoinLog.recording()).site();
    }

    private List<Ground> ground(LayoutSite site, Land land) {
        var palette = new ObjectBuilder(data);
        List<Ground> result = new ArrayList<>();
        var works = site.ground();
        var bounds = works.bounds();
        for (int x = bounds.minX(); x <= bounds.maxX(); x++) {
            for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                var column = works.at(x, z);
                if (column == null) {
                    continue;
                }
                int natural = land.ground(x, z);
                int y = column.y();
                var top = column.surface().top();
                // Preserve native vegetation in the open spaces between objects.
                if (natural == y && top == null && column.surface().planted()) {
                    continue;
                }
                if (column.kind() != GroundColumn.Kind.GROUND || land.isWater(x, z)
                        || Math.abs(y - natural) > MAX_EARTHWORK || y + column.headroom() > maxY) {
                    return List.of();
                }
                BlockState path = top == null ? null : (BlockState) palette.pick(top, paletteSeed, x, y, z).nativeHandle();
                result.add(new Ground(x, z, natural, y, column.headroom(), path));
            }
        }
        return result;
    }

    private List<Piece> pieces(LayoutSite site) {
        List<Piece> result = new ArrayList<>();
        for (var piece : site.pieces()) {
            var object = piece.getObject();
            var details = object.getDetails();
            var front = piece.getRotation().rotate(new IrisBlockVector(0, 0, 1));
            Rotation turn = front.getBlockX() < 0 ? Rotation.CLOCKWISE_90
                    : front.getBlockX() > 0 ? Rotation.COUNTERCLOCKWISE_90
                    : front.getBlockZ() < 0 ? Rotation.CLOCKWISE_180 : Rotation.NONE;
            List<Cell> cells = new ArrayList<>();
            for (var pos : details.cleared()) {
                cells.add(cell(piece, pos, Blocks.AIR.defaultBlockState(), null));
            }
            object.getBlocks().forEach((pos, block) -> {
                BlockState state = (BlockState) block.nativeHandle();
                cells.add(cell(piece, pos, state.rotate(turn), details.fixtures().get(pos)));
            });
            cells.sort(Comparator.comparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z));
            result.add(new Piece(object.getLoadKey(), cells));
        }
        return result;
    }

    private Cell cell(PlacedStructurePiece piece, IrisBlockVector pos, BlockState state, ObjectFixture fixture) {
        IrisBlockVector relative = piece.getRotation().rotate(pos.clone());
        int x = piece.getX() + relative.getBlockX();
        int y = piece.getY() + relative.getBlockY();
        int z = piece.getZ() + relative.getBlockZ();
        if (fixture == null || fixture.loot().isEmpty() || !(state.is(Blocks.CHEST) || state.is(Blocks.BARREL))) {
            return new Cell(x, y, z, state, null, 0);
        }
        // Match ObjectBlockPass. One table per fixture, chosen before saving the piece.
        long roll = LootDraw.containerSeed(lootSeed ^ 0x5F1D36C5L, x, y, z);
        String table = fixture.loot().get(Math.floorMod(roll, fixture.loot().size()));
        return new Cell(x, y, z, state, "irisworldgen:chests/" + table, (roll & 0xFFFFFFFFFFFFL) | 1L);
    }

    private static boolean complete(List<Piece> pieces, int x, int z) {
        int tents = 0;
        boolean fire = false, chest = false, cart = false, cookpot = false, table = false;
        for (Piece piece : pieces) {
            switch (piece.key()) {
                case OBJECTS + "campfire" -> fire = piece.cells().stream().anyMatch(c -> c.x() == x && c.z() == z
                        && c.state().is(Blocks.CAMPFIRE) && c.state().getValue(BlockStateProperties.LIT));
                case OBJECTS + "camp-tent" -> tents++;
                case OBJECTS + "camp-table" -> table = true;
                case OBJECTS + "camp-chest" -> chest = piece.cells().stream().anyMatch(c -> c.loot() != null && c.state().is(Blocks.CHEST));
                case OBJECTS + "camp-cart" -> cart = piece.cells().stream().anyMatch(c -> c.loot() != null);
                case OBJECTS + "camp-cookpot" -> cookpot = piece.cells().stream().anyMatch(c -> c.loot() != null);
            }
        }
        return tents >= 3 && tents <= 5 && fire && chest && cart && cookpot && table;
    }

    /** Scope repeated terrain queries to one planning call, including a possible intact rebake. */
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
            long column = column(x, z);
            return TerrainColumn.waterY(column) > TerrainColumn.groundY(column) ? TerrainColumn.waterY(column) : DRY;
        }

        // Forge locates a fixed offset in the start chunk. Disallow Iris's usual lateral search.
        @Override public boolean suits(int x, int z) {
            return x == centerX && z == centerZ && suitsEdge(x, z);
        }

        @Override public boolean suitsEdge(int x, int z) {
            return habitat.allows(x, ground(x, z), z);
        }
    }
}
