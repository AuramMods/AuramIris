package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.CampPlanner.Ground;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CandleBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;

/** A saved terrain pass or one rotated, baked object. Placement needs no pack or planner. */
final class RelicPiece extends StructurePiece {
    private static final int VERSION = 1;
    private final RelicPlanner.Kind kind;
    private final ChunkPos owner;
    private final String key;
    private final List<Ground> ground;
    private final List<Write> cells;

    // Only explicit cells in the first four soil layers may displace soil. Above grade is -1.
    private record Write(BlockPos pos, BlockState state, int inset, ResourceLocation table, long seed) {
        Write {
            boolean fixture = state.is(Blocks.CHEST) || state.is(Blocks.BARREL) || state.is(Blocks.SUSPICIOUS_GRAVEL);
            if (inset < -1 || inset > 3 || (table == null) != (seed == 0) || table != null && !fixture) {
                throw new IllegalArgumentException("Invalid relic instruction at " + pos);
            }
        }

        // Clear buried rooms before fixtures, build bottom-up, then hang vines from the top down.
        private int pass() {
            if (state.isAir()) return 0;
            Block block = state.getBlock();
            if (block == Blocks.VINE || block == Blocks.HANGING_ROOTS || block == Blocks.LANTERN) return 4;
            if (block instanceof CarpetBlock || block instanceof BushBlock || block instanceof CandleBlock
                    || block instanceof FlowerPotBlock) return 3;
            if (state.hasBlockEntity() || block instanceof FallingBlock) return 2;
            return 1;
        }

        private static final Comparator<Write> ORDER = Comparator.comparingInt(Write::pass)
                .thenComparingInt(w -> w.pass() == 4 ? -w.pos.getY() : w.pos.getY());
    }

    static void addPieces(StructurePiecesBuilder builder, RelicPlanner.Kind kind, ChunkPos start,
                          CampPlanner.Plan plan) {
        addPieces(builder, kind, start, plan, IrisRelic.PIECE.get());
    }

    static void addPieces(StructurePiecesBuilder builder, RelicPlanner.Kind kind, ChunkPos start,
                          CampPlanner.Plan plan, StructurePieceType type) {
        var grades = new HashMap<Long, Integer>();
        for (Ground g : plan.ground()) {
            grades.put(ChunkPos.asLong(g.x(), g.z()), g.y());
        }
        builder.addPiece(new RelicPiece(type, kind, start, groundKey(kind), plan.ground(), List.of()));
        for (var object : plan.pieces()) {
            var writes = new ArrayList<Write>(object.cells().size());
            for (var cell : object.cells()) {
                Integer grade = grades.get(ChunkPos.asLong(cell.x(), cell.z()));
                int inset = grade == null || cell.y() > grade ? -1 : grade - cell.y();
                writes.add(new Write(new BlockPos(cell.x(), cell.y(), cell.z()), cell.state(), inset,
                        cell.loot() == null ? null : table(cell.loot()), cell.lootSeed()));
            }
            writes.sort(Write.ORDER);
            builder.addPiece(new RelicPiece(type, kind, start, object.key(), List.of(), writes));
        }
    }

    private static ResourceLocation table(String id) {
        var table = ResourceLocation.tryParse(id);
        if (table == null || !table.toString().equals(id)) {
            throw new IllegalArgumentException("Invalid relic loot table " + id);
        }
        return table;
    }

    private static String groundKey(RelicPlanner.Kind kind) {
        return switch (kind) {
            case OLD_BURROW -> "generated/ruin/old-burrow";
            case PLAINS_STONE_CIRCLE -> "generated/stone-circle/plains-stone-circle";
        };
    }

    private RelicPiece(StructurePieceType type, RelicPlanner.Kind kind, ChunkPos owner, String key,
                       List<Ground> ground, List<Write> cells) {
        super(type, 0, bounds(ground, cells));
        setOrientation(null);
        this.kind = kind;
        this.owner = owner;
        this.key = key;
        this.ground = List.copyOf(ground);
        this.cells = List.copyOf(cells);
        validate();
    }

    private static BoundingBox bounds(List<Ground> ground, List<Write> cells) {
        if (!ground.isEmpty()) {
            return BoundingBox.encapsulatingBoxes(ground.stream().map(g -> new BoundingBox(
                    g.x(), Math.min(g.naturalY(), g.y()), g.z(),
                    g.x(), Math.max(g.naturalY(), g.y() + g.headroom()), g.z())).toList()).orElseThrow();
        }
        return BoundingBox.encapsulatingPositions(cells.stream().map(Write::pos).toList()).orElseThrow();
    }

