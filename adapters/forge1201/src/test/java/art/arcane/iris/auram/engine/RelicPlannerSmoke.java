package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.CampPlanner.Cell;
import art.arcane.iris.auram.engine.CampPlanner.Plan;
import art.arcane.iris.auram.engine.RelicPlanner.Kind;
import art.arcane.iris.structure.layout.GroundWorks;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.function.LongBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

/** Run after vanilla bootstrap with the bundled v4 pack and Forge platform. */
public final class RelicPlannerSmoke {
    private static final LongBinaryOperator FLAT = (x, z) -> TerrainColumn.pack(72, false);
    private static final CampPlanner.Habitat LAND = (x, y, z) -> true;

    private RelicPlannerSmoke() {}

    public static void run() throws Exception {
        var access = AuramEngineSmoke.vanillaRegistries();
        var root = Files.createTempDirectory("iris-relics-");
        try (var engine = AuramEngineSmoke.open(root, access, 104729L, 384)) {
            Plan sunk = flat(engine, Kind.OLD_BURROW, 104731L);
            check(sunk.pieces().size() == 1 && sunk.pieces().get(0).key().endsWith("/old-sunk-cot"), "wrong cot");
            var cells = sunk.pieces().get(0).cells();
            check(cells.stream().anyMatch(c -> c.y() <= 72 && c.state().isAir()), "missing excavated interior");
            check(cells.stream().anyMatch(c -> c.y() < 72 && c.state().is(Blocks.CHEST)
                    && "irisworldgen:chests/buildings/ruin".equals(c.loot())), "missing inset chest");
            check(flat(engine, Kind.OLD_BURROW, 104733L).pieces().get(0).key().endsWith("/old-deep-cot"),
                    "intentional turf cache rejected the deep cot");

            Plan dig = flat(engine, Kind.PLAINS_STONE_CIRCLE, 104733L);
            check(dig.pieces().stream().filter(p -> p.key().endsWith("/offering")).count() >= 2, "lost offerings");
            check(dig.pieces().stream().flatMap(p -> p.cells().stream()).anyMatch(c -> c.y() == 72
                    && c.state().is(Blocks.SUSPICIOUS_GRAVEL)
                    && "minecraft:archaeology/trail_ruins_common".equals(c.loot())), "lost brushable loot");
            check(flat(engine, Kind.PLAINS_STONE_CIRCLE, 104734L).pieces().stream()
                    .flatMap(p -> p.cells().stream()).anyMatch(c -> c.state().is(Blocks.BARREL)
                            && "irisworldgen:chests/sites/temple".equals(c.loot())), "lost altar loot");

            for (Kind kind : Kind.values()) {
                long seed = kind == Kind.OLD_BURROW ? 104731L : 104733L;
                for (LongBinaryOperator bad : List.<LongBinaryOperator>of(
                        (x, z) -> TerrainColumn.pack(61, true),
                        (x, z) -> TerrainColumn.pack(x > 8 ? 100 : 72, false),
                        (x, z) -> TerrainColumn.pack(318, false))) {
                    check(engine.planRelic(kind, 8, 8, seed, bad, LAND).isEmpty(), "invalid terrain " + kind);
                }
                check(engine.planRelic(kind, 8, 8, seed, FLAT, (x, y, z) -> false).isEmpty(), "invalid center");
                check(engine.planRelic(kind, 8, 8, seed, FLAT, (x, y, z) -> x == 8 && z == 8).isEmpty(), "invalid edge");
                var original = kind == Kind.OLD_BURROW ? sunk : dig;
                var interior = original.ground().stream().filter(g -> g.x() != 8 && g.z() != 8).findFirst().orElseThrow();
                check(engine.planRelic(kind, 8, 8, seed, FLAT,
                        (x, y, z) -> x != interior.x() || z != interior.z()).isEmpty(), "foreign interior column");
                check(original.equals(flat(engine, kind, seed)), "candidate order changed " + kind);
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("PASS both relic layouts, buried cells, loot, invalid terrain, holder edges and replay");
    }

    private static Plan flat(AuramEngine engine, Kind kind, long seed) {
        Plan plan = engine.planRelic(kind, 8, 8, seed, FLAT, LAND).orElseThrow();
        var grade = new HashMap<Long, Integer>();
        for (var g : plan.ground()) {
            check(g.naturalY() == 72 && g.y() == 72 && g.path() == null, "unexpected flat ground");
            check(grade.put(GroundWorks.key(g.x(), g.z()), g.y()) == null, "duplicate column");
        }
        var cells = new HashMap<BlockPos, Cell>();
        for (var piece : plan.pieces()) {
            for (Cell c : piece.cells()) {
                var pos = new BlockPos(c.x(), c.y(), c.z());
                check(grade.containsKey(GroundWorks.key(c.x(), c.z())), "missing object grade");
                check(cells.put(pos, c) == null, "conflicting cells");
                check((c.loot() == null) == (c.lootSeed() == 0), "wrong seed");
            }
        }
        for (var entry : cells.entrySet()) {
            if (entry.getValue().loot() == null) continue;
            var under = entry.getKey().below();
            Cell support = cells.get(under);
            check(support == null ? under.getY() <= 72 : !support.state().canBeReplaced(), "unsupported loot");
        }
        return plan;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
