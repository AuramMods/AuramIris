package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.CampPlanner.Cell;
import art.arcane.iris.auram.engine.CampPlanner.Ground;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;

/** One saved earthworks pass or one baked Iris object. Placement never consults the pack. */
final class CampPiece extends StructurePiece {
    private static final int VERSION = 1;
    private static final String GROUND = "generated/camp/plains-camp";
    private final String key;
    private final List<Ground> ground;
    private final List<Cell> cells;

    static void addPieces(StructurePiecesBuilder builder, CampPlanner.Plan plan) {
        addPieces(builder, plan, IrisCamp.PIECE.get());
    }

    static void addPieces(StructurePiecesBuilder builder, CampPlanner.Plan plan, StructurePieceType type) {
        builder.addPiece(new CampPiece(type, GROUND, plan.ground(), List.of()));
        for (var object : plan.pieces()) {
            builder.addPiece(new CampPiece(type, object.key(), List.of(), object.cells()));
        }
    }

    private CampPiece(StructurePieceType type, String key, List<Ground> ground, List<Cell> cells) {
        super(type, 0, bounds(ground, cells));
        // The planner has already rotated both the coordinates and the full block states.
        setOrientation(null);
        this.key = key;
        this.ground = ground;
        this.cells = cells;
    }

    private static BoundingBox bounds(List<Ground> ground, List<Cell> cells) {
        if (!ground.isEmpty()) {
            return BoundingBox.encapsulatingBoxes(ground.stream().map(g -> new BoundingBox(
                    g.x(), Math.min(g.naturalY(), g.y()), g.z(),
                    g.x(), Math.max(g.naturalY(), g.y() + g.headroom()), g.z())).toList()).orElseThrow();
        }
        return BoundingBox.encapsulatingPositions(cells.stream()
                .map(c -> new BlockPos(c.x(), c.y(), c.z())).toList()).orElseThrow();
    }

    CampPiece(StructurePieceSerializationContext context, CompoundTag tag) {
        this(context, tag, IrisCamp.PIECE.get());
    }

    CampPiece(StructurePieceSerializationContext context, CompoundTag tag, StructurePieceType type) {
        super(type, tag);
        if (tag.getInt("CampVersion") != VERSION) {
            throw new IllegalArgumentException("Unsupported camp piece version " + tag.getInt("CampVersion"));
        }
        key = tag.getString("Key");
        var blocks = context.registryAccess().lookupOrThrow(Registries.BLOCK);
        var palette = new ArrayList<BlockState>();
        for (Tag entry : tag.getList("Palette", Tag.TAG_COMPOUND)) {
            BlockState state = NbtUtils.readBlockState(blocks, (CompoundTag) entry);
            if (!NbtUtils.writeBlockState(state).equals(entry)) {
                throw new IllegalArgumentException("Unknown camp block state " + entry);
            }
            palette.add(state);
        }

        var columns = new ArrayList<Ground>();
        var object = new ArrayList<Cell>();
        for (Tag entry : tag.getList("Ground", Tag.TAG_COMPOUND)) {
            var data = (CompoundTag) entry;
            var pos = absolute(data);
            columns.add(new Ground(pos.getX(), pos.getZ(), pos.getY() + data.getInt("Delta"), pos.getY(),
                    data.getInt("Headroom"), data.contains("Path") ? palette.get(data.getInt("Path")) : null));
        }
        for (Tag entry : tag.getList("Cells", Tag.TAG_COMPOUND)) {
            var data = (CompoundTag) entry;
            var pos = absolute(data);
            object.add(new Cell(pos.getX(), pos.getY(), pos.getZ(), palette.get(data.getInt("State")),
                    data.contains("LootTable") ? data.getString("LootTable") : null, data.getLong("LootTableSeed")));
        }
        ground = List.copyOf(columns);
        cells = List.copyOf(object);
        boolean validPayload = GROUND.equals(key) ? !ground.isEmpty() && cells.isEmpty()
                : !key.isEmpty() && ground.isEmpty() && !cells.isEmpty();
        if (!validPayload
                || getOrientation() != null || !boundingBox.equals(bounds(ground, cells))) {
            throw new IllegalArgumentException("Invalid camp piece " + key);
        }
    }

    private BlockPos absolute(CompoundTag data) {
        return BlockPos.of(data.getLong("Pos")).offset(boundingBox.minX(), boundingBox.minY(), boundingBox.minZ());
    }

    private CompoundTag relative(int x, int y, int z) {
        var tag = new CompoundTag();
        tag.putLong("Pos", BlockPos.asLong(x - boundingBox.minX(), y - boundingBox.minY(), z - boundingBox.minZ()));
        return tag;
    }

