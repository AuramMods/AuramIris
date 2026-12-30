package art.arcane.iris.auram.objects;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** Per feature call. All chunk reads use the existing WorldGenRegion cache only. */
final class ObjectRegion implements ObjectFit.Site {
    private final WorldGenRegion region;
    private final ResourceKey<Biome> biome;
    private final BlockState sapling;
    private final Set<BlockPos> blockEntities = new HashSet<>();

    ObjectRegion(WorldGenRegion region, ResourceKey<Biome> biome) {
        this.region = region;
        this.biome = biome;
        this.sapling = saplingFor(biome).defaultBlockState();
    }

    // Follow the atlas timber, including spruce larches with tinted jungle foliage.
    static Block saplingFor(ResourceKey<Biome> biome) {
        if (biome.equals(Habitat.UMBRELLA_SAVANNA.biome())) return Blocks.ACACIA_SAPLING;
        if (biome.equals(Habitat.CAMBIAN_DRIFT.biome())) return Blocks.DARK_OAK_SAPLING;
        if (biome.equals(Habitat.SKYREACH_PINES.biome()) || biome.equals(Habitat.AUTUMN_TUNDRA.biome())) {
            return Blocks.SPRUCE_SAPLING;
        }
        return Blocks.OAK_SAPLING;
    }

    @Override
    public boolean available(int cx, int cz) {
        ChunkAccess chunk = region.getChunk(cx, cz, ChunkStatus.CARVERS, false);
        if (chunk == null) return false;
        // Includes pending DUMMY records without materializing a partially generated block entity.
        blockEntities.addAll(chunk.getBlockEntitiesPos());
        return true;
    }

    @Override
    public int firstAir(int x, int z) {
        return region.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
    }

    @Override
    public boolean permitted(BlockPos pos) {
        return !region.isOutsideBuildHeight(pos) && region.getWorldBorder().isWithinBounds(pos)
                && region.ensureCanWrite(pos) && !blockEntities.contains(pos) && region.getBiome(pos).is(biome);
    }

    @Override
    public BlockState state(BlockPos pos) {
        return region.getBlockState(pos);
    }

    @Override
    public boolean sturdy(BlockPos ground, BlockState state, boolean tree) {
        return state.isFaceSturdy(region, ground, Direction.UP)
                && (!tree || sapling.canSurvive(region, ground.above()));
    }

    @Override
    public boolean clearOfStructures(BoundingBox box) {
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                ChunkAccess chunk = region.getChunk(cx, cz, ChunkStatus.CARVERS, false);
                if (chunk == null) return false;
                for (var refs : chunk.getAllReferences().entrySet()) {
                    for (long key : refs.getValue()) {
                        // A neighbor may refer to a start outside this region. Never request it.
                        ChunkAccess owner = region.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key),
                                ChunkStatus.STRUCTURE_STARTS, false);
                        if (owner == null) return false;
                        StructureStart start = owner.getStartForStructure(refs.getKey());
                        if (start == null || !start.isValid() || start.getBoundingBox().intersects(box)) return false;
                    }
                }
            }
        }
        return true;
    }

    @Override
    public boolean write(BlockPos pos, BlockState state) {
        return region.setBlock(pos, state, Block.UPDATE_ALL | Block.UPDATE_KNOWN_SHAPE);
    }
}