    private void validate() {
        boolean valid = groundKey(kind).equals(key) ? !ground.isEmpty() && cells.isEmpty()
                : !key.isBlank() && ground.isEmpty() && !cells.isEmpty();
        if (!valid || getOrientation() != null) {
            throw new IllegalArgumentException("Invalid relic piece " + key);
        }
        for (Ground g : ground) {
            if (Math.abs((long) g.naturalY() - g.y()) > 2 || g.headroom() < 0 || g.headroom() > 32
                    || g.path() != null) {
                throw new IllegalArgumentException("Invalid relic earthworks " + g);
            }
        }
    }

    RelicPiece(StructurePieceSerializationContext context, CompoundTag tag) {
        this(context, tag, IrisRelic.PIECE.get());
    }

    RelicPiece(StructurePieceSerializationContext context, CompoundTag tag, StructurePieceType type) {
        super(type, tag);
        if (tag.getInt("RelicVersion") != VERSION || !tag.contains("StartChunk", Tag.TAG_LONG)) {
            throw new IllegalArgumentException("Missing relic owner or unsupported relic version");
        }
        kind = RelicPlanner.Kind.valueOf(tag.getString("Kind"));
        owner = new ChunkPos(tag.getLong("StartChunk"));
        key = tag.getString("Key");
        var blocks = context.registryAccess().lookupOrThrow(Registries.BLOCK);
        var palette = new ArrayList<BlockState>();
        for (Tag entry : tag.getList("Palette", Tag.TAG_COMPOUND)) {
            var state = NbtUtils.readBlockState(blocks, (CompoundTag) entry);
            if (!NbtUtils.writeBlockState(state).equals(entry)) {
                throw new IllegalArgumentException("Unknown relic block state " + entry);
            }
            palette.add(state);
        }

        var columns = new ArrayList<Ground>();
        for (Tag entry : tag.getList("Ground", Tag.TAG_COMPOUND)) {
            var data = (CompoundTag) entry;
            var pos = absolute(data);
            if (!data.contains("Delta", Tag.TAG_INT) || !data.contains("Headroom", Tag.TAG_INT)) {
                throw new IllegalArgumentException("Incomplete relic column " + pos);
            }
            columns.add(new Ground(pos.getX(), pos.getZ(), pos.getY() + data.getInt("Delta"),
                    pos.getY(), data.getInt("Headroom"), null));
        }
        var writes = new ArrayList<Write>();
        for (Tag entry : tag.getList("Cells", Tag.TAG_COMPOUND)) {
            var data = (CompoundTag) entry;
            var pos = absolute(data);
            int index = data.getInt("State");
            if (!data.contains("State", Tag.TAG_INT) || index < 0 || index >= palette.size()
                    || data.contains("Inset") && !data.contains("Inset", Tag.TAG_BYTE)) {
                throw new IllegalArgumentException("Invalid relic cell " + pos);
            }
            writes.add(new Write(pos, palette.get(index), data.contains("Inset") ? data.getByte("Inset") : -1,
                    data.contains("LootTable") ? table(data.getString("LootTable")) : null,
                    data.getLong("LootTableSeed")));
        }
        ground = List.copyOf(columns);
        cells = List.copyOf(writes);
        validate();
        if (!boundingBox.equals(bounds(ground, cells))) {
            throw new IllegalArgumentException("Invalid relic bounds for " + key);
        }
    }

    private BlockPos absolute(CompoundTag data) {
        if (!data.contains("Pos", Tag.TAG_LONG)) throw new IllegalArgumentException("Missing relic position");
        return BlockPos.of(data.getLong("Pos")).offset(boundingBox.minX(), boundingBox.minY(), boundingBox.minZ());
    }

    private CompoundTag relative(BlockPos pos) {
        var tag = new CompoundTag();
        tag.putLong("Pos", pos.offset(-boundingBox.minX(), -boundingBox.minY(), -boundingBox.minZ()).asLong());
        return tag;
    }

