package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner.Cell;
import art.arcane.iris.auram.engine.CampPlanner.Ground;
import art.arcane.iris.auram.engine.CampPlanner.Piece;
import art.arcane.iris.auram.engine.CampPlanner.Plan;
import com.mojang.serialization.Lifecycle;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;

/** Mapped Java 17 smoke. A vanilla type supplies only the registry id outside Forge's mod bus. */
public final class CampPieceSmoke {
    private static final String CAMP = "irisworldgen:chests/sites/camp";
    private static final String TOOLS = "irisworldgen:chests/global-tools";

    private CampPieceSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var biomes = biomes();
        var chest = Blocks.CHEST.defaultBlockState().rotate(Rotation.CLOCKWISE_90);
        var platform = Blocks.SPRUCE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP);
        var plan = new Plan(List.of(
                new Ground(-2, -1, 70, 72, 3, null),
                new Ground(-1, -1, 74, 72, 3, null),
                new Ground(0, -1, 72, 72, 4, Blocks.COARSE_DIRT.defaultBlockState()),
                new Ground(1, -1, 72, 72, 3, Blocks.DIRT_PATH.defaultBlockState()),
                new Ground(3, -1, 72, 74, 1, null)),
                List.of(new Piece("procedural/sites/camp/camp-chest", List.of(
                        cell(-1, 72, Blocks.COARSE_DIRT),
                        new Cell(-1, 73, -1, chest, TOOLS, 281474976710655L),
                        new Cell(-2, 73, -1, platform, null, 0),
                        cell(-2, 74, Blocks.LANTERN),
                        cell(-3, 75, Blocks.AIR))),
                        new Piece("procedural/sites/camp/camp-cart", List.of(
                                cell(0, 72, Blocks.ANDESITE),
                                cell(0, 73, Blocks.CAMPFIRE),
                                new Cell(1, 73, -1, Blocks.BARREL.defaultBlockState(), CAMP, 123456789L),
                                cell(2, 73, Blocks.BARREL),
                                cell(3, 73, Blocks.WHITE_WOOL),
                                cell(4, 73, Blocks.WHITE_WOOL),
                                cell(5, 73, Blocks.WHITE_WOOL),
                                cell(6, 73, Blocks.LANTERN),
                                cell(7, 73, Blocks.SPRUCE_FENCE),
                                cell(8, 73, Blocks.WHITE_WOOL)))));
        var pieces = roundTrip(plan);
        check(pieces.get(0).getBoundingBox().equals(new BoundingBox(-2, 70, -1, 3, 76, -1)), "earthworks box");
        check(pieces.get(1).getBoundingBox().equals(new BoundingBox(-3, 72, -1, -1, 75, -1)), "object box");
        check(pieces.get(2).getBoundingBox().equals(new BoundingBox(0, 72, -1, 8, 73, -1)), "second object box");

        var west = new TestChunk(new ChunkPos(-1, -1), biomes);
        var east = new TestChunk(new ChunkPos(0, -1), biomes);
        west.soil(-2, -1, 70);
        west.soil(-1, -1, 74);
        west.setBlockState(at(-3, 75), Blocks.GRASS.defaultBlockState(), false);
        for (int x = 0; x <= 5; x++) {
            east.soil(x, -1, 72);
        }
        east.setBlockState(at(1, 75), Blocks.GRASS.defaultBlockState(), false);
        east.setBlockState(at(4, 73), Blocks.WATER.defaultBlockState(), false);
        east.setBlockState(at(5, 73), Blocks.OBSIDIAN.defaultBlockState(), false);
        var excluded = List.of(new BoundingBox(at(3, 73)));
        east.place(pieces, new BoundingBox(-8, 0, -4, 7, 100, 0), excluded);
        west.place(pieces, BoundingBox.infinite(), excluded);
        check(west.has(-2, 70, Blocks.DIRT) && west.has(-2, 71, Blocks.DIRT)
                && west.has(-2, 72, Blocks.GRASS_BLOCK), "fill with retained surface");
        check(west.has(-1, 72, Blocks.COARSE_DIRT) && west.has(-1, 74, Blocks.AIR), "cut and pad");
        check(west.has(-2, 74, Blocks.LANTERN) && west.has(-3, 75, Blocks.AIR), "supported lantern and explicit air");
        check(west.getBlockState(at(-1, 73)).getValue(BlockStateProperties.HORIZONTAL_FACING) == Direction.EAST,
                "chest rotated exactly once");
        check(east.has(0, 72, Blocks.ANDESITE) && east.has(0, 73, Blocks.CAMPFIRE), "inset ring");
        check(east.has(1, 72, Blocks.DIRT_PATH) && east.has(1, 75, Blocks.AIR), "path and headroom");
        check(east.has(3, 72, Blocks.GRASS_BLOCK) && east.has(3, 73, Blocks.AIR), "foreign structure");
        check(east.has(4, 73, Blocks.WATER) && east.has(5, 73, Blocks.OBSIDIAN), "fluid and solid");
        check(east.has(6, 73, Blocks.AIR) && east.has(8, 73, Blocks.AIR), "unsupported and clipped cells");
        check(east.has(7, 73, Blocks.SPRUCE_FENCE)
                && east.getPostProcessing()[east.getSectionIndex(73)].size() == 1, "fence shape pass");
        checkLoot(west, at(-1, 73), TOOLS, 281474976710655L);
        checkLoot(east, at(1, 73), CAMP, 123456789L);
        check(!east.getBlockEntity(at(2, 73)).saveWithoutMetadata().contains("LootTable"), "decorative barrel");

        var opened = (RandomizableContainerBlockEntity) west.getBlockEntity(at(-1, 73));
        opened.setLootTable(null, 0L);
        west.place(roundTrip(plan), BoundingBox.infinite(), excluded);
        check(west.getBlockEntity(at(-1, 73)) == opened && !opened.saveWithoutMetadata().contains("LootTable"),
                "replaying a saved child replaced or refilled a spent chest");
        var occupied = new TestChunk(new ChunkPos(0, -1), biomes);
        occupied.soil(1, -1, 72);
        occupied.write(at(1, 73), chest);
        var other = occupied.getBlockEntity(at(1, 73));
        occupied.place(pieces, BoundingBox.infinite(), excluded);
        check(occupied.getBlockEntity(at(1, 73)) == other && occupied.has(1, 73, Blocks.CHEST)
                && !other.saveWithoutMetadata().contains("LootTable"), "pre-existing container");
        System.out.println("CampPiece smoke passed");
    }

    private static BlockPos at(int x, int y) {
        return new BlockPos(x, y, -1);
    }

    private static Cell cell(int x, int y, Block block) {
        return new Cell(x, y, -1, block.defaultBlockState(), null, 0L);
    }

    static List<CampPiece> roundTrip(Plan plan) throws Exception {
        var type = StructurePieceType.JIGSAW;
        var context = new StructurePieceSerializationContext(null,
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), null);
        var builder = new StructurePiecesBuilder();
        CampPiece.addPieces(builder, plan, type);
        var pieces = new ArrayList<CampPiece>();
        for (var piece : builder.build().pieces()) {
            var tag = piece.createTag(context);
            String key = pieces.isEmpty() ? "generated/camp/plains-camp" : plan.pieces().get(pieces.size() - 1).key();
            check(tag.getString("Key").equals(key) && tag.getInt("O") == -1, "key or orientation");
            var bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(tag, bytes);
            var read = NbtIo.readCompressed(new ByteArrayInputStream(bytes.toByteArray()));
            var loaded = new CampPiece(context, read, type);
            check(tag.equals(loaded.createTag(context)), "NBT mismatch for " + key);
            pieces.add(loaded);
        }
        check(pieces.size() == plan.pieces().size() + 1, "child count");
        return pieces;
    }

    static Registry<Biome> biomes() {
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        var plains = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        biomes.register(Biomes.PLAINS, plains.value(), Lifecycle.stable());
        return biomes.freeze();
    }

    static void checkLoot(TestChunk chunk, BlockPos pos, String table, long seed) {
        var tag = chunk.getBlockEntity(pos).saveWithoutMetadata();
        check(table.equals(tag.getString("LootTable")) && seed == tag.getLong("LootTableSeed"), "loot at " + pos);
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    /** Real protochunk storage with a deliberately strict, single-chunk WorldGenLevel facade. */
    static final class TestChunk extends ProtoChunk {
        TestChunk(ChunkPos pos, Registry<Biome> biomes) {
            super(pos, UpgradeData.EMPTY, LevelHeightAccessor.create(-64, 384), biomes, null);
        }

        void soil(int x, int z, int y) {
            for (int i = y - 3; i <= y; i++) {
                setBlockState(new BlockPos(x, i, z), (i == y ? Blocks.GRASS_BLOCK : Blocks.DIRT).defaultBlockState(), false);
            }
        }

        boolean has(int x, int y, Block block) {
            return getBlockState(at(x, y)).is(block);
        }

        boolean write(BlockPos pos, BlockState state) {
            setBlockState(pos, state, false);
            if (state.getBlock() instanceof EntityBlock block) {
                setBlockEntity(block.newBlockEntity(pos, state));
            }
            return true;
        }

        void place(List<CampPiece> pieces, BoundingBox clip, List<BoundingBox> occupied) {
            for (CampPiece piece : pieces) {
                var level = (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {WorldGenLevel.class}, (proxy, method, args) -> {
                            BlockPos pos = (BlockPos) args[0];
                            check(new ChunkPos(pos).equals(getPos()), "cross-chunk access " + pos);
                            return switch (method.getName()) {
                                case "getChunk" -> this;
                                case "getBlockState" -> getBlockState(pos);
                                case "getBlockEntity" -> getBlockEntity(pos);
                                case "isOutsideBuildHeight" -> isOutsideBuildHeight(pos);
                                case "ensureCanWrite" -> true;
                                case "setBlock" -> {
                                    check(clip.isInside(pos) && piece.getBoundingBox().isInside(pos)
                                            && !isOutsideBuildHeight(pos) && occupied.stream().noneMatch(box -> box.isInside(pos)),
                                            "out-of-bounds write " + pos);
                                    yield write(pos, (BlockState) args[1]);
                                }
                                default -> throw new AssertionError("unexpected world access " + method);
                            };
                        });
                piece.place(level, clip, getPos(), occupied);
            }
        }
    }
}
