package art.arcane.iris.auram.objects;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Baked Iris Overworld 4024 surface objects. See tools/objects for sources and format. */
public final class ObjectAtlas {
    private static final String PATH = "/auram/objects/habitats.ioa.gz";
    private static final int ROCK = 6;
    private static final int LEAF = 17;
    private static final BlockState[] PALETTE = palette();
    private static final Shape[][][] SHAPES = load();

    private ObjectAtlas() {}

    public enum Family {
        FIELD_OAK(59701, 8, true),
        BOULDER_NEST(88631, 10, false),
        BARE_ROCK(82984, 8, false),
        WISTERIA(72118, 12, true),
        LEANING_WISTERIA(38681, 10, true),
        CHALK_NEEDLES(64278, 8, false),
        CHALK_OUTCROP(65697, 10, false);

        private final long seed;
        private final int variants;
        private final boolean tree;

        Family(long seed, int variants, boolean tree) {
            this.seed = seed;
            this.variants = variants;
            this.tree = tree;
        }

        public long seed() { return seed; }
        public int variants() { return variants; }
        public boolean tree() { return tree; }
    }

    /** One positive quarter turn takes (x,z) to (-z,x), including the timber axes. */
    public static Shape shape(Family family, int variant, int quarterTurns) {
        return SHAPES[family.ordinal()][variant][quarterTurns & 3];
    }

    /** Offsets from first air. Solid feet come first, then other solids, then all foliage. */
    public static final class Shape {
        private final Family family;
        private final int[] cells;
        private final int minX, maxX, minZ, maxZ, height, footCount, solidCount;

        private Shape(Family family, int[] cells) throws IOException {
            this.family = family;
            this.cells = cells;
            int left = 15, right = -15, back = 15, front = -15, top = 0, feet = 0, solids = 0;
            for (int i = 0; i < cells.length; i++) {
                int x = dx(i), y = dy(i), z = dz(i), type = type(i);
                if (Math.abs(x) > 15 || Math.abs(z) > 15 || type >= PALETTE.length
                        || family.tree() != (type < ROCK || type >= LEAF)) {
                    throw new IOException("Invalid " + family + " cell " + i);
                }
                if (type < LEAF) {
                    if (i != solids || (y == 0 && i != feet)) {
                        throw new IOException("Unordered " + family + " cells");
                    }
                    solids++;
                    if (y == 0) feet++;
                }
                left = Math.min(left, x);
                right = Math.max(right, x);
                back = Math.min(back, z);
                front = Math.max(front, z);
                top = Math.max(top, y);
            }
            if (feet == 0) throw new IOException("No footing for " + family);
            minX = left;
            maxX = right;
            minZ = back;
            maxZ = front;
            height = top + 1;
            footCount = feet;
            solidCount = solids;
        }

        public Family family() { return family; }
        public int size() { return cells.length; }
        public int minX() { return minX; }
        public int maxX() { return maxX; }
        public int minZ() { return minZ; }
        public int maxZ() { return maxZ; }
        public int height() { return height; }
        public int footCount() { return footCount; }
        public int solidCount() { return solidCount; }
        public int dx(int i) { return cells[i] >> 24; }
        public int dy(int i) { return (cells[i] >>> 16) & 255; }
        public int dz(int i) { return (byte) (cells[i] >>> 8); }
        public BlockState state(int i) { return PALETTE[type(i)]; }

        private int type(int i) { return cells[i] & 255; }

        private Shape turned() throws IOException {
            int[] next = new int[size()];
            for (int i = 0; i < size(); i++) {
                int type = type(i);
                if (type < ROCK) type += 2 - 2 * (type % 3); // X,Y,Z -> Z,Y,X within each species
                next[i] = (-dz(i) << 24) | (dy(i) << 16) | ((dx(i) & 255) << 8) | type;
            }
            return new Shape(family, next);
        }
    }

    private static Shape[][][] load() {
        Family[] families = Family.values();
        Shape[][][] atlas = new Shape[families.length][][];
        try (var resource = Objects.requireNonNull(ObjectAtlas.class.getResourceAsStream(PATH), PATH);
             var in = new DataInputStream(new GZIPInputStream(resource))) {
            if (in.readInt() != 0x494f4131) throw new IOException("Expected IOA1");
            for (Family family : families) {
                if (in.readInt() != family.seed() || in.readUnsignedByte() != family.variants()) {
                    throw new IOException("Unexpected family header for " + family);
                }
                Shape[][] variants = new Shape[family.variants()][4];
                for (Shape[] turns : variants) {
                    int[] cells = new int[in.readUnsignedShort()];
                    for (int i = 0; i < cells.length; i++) cells[i] = in.readInt();
                    turns[0] = new Shape(family, cells);
                    for (int i = 1; i < 4; i++) turns[i] = turns[i - 1].turned();
                }
                atlas[family.ordinal()] = variants;
            }
            if (in.read() != -1) throw new IOException("Trailing IOA1 data");
            return atlas;
        } catch (IOException e) {
            throw new UncheckedIOException(PATH, e);
        }
    }

    private static BlockState[] palette() {
        BlockState[] states = new BlockState[LEAF + 4 * 6];
        int index = 0;
        for (Block wood : new Block[]{Blocks.OAK_WOOD, Blocks.DARK_OAK_WOOD}) {
            for (Direction.Axis axis : Direction.Axis.values()) {
                states[index++] = wood.defaultBlockState().setValue(RotatedPillarBlock.AXIS, axis);
            }
        }
        for (Block rock : new Block[]{Blocks.STONE, Blocks.ANDESITE, Blocks.COBBLESTONE, Blocks.MOSSY_COBBLESTONE,
                Blocks.COARSE_DIRT, Blocks.GRASS_BLOCK, Blocks.MOSS_BLOCK, Blocks.CALCITE, Blocks.DIORITE,
                Blocks.TUFF, Blocks.WHITE_TERRACOTTA}) {
            states[index++] = rock.defaultBlockState();
        }
        for (Block leaves : new Block[]{Blocks.OAK_LEAVES, Blocks.AZALEA_LEAVES, Blocks.JUNGLE_LEAVES, Blocks.CHERRY_LEAVES}) {
            BlockState state = leaves.defaultBlockState().setValue(LeavesBlock.PERSISTENT, false)
                    .setValue(LeavesBlock.WATERLOGGED, false);
            for (int distance = 1; distance <= 6; distance++) states[index++] = state.setValue(LeavesBlock.DISTANCE, distance);
        }
        return states;
    }
}