    @Override
    protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putInt("RelicVersion", VERSION);
        tag.putString("Kind", kind.name());
        tag.putString("Key", key);
        tag.putLong("StartChunk", owner.toLong());
        var palette = new LinkedHashMap<BlockState, Integer>();
        var instructions = new ListTag();
        for (Ground g : ground) {
            var data = relative(new BlockPos(g.x(), g.y(), g.z()));
            data.putInt("Delta", g.naturalY() - g.y());
            data.putInt("Headroom", g.headroom());
            instructions.add(data);
        }
        for (Write cell : cells) {
            var data = relative(cell.pos());
            data.putInt("State", palette.computeIfAbsent(cell.state(), state -> palette.size()));
            if (cell.inset() >= 0) data.putByte("Inset", (byte) cell.inset());
            if (cell.table() != null) {
                data.putString("LootTable", cell.table().toString());
                data.putLong("LootTableSeed", cell.seed());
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
        if (!(generator instanceof IrisChunkGenerator iris) || iris.irisHabitatVersion() != 2
                || iris.dimensionLabel() == null || !(level instanceof WorldGenRegion region)
                || !region.getCenter().equals(chunk) || region.getLevel().dimension() != Level.OVERWORLD
                || region.getLevel().getChunkSource().getGenerator() != generator) {
            return;
        }
        place(level, clip, chunk, occupied(structures.startsForStructure(chunk, structure -> true), clip));
    }

    List<BoundingBox> occupied(List<StructureStart> starts, BoundingBox clip) {
        var occupied = new ArrayList<BoundingBox>();
        for (var start : starts) {
            // StructureStart.placeInChunk iterates this exact list, also after NBT load.
            // Another registered structure can use the very same relic kind and start chunk.
            if (owner.equals(start.getChunkPos()) && start.getStructure() instanceof IrisRelic relic
                    && relic.kind() == kind && start.getPieces().contains(this)) {
                continue;
            }
            for (var other : start.getPieces()) {
                var box = other.getBoundingBox();
                if (box.intersects(clip) && box.intersects(boundingBox)) occupied.add(box);
            }
        }
        return occupied;
    }

    void place(WorldGenLevel level, BoundingBox clip, ChunkPos chunk, List<BoundingBox> occupied) {
        var window = new Window(level, boundingBox, clip, chunk, occupied, cells);
        for (Ground column : ground) window.shape(column);
        for (Write cell : cells) window.put(cell);
    }

    private record Window(WorldGenLevel level, BoundingBox piece, BoundingBox clip,
                          ChunkPos chunk, List<BoundingBox> occupied, List<Write> cells) {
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
            if (g.y() < g.naturalY()) {
                var above = natural.above();
                if (level.isOutsideBuildHeight(above)) return;
                var cover = level.getBlockState(above);
                if (!cover.canBeReplaced() || !cover.getFluidState().isEmpty()) return;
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
            for (int y = low; y <= high; y++) {
                BlockPos pos = new BlockPos(g.x(), y, g.z());
                BlockState target = y < g.y() ? Blocks.DIRT.defaultBlockState()
                        : y > g.y() ? Blocks.AIR.defaultBlockState() : surface;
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

        private void put(Write cell) {
            BlockPos pos = cell.pos();
            BlockState state = cell.state();
            BlockState old = editable(pos);
            if (old == null || old == state) return;
            if (!old.canBeReplaced() && (cell.inset() < 0 || !soil(old))) return;
            // The adjacent chunk may not have generated its support yet. Vanilla checks these
            // faces in LevelChunk.postProcessGeneration once both sides are available.
            if (!crossesSeam(state, pos) && !state.canSurvive(level, pos)) return;
            Block block = state.getBlock();
            if (state.hasBlockEntity() || block instanceof FallingBlock || block instanceof FlowerPotBlock) {
                if (level.isOutsideBuildHeight(pos.below())) return;
                BlockState support = level.getBlockState(pos.below());
                if (FallingBlock.isFree(support) || !support.getFluidState().isEmpty()) return;
            }
            if (state.is(Blocks.CHEST)) {
                BlockPos lid = pos.above();
                if (level.isOutsideBuildHeight(lid)) return;
                BlockState cover = level.getBlockState(lid);
                // The deep cot deliberately hides one cache under an authored turf block.
                if (cover.isRedstoneConductor(level, lid)
                        && cells.stream().noneMatch(w -> w.pos().equals(lid) && w.state() == cover)) return;
            }
            if (!level.setBlock(pos, state, Block.UPDATE_CLIENTS)) return;
            if (block instanceof FenceBlock || block instanceof WallBlock || block instanceof StairBlock
                    || block == Blocks.VINE || block == Blocks.HANGING_ROOTS || block == Blocks.LANTERN) {
                level.getChunk(pos).markPosForPostprocessing(pos);
            }
            if (cell.table() == null) return;
            var entity = level.getBlockEntity(pos);
            if (entity instanceof RandomizableContainerBlockEntity container) {
                container.setLootTable(cell.table(), cell.seed());
            } else if (entity instanceof BrushableBlockEntity brushable) {
                brushable.setLootTable(cell.table(), cell.seed());
            } else {
                throw new IllegalStateException("Missing relic loot block entity at " + pos);
            }
            entity.setChanged();
        }

        private boolean crossesSeam(BlockState state, BlockPos pos) {
            if (!state.is(Blocks.VINE)) return false;
            for (Direction face : Direction.Plane.HORIZONTAL) {
                if (state.getValue(VineBlock.getPropertyForFace(face))
                        && ChunkPos.asLong(pos.relative(face)) != chunk.toLong()) return true;
            }
            return false;
        }
    }
}