    @Override
    protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putInt("CampVersion", VERSION);
        tag.putString("Key", key);
        var palette = new LinkedHashMap<BlockState, Integer>();
        var instructions = new ListTag();
        for (Ground g : ground) {
            var data = relative(g.x(), g.y(), g.z());
            data.putInt("Delta", g.naturalY() - g.y());
            data.putInt("Headroom", g.headroom());
            if (g.path() != null) {
                data.putInt("Path", palette.computeIfAbsent(g.path(), state -> palette.size()));
            }
            instructions.add(data);
        }
        for (Cell cell : cells) {
            var data = relative(cell.x(), cell.y(), cell.z());
            data.putInt("State", palette.computeIfAbsent(cell.state(), state -> palette.size()));
            if (cell.loot() != null) {
                data.putString("LootTable", cell.loot());
                data.putLong("LootTableSeed", cell.lootSeed());
            }
            instructions.add(data);
        }
        tag.put(ground.isEmpty() ? "Cells" : "Ground", instructions);
        var states = new ListTag();
        palette.keySet().forEach(state -> states.add(NbtUtils.writeBlockState(state)));
        tag.put("Palette", states);
    }

    @Override
    public void postProcess(WorldGenLevel level, StructureManager structures, ChunkGenerator generator,
                            RandomSource random, BoundingBox clip, ChunkPos chunk, BlockPos origin) {
        if (!(generator instanceof IrisChunkGenerator iris) || !iris.irisHabitatsEnabled() || iris.dimensionLabel() == null
                || !(level instanceof WorldGenRegion region) || !region.getCenter().equals(chunk)
                || region.getLevel().dimension() != Level.OVERWORLD
                || region.getLevel().getChunkSource().getGenerator() != generator) {
            return;
        }

        // The decoration manager resolves existing references from the bounded WorldGenRegion.
        var occupied = new ArrayList<BoundingBox>();
        for (var start : structures.startsForStructure(chunk, structure -> !(structure instanceof IrisCamp))) {
            for (var other : start.getPieces()) {
                var box = other.getBoundingBox();
                if (box.intersects(clip) && box.intersects(boundingBox)) {
                    occupied.add(box);
                }
            }
        }
        place(level, clip, chunk, occupied);
    }

    void place(WorldGenLevel level, BoundingBox clip, ChunkPos chunk, List<BoundingBox> occupied) {
        var window = new Window(level, boundingBox, clip, chunk, occupied);
        for (Ground column : ground) {
            window.shape(column);
        }
        for (Cell cell : cells) {
            window.put(cell);
        }
    }

    private record Window(WorldGenLevel level, BoundingBox piece, BoundingBox clip,
                          ChunkPos chunk, List<BoundingBox> occupied) {
        private BlockState editable(BlockPos pos) {
            if (ChunkPos.asLong(pos) != chunk.toLong() || !clip.isInside(pos) || !piece.isInside(pos)
                    || level.isOutsideBuildHeight(pos) || !level.ensureCanWrite(pos)) {
                return null;
            }
            for (var box : occupied) {
                if (box.isInside(pos)) {
                    return null;
                }
            }
            BlockState old = level.getBlockState(pos);
            if (old.hasBlockEntity() || !old.getFluidState().isEmpty() || old.is(BlockTags.FEATURES_CANNOT_REPLACE)
                    || level.getBlockEntity(pos) != null) {
                return null;
            }
            return old;
        }

        private static boolean soil(BlockState state) {
            return state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT)
                    || state.is(Blocks.ROOTED_DIRT) || state.is(Blocks.PODZOL) || state.is(Blocks.DIRT_PATH);
        }

        private void shape(Ground g) {
            BlockPos natural = new BlockPos(g.x(), g.naturalY(), g.z());
            BlockState surface = editable(natural);
            if (surface == null || !soil(surface)) {
                return;
            }
            if (g.y() < g.naturalY() && !level.getBlockState(natural.above()).canBeReplaced()) {
                return;
            }

            // Check the whole cut/fill before touching the footing. Never tunnel through a conflict.
            int low = Math.min(g.naturalY(), g.y());
            int high = Math.max(g.naturalY(), g.y());
            for (int y = low; y <= high; y++) {
                if (y == g.naturalY()) {
                    continue;
                }
                BlockState old = editable(new BlockPos(g.x(), y, g.z()));
                if (old == null || (y < g.naturalY() ? !soil(old) : !old.canBeReplaced())) {
                    return;
                }
            }
            BlockState top = g.path() == null ? surface : g.path();
            for (int y = low; y <= high; y++) {
                BlockPos pos = new BlockPos(g.x(), y, g.z());
                BlockState target = y < g.y() ? Blocks.DIRT.defaultBlockState()
                        : y > g.y() ? Blocks.AIR.defaultBlockState() : top;
                if (level.getBlockState(pos) != target) {
                    level.setBlock(pos, target, Block.UPDATE_CLIENTS);
                }
            }
            for (int y = high + 1; y <= g.y() + g.headroom(); y++) {
                BlockPos pos = new BlockPos(g.x(), y, g.z());
                if (level.isOutsideBuildHeight(pos) || !clip.isInside(pos)) {
                    break;
                }
                BlockState old = editable(pos);
                if (old != null && !old.isAir() && old.canBeReplaced()) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }

        private void put(Cell cell) {
            BlockPos pos = new BlockPos(cell.x(), cell.y(), cell.z());
            BlockState old = editable(pos);
            BlockState state = cell.state();
            if (old == null || old == state) {
                return;
            }
            // Only the fire ring and chest pad are inset. Explicit air clears only vegetation.
            boolean inset = cell.y() == piece.minY() && soil(old) && (state.is(Blocks.COARSE_DIRT)
                    || state.is(Blocks.ANDESITE) || state.is(Blocks.COBBLESTONE) || state.is(Blocks.MOSSY_COBBLESTONE));
            if ((!inset && !old.canBeReplaced()) || !state.canSurvive(level, pos)) {
                return;
            }
            if (state.hasBlockEntity()) {
                BlockState support = level.getBlockState(pos.below());
                if (support.canBeReplaced() || !support.getFluidState().isEmpty()) {
                    return;
                }
            }
            if (state.is(Blocks.CHEST) && level.getBlockState(pos.above()).isRedstoneConductor(level, pos.above())) {
                return;
            }
            if (!level.setBlock(pos, state, Block.UPDATE_CLIENTS)) {
                return;
            }
            if (state.is(Blocks.SPRUCE_FENCE)) {
                level.getChunk(pos).markPosForPostprocessing(pos);
            }
            if (cell.loot() != null && level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity container) {
                var table = Objects.requireNonNull(ResourceLocation.tryParse(cell.loot()), cell.loot());
                container.setLootTable(table, cell.lootSeed());
                container.setChanged();
            }
        }
    }
}
