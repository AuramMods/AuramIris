package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.CampPlanner.Cell;
import art.arcane.iris.auram.engine.CampPlanner.Ground;
import art.arcane.iris.auram.engine.CampPlanner.Piece;
import art.arcane.iris.auram.engine.CampPlanner.Plan;
import art.arcane.iris.auram.engine.RelicPlanner.Kind;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.auram.structure.CampPieceSmoke.TestChunk;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;

/** Exercise the actual saved children with mapped protochunks, no game or mod bus. */
public final class RelicPieceSmoke {
    private static final String RUIN = "irisworldgen:chests/buildings/ruin";
    private static final String TEMPLE = "irisworldgen:chests/sites/temple";
    private static final String ARCHAEOLOGY = "minecraft:archaeology/trail_ruins_common";
    private static final ChunkPos WEST = new ChunkPos(-1, -1);
    private static final ChunkPos EAST = new ChunkPos(0, -1);
    private static final long DIG_SEED = -1234567890123456789L;

    private RelicPieceSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var biomes = CampPieceSmoke.biomes();
        burrow(biomes);
        offerings(biomes);
        protection(biomes);
        baked(biomes);
        System.out.println("PASS relic piece persistence, placement, ownership, seams and spent loot");
    }

    private static BlockPos at(int x, int y) {
        return new BlockPos(x, y, -1);
    }

    private static Cell cell(int x, int y, Block block) {
        return new Cell(x, y, -1, block.defaultBlockState(), null, 0);
    }

    private static Ground column(int x, int natural) {
        return new Ground(x, -1, natural, 70, 3, null);
    }

    private static void burrow(Registry<Biome> biomes) throws Exception {
        var ground = List.of(column(-3, 68), column(-2, 72), column(-1, 70), column(0, 70),
                column(1, 70), column(2, 70));
        var chest = Blocks.CHEST.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST);
        var vine = Blocks.VINE.defaultBlockState().setValue(VineBlock.EAST, true);
        var plan = new Plan(ground, List.of(new Piece("procedural/buildings/burrow/old-sunk-cot", List.of(
                cell(-3, 71, Blocks.HANGING_ROOTS), cell(-3, 72, Blocks.OAK_LOG),
                cell(-2, 68, Blocks.OAK_PLANKS), new Cell(-2, 69, -1, chest, RUIN, 104729L),
                cell(-2, 70, Blocks.AIR), cell(-1, 67, Blocks.BRICKS), cell(-1, 68, Blocks.AIR),
                cell(-1, 71, Blocks.OAK_FENCE), new Cell(-1, 72, -1, vine, null, 0),
                cell(-1, 73, Blocks.OAK_STAIRS), cell(0, 71, Blocks.COBBLESTONE_WALL), cell(0, 72, Blocks.STONE),
                new Cell(1, 71, -1, chest, RUIN, 24L), cell(1, 72, Blocks.GRASS_BLOCK),
                new Cell(2, 71, -1, chest, RUIN, 25L)))));
        var pieces = roundTrip(plan, Kind.OLD_BURROW, WEST);
        var child = pieces.get(1);
        check(pieces.get(0).getBoundingBox().equals(new BoundingBox(-3, 68, -1, 2, 73, -1)), "earthworks box");
        check(child.getBoundingBox().equals(new BoundingBox(-3, 67, -1, 2, 73, -1)), "object box");
        ownership(pieces);
        malformed(pieces);
        for (boolean reverse : List.of(false, true)) {
            var west = new TestChunk(WEST, biomes);
            var east = new TestChunk(EAST, biomes);
            for (var g : ground) (g.x() < 0 ? west : east).soil(g.x(), g.z(), g.naturalY());
            east.write(at(2, 72), Blocks.OBSIDIAN.defaultBlockState());
            for (var chunk : reverse ? List.of(east, west) : List.of(west, east)) place(chunk, pieces);
            check(west.has(-3, 68, Blocks.DIRT) && west.has(-3, 69, Blocks.DIRT)
                    && west.has(-3, 70, Blocks.GRASS_BLOCK), "two-block fill");
            check(west.has(-3, 71, Blocks.HANGING_ROOTS) && west.has(-3, 72, Blocks.OAK_LOG), "hanging support");
            check(west.has(-2, 72, Blocks.AIR) && west.has(-2, 71, Blocks.AIR)
                    && west.has(-2, 70, Blocks.AIR) && west.has(-2, 68, Blocks.OAK_PLANKS), "cut and inset room");
            check(west.getBlockState(at(-2, 69)) == chest, "rotated chest state");
            CampPieceSmoke.checkLoot(west, at(-2, 69), RUIN, 104729L);
            check(west.has(-1, 67, Blocks.BRICKS) && west.has(-1, 68, Blocks.AIR)
                    && west.has(-1, 69, Blocks.DIRT), "bounded inset and untouched intervening soil");
            check(west.getBlockState(at(-1, 72)) == vine && east.has(0, 72, Blocks.STONE), "vine across seam");
            check(updatedVine(west, east) == vine && updatedVine(west, null).isAir(), "seam shape resolution");
            check(west.getPostProcessing()[west.getSectionIndex(71)].size() == 4
                    && east.getPostProcessing()[east.getSectionIndex(71)].size() == 1, "deferred seam shapes");
            check(east.has(1, 72, Blocks.GRASS_BLOCK) && east.has(2, 71, Blocks.AIR), "planned vs foreign cap");
            CampPieceSmoke.checkLoot(east, at(1, 71), RUIN, 24L);
            var spent = (RandomizableContainerBlockEntity) west.getBlockEntity(at(-2, 69));
            spent.setLootTable(null, 0L);
            place(west, roundTrip(plan, Kind.OLD_BURROW, WEST));
            check(west.getBlockEntity(at(-2, 69)) == spent && !spent.saveWithoutMetadata().contains("LootTable"),
                    "replayed sunk chest was replaced or refilled");
        }
    }

    // Simulate the later shape pass, including a missing attachment when the other side was protected.
    private static BlockState updatedVine(TestChunk west, TestChunk east) {
        var level = (WorldGenLevel) Proxy.newProxyInstance(RelicPieceSmoke.class.getClassLoader(),
                new Class<?>[] {WorldGenLevel.class}, (proxy, method, args) -> {
                    check(method.getName().equals("getBlockState"), "unexpected shape access " + method);
                    var pos = (BlockPos) args[0];
                    var key = new ChunkPos(pos);
                    if (key.equals(WEST)) return west.getBlockState(pos);
                    if (key.equals(EAST) && east != null) return east.getBlockState(pos);
                    return Blocks.AIR.defaultBlockState();
                });
        var pos = at(-1, 72);
        return Block.updateFromNeighbourShapes(west.getBlockState(pos), level, pos);
    }

    private static void ownership(List<RelicPiece> pieces) {
        var data = JsonParser.parseString("""
                {"biomes":[],"spawn_overrides":{},"step":"surface_structures","kind":"old_burrow"}
                """).getAsJsonObject();
        var burrow = IrisRelic.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow(false, System.err::println);
        var alias = IrisRelic.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow(false, System.err::println);
        data.addProperty("kind", "plains_stone_circle");
        var circle = IrisRelic.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow(false, System.err::println);
        var camp = IrisCamp.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow(false, System.err::println);
        var children = new PiecesContainer(new ArrayList<>(pieces));
        var owner = new StructureStart(burrow, WEST, 0, children);
        for (var piece : pieces) {
            check(piece.occupied(List.of(owner), BoundingBox.infinite()).isEmpty(), "owner rejected its own pieces");
            var sibling = new PiecesContainer(List.of(piece == pieces.get(0) ? pieces.get(1) : pieces.get(0)));
            var other = new StructureStart(alias, WEST, 0, sibling);
            check(piece.occupied(List.of(owner, other), BoundingBox.infinite()).size() == 1, "same-kind alias");
            for (var foreign : List.of(new StructureStart(burrow, EAST, 0, children),
                    new StructureStart(circle, WEST, 0, children), new StructureStart(camp, WEST, 0, children))) {
                check(piece.occupied(List.of(owner, foreign), BoundingBox.infinite()).size() == 2,
                        "lost foreign sibling, other start or camp");
            }
        }
    }

    private static void offerings(Registry<Biome> biomes) throws Exception {
        var gravel = Blocks.SUSPICIOUS_GRAVEL.defaultBlockState();
        var plan = new Plan(List.of(column(0, 70), column(1, 70), column(2, 70), column(3, 70), column(4, 70)),
                List.of(new Piece("procedural/sites/circle/offering", List.of(
                        new Cell(0, 70, -1, gravel, ARCHAEOLOGY, DIG_SEED),
                        new Cell(1, 71, -1, Blocks.BARREL.defaultBlockState(), TEMPLE, 8675309L),
                        new Cell(2, 70, -1, gravel, ARCHAEOLOGY, 1L),
                        new Cell(3, 70, -1, gravel, ARCHAEOLOGY, 2L),
                        new Cell(4, 70, -1, Blocks.CHEST.defaultBlockState(), TEMPLE, 3L),
                        cell(4, 71, Blocks.STONE_SLAB)))));
        var pieces = roundTrip(plan, Kind.PLAINS_STONE_CIRCLE, EAST);
        var chunk = new TestChunk(EAST, biomes);
        for (var g : plan.ground()) chunk.soil(g.x(), g.z(), g.y());
        chunk.write(at(2, 69), Blocks.AIR.defaultBlockState());
        chunk.write(at(3, 69), Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true));
        place(chunk, pieces);
        check(chunk.has(2, 70, Blocks.GRASS_BLOCK) && chunk.has(3, 70, Blocks.GRASS_BLOCK),
                "unsupported or wet archaeology");
        CampPieceSmoke.checkLoot(chunk, at(1, 71), TEMPLE, 8675309L);
        CampPieceSmoke.checkLoot(chunk, at(4, 70), TEMPLE, 3L);
        check(chunk.has(4, 71, Blocks.STONE_SLAB)
                && !chunk.getBlockState(at(4, 71)).isRedstoneConductor(chunk, at(4, 71)), "sealed offering lid");
        BlockPos dig = at(0, 70);
        check(chunk.getBlockEntity(dig) instanceof BrushableBlockEntity, "missing brushable");
        CampPieceSmoke.checkLoot(chunk, dig, ARCHAEOLOGY, DIG_SEED);
        var restored = new BrushableBlockEntity(dig, gravel);
        restored.load(compressed(chunk.getBlockEntity(dig).saveWithoutMetadata()));
        chunk.setBlockEntity(restored);
        CampPieceSmoke.checkLoot(chunk, dig, ARCHAEOLOGY, DIG_SEED);
        restored.setLootTable(null, 0);
        place(chunk, roundTrip(plan, Kind.PLAINS_STONE_CIRCLE, EAST));
        check(chunk.getBlockEntity(dig) == restored && !restored.saveWithoutMetadata().contains("LootTable"),
                "rearmed partially brushed gravel");
        chunk.removeBlockEntity(dig);
        chunk.write(dig, Blocks.GRAVEL.defaultBlockState());
        place(chunk, pieces);
        check(chunk.has(0, 70, Blocks.GRAVEL) && chunk.getBlockEntity(dig) == null, "restored spent archaeology");
    }

    private static void protection(Registry<Biome> biomes) throws Exception {
        var plan = new Plan(List.of(column(0, 70), column(1, 70), column(2, 70), column(3, 70),
                column(4, 70), column(5, 68), column(6, 70), column(7, 70), column(8, 70)),
                List.of(new Piece("procedural/sites/circle/offering", List.of(
                        cell(0, 70, Blocks.AIR), cell(1, 70, Blocks.ANDESITE), cell(2, 69, Blocks.AIR),
                        cell(3, 71, Blocks.AIR), cell(4, 70, Blocks.STONE), cell(6, 70, Blocks.STONE),
                        cell(7, 70, Blocks.STONE), cell(8, 70, Blocks.STONE), cell(9, 70, Blocks.AIR),
                        cell(10, 71, Blocks.LANTERN), cell(11, 320, Blocks.STONE),
                        cell(12, 71, Blocks.BARREL), cell(13, 71, Blocks.STONE)))));
        var pieces = roundTrip(plan, Kind.PLAINS_STONE_CIRCLE, EAST);
        var chunk = new TestChunk(EAST, biomes);
        for (var g : plan.ground()) chunk.soil(g.x(), g.z(), g.naturalY());
        chunk.soil(9, -1, 70);
        chunk.write(at(0, 70), Blocks.WATER.defaultBlockState());
        chunk.write(at(1, 70), Blocks.CHEST.defaultBlockState());
        var chest = chunk.getBlockEntity(at(1, 70));
        chunk.write(at(2, 69), Blocks.BEDROCK.defaultBlockState());
        chunk.write(at(3, 71), Blocks.DIRT.defaultBlockState());
        chunk.write(at(5, 69), Blocks.WATER.defaultBlockState());
        chunk.write(at(6, 72), Blocks.GRASS.defaultBlockState());
        chunk.write(at(13, 71), Blocks.GRASS.defaultBlockState());
        var occupied = List.of(new BoundingBox(at(4, 70)), new BoundingBox(at(6, 72)));
        var clip = new BoundingBox(0, -64, -1, 7, 350, -1);
        place(chunk, pieces, clip, occupied, at(7, 70));
        check(chunk.has(0, 70, Blocks.WATER) && chunk.has(2, 69, Blocks.BEDROCK), "water or protected terrain");
        check(chunk.getBlockEntity(at(1, 70)) == chest && !chest.saveWithoutMetadata().contains("LootTable"),
                "changed existing container");
        check(chunk.has(3, 71, Blocks.DIRT), "excavated soil above grade");
        check(chunk.has(4, 70, Blocks.GRASS_BLOCK) && chunk.has(6, 72, Blocks.GRASS), "foreign ground or headroom");
        check(chunk.has(5, 68, Blocks.GRASS_BLOCK) && chunk.has(5, 69, Blocks.WATER)
                && chunk.has(5, 70, Blocks.AIR), "partial fill across water");
        check(chunk.has(6, 70, Blocks.STONE) && chunk.has(7, 70, Blocks.GRASS_BLOCK)
                && chunk.has(8, 70, Blocks.GRASS_BLOCK), "valid, denied and clipped writes");
        place(chunk, pieces);
        // The first pass replaced the soil at x=6. Replay must leave headroom above stone alone.
        check(chunk.has(6, 70, Blocks.STONE) && chunk.has(6, 72, Blocks.GRASS), "reshaped non-soil column");
        check(chunk.has(8, 70, Blocks.STONE), "clip release");
        check(chunk.has(9, 70, Blocks.GRASS_BLOCK), "ungraded column excavated");
        check(chunk.has(10, 71, Blocks.AIR) && chunk.has(12, 71, Blocks.AIR), "unsupported lantern or barrel");
        check(chunk.has(13, 71, Blocks.STONE), "replaceable surface");

        // With the same starting soil and no foreign box, shaping clears grass before the inset.
        var control = new TestChunk(EAST, biomes);
        control.soil(6, -1, 70);
        control.write(at(6, 72), Blocks.GRASS.defaultBlockState());
        place(control, pieces, clip, List.of(), at(7, 70));
        check(control.has(6, 72, Blocks.AIR) && control.has(6, 70, Blocks.STONE), "unprotected headroom");
    }

    private static void malformed(List<RelicPiece> pieces) {
        var ground = pieces.get(0).createTag(context());
        var object = pieces.get(1).createTag(context());
        var bad = ground.copy();
        bad.getList("Ground", Tag.TAG_COMPOUND).getCompound(0).putInt("Delta", 3);
        reject(bad, "unbounded cut");
        bad = object.copy();
        bad.getList("Cells", Tag.TAG_COMPOUND).getCompound(0).putByte("Inset", (byte) 4);
        reject(bad, "unbounded excavation");
        bad = object.copy();
        bad.getList("Cells", Tag.TAG_COMPOUND).getCompound(0).putInt("State", -1);
        reject(bad, "palette index");
        bad = object.copy();
        bad.getList("Palette", Tag.TAG_COMPOUND).getCompound(0).putString("Name", "irisworldgen:missing_block");
        reject(bad, "unknown state");
        bad = object.copy();
        bad.remove("StartChunk");
        reject(bad, "missing owner");
        bad = object.copy();
        bad.putInt("RelicVersion", 2);
        reject(bad, "unknown version");
        bad = object.copy();
        bad.putInt("O", 0);
        reject(bad, "second rotation");
        bad = object.copy();
        bad.putString("Kind", "PLAINS_CAMP");
        reject(bad, "unknown kind");
        bad = object.copy();
        bad.put("BB", ground.get("BB"));
        reject(bad, "inconsistent bounds");
        bad = object.copy();
        for (Tag element : bad.getList("Cells", Tag.TAG_COMPOUND)) {
            var data = (CompoundTag) element;
            if (data.contains("LootTable")) data.remove("LootTableSeed");
        }
        reject(bad, "missing loot seed");
    }

    private static void reject(CompoundTag tag, String reason) {
        try {
            new RelicPiece(context(), tag, StructurePieceType.JIGSAW);
            throw new AssertionError("Accepted " + reason);
        } catch (IllegalArgumentException expected) {
            // A corrupt piece must fail to load before any placement.
        }
    }

    private static StructurePieceSerializationContext context() {
        return new StructurePieceSerializationContext(null,
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), null);
    }

    private static CompoundTag compressed(CompoundTag tag) throws Exception {
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, bytes);
        return NbtIo.readCompressed(new ByteArrayInputStream(bytes.toByteArray()));
    }

    static List<RelicPiece> roundTrip(Plan plan, Kind kind, ChunkPos start) throws Exception {
        var builder = new StructurePiecesBuilder();
        var context = context();
        RelicPiece.addPieces(builder, kind, start, plan, StructurePieceType.JIGSAW);
        var pieces = new ArrayList<RelicPiece>();
        for (var piece : builder.build().pieces()) {
            var tag = piece.createTag(context);
            var key = pieces.isEmpty() ? (kind == Kind.OLD_BURROW
                    ? "generated/ruin/old-burrow" : "generated/stone-circle/plains-stone-circle")
                    : plan.pieces().get(pieces.size() - 1).key();
            check(tag.getInt("RelicVersion") == 1 && tag.getLong("StartChunk") == start.toLong()
                    && tag.getString("Kind").equals(kind.name()) && tag.getString("Key").equals(key)
                    && tag.getInt("O") == -1, "piece identity");
            var loaded = new RelicPiece(context, compressed(tag), StructurePieceType.JIGSAW);
            check(tag.equals(loaded.createTag(context)), "NBT mismatch for " + key);
            pieces.add(loaded);
        }
        check(pieces.size() == plan.pieces().size() + 1, "child count");
        return pieces;
    }

    private static void place(TestChunk chunk, List<RelicPiece> pieces) {
        place(chunk, pieces, BoundingBox.infinite(), List.of(), null);
    }

    // Make even reads outside the current chunk fail. Vanilla runs seam shape updates later.
    private static void place(TestChunk chunk, List<RelicPiece> pieces, BoundingBox clip,
                              List<BoundingBox> occupied, BlockPos denied) {
        for (var piece : pieces) {
            var level = (WorldGenLevel) Proxy.newProxyInstance(RelicPieceSmoke.class.getClassLoader(),
                    new Class<?>[] {WorldGenLevel.class}, (proxy, method, args) -> {
                        BlockPos pos = (BlockPos) args[0];
                        check(new ChunkPos(pos).equals(chunk.getPos()), "cross-chunk access " + pos);
                        return switch (method.getName()) {
                            case "getChunk" -> chunk;
                            case "getBlockState" -> chunk.getBlockState(pos);
                            case "getBlockEntity" -> chunk.getBlockEntity(pos);
                            case "getFluidState" -> chunk.getFluidState(pos);
                            case "isEmptyBlock" -> chunk.getBlockState(pos).isAir();
                            case "isOutsideBuildHeight" -> chunk.isOutsideBuildHeight(pos);
                            case "ensureCanWrite" -> !pos.equals(denied);
                            case "setBlock" -> {
                                check(clip.isInside(pos) && piece.getBoundingBox().isInside(pos)
                                        && !chunk.isOutsideBuildHeight(pos) && !pos.equals(denied)
                                        && occupied.stream().noneMatch(box -> box.isInside(pos)), "illegal write " + pos);
                                yield chunk.write(pos, (BlockState) args[1]);
                            }
                            default -> throw new AssertionError("unexpected world access " + method);
                        };
                    });
            piece.place(level, clip, chunk.getPos(), occupied);
        }
    }

    /** Replay actual v4 sunk rooms, capped cache, dig sites and altar loot after deserialization. */
    private static void baked(Registry<Biome> biomes) throws Exception {
        var root = Files.createTempDirectory("iris-relic-pieces-");
        try (var engine = AuramEngineSmoke.open(root, AuramEngineSmoke.vanillaRegistries(), 104729L, 384)) {
            for (Kind kind : Kind.values()) {
                for (long seed : kind == Kind.OLD_BURROW ? List.of(104731L, 104733L) : List.of(104733L, 104734L)) {
                    var plan = engine.planRelic(kind, 8, 8, seed, (x, z) -> TerrainColumn.pack(72, false),
                            (x, y, z) -> true).orElseThrow();
                    var pieces = roundTrip(plan, kind, ChunkPos.ZERO);
                    var chunks = new HashMap<ChunkPos, TestChunk>();
                    for (var g : plan.ground()) {
                        var pos = new ChunkPos(new BlockPos(g.x(), g.y(), g.z()));
                        chunks.computeIfAbsent(pos, p -> new TestChunk(p, biomes)).soil(g.x(), g.z(), g.naturalY());
                    }
                    chunks.values().forEach(chunk -> place(chunk, pieces));
                    int loot = 0;
                    for (var piece : plan.pieces()) {
                        for (var cell : piece.cells()) {
                            var pos = new BlockPos(cell.x(), cell.y(), cell.z());
                            var chunk = chunks.get(new ChunkPos(pos));
                            if (cell.state().isAir()) check(chunk.getBlockState(pos).isAir(), "lost clear at " + pos);
                            if (cell.loot() == null) continue;
                            check(chunk.getBlockState(pos) == cell.state(), "lost fixture at " + pos);
                            CampPieceSmoke.checkLoot(chunk, pos, cell.loot(), cell.lootSeed());
                            loot++;
                        }
                    }
                    check(loot > 0, "no fixture evidence for " + kind + " layout " + seed);
                }
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
