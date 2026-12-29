package art.arcane.iris.auram.generator;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.blending.Blender;

/** Iris owns the terrain. Minecraft owns structure starts, references, biomes and FEATURES. */
public final class IrisChunkGenerator extends ChunkGenerator implements AutoCloseable {
    private static final Codec<BiomeSource> PLAINS = ExtraCodecs.validate(BiomeSource.CODEC, source ->
            source instanceof FixedBiomeSource fixed && fixed.getNoiseBiome(0, 0, 0).is(Biomes.PLAINS)
                    ? DataResult.success(source)
                    : DataResult.error(() -> "Auram requires a fixed minecraft:plains biome source"));
    private static final Codec<String> DIMENSION = ExtraCodecs.validate(Codec.STRING, key ->
            key.equals("auram") ? DataResult.success(key) : DataResult.error(() -> "Unknown Iris dimension: " + key));

    public static final Codec<IrisChunkGenerator> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            PLAINS.fieldOf("biome_source").forGetter(IrisChunkGenerator::getBiomeSource),
            DIMENSION.fieldOf("dimension").forGetter(generator -> "auram"),
            RegistryOps.retrieveElement(BuiltinDimensionTypes.OVERWORLD)
    ).apply(instance, (source, key, type) -> new IrisChunkGenerator(source, type)));

    // Tectonic may adjust the canonical type after preset decoding, before level load.
    private final Holder<DimensionType> overworld;
    private final IrisTerrain terrain = new IrisTerrain();

    private IrisChunkGenerator(BiomeSource source, Holder<DimensionType> overworld) {
        super(source);
        this.overworld = overworld;
    }

    @Override
    protected Codec<? extends ChunkGenerator> codec() {
        return CODEC;
    }

    void bind(ServerLevel level) {
        terrain.bind(level);
    }

    @Override
    public void close() {
        terrain.close();
    }

    @Override
    public int getMinY() {
        return overworld.value().minY();
    }

    @Override
    public int getGenDepth() {
        return overworld.value().height();
    }

    @Override
    public int getSeaLevel() {
        return 63;
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level, RandomState random) {
        IrisTerrain.Snapshot snapshot = terrain.chunk(x >> 4, z >> 4);
        int bottom = Math.max(getMinY(), level.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
        Predicate<BlockState> opaque = type.isOpaque();
        for (int y = top - 1; y >= bottom; y--) {
            if (opaque.test(snapshot.block(x & 15, y, z & 15))) {
                return y + 1;
            }
        }
        return level.getMinBuildHeight();
    }

    @Override
    public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor level, RandomState random) {
        IrisTerrain.Snapshot snapshot = terrain.chunk(x >> 4, z >> 4);
        int min = level.getMinBuildHeight();
        int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
        // NoiseColumn is mutable. Give each caller its own array.
        BlockState[] column = new BlockState[level.getHeight()];
        Arrays.fill(column, Blocks.AIR.defaultBlockState());
        for (int y = Math.max(getMinY(), min); y < top; y++) {
            column[y - min] = snapshot.block(x & 15, y, z & 15);
        }
        return new NoiseColumn(min, column);
    }

    @Override
    public CompletableFuture<ChunkAccess> fillFromNoise(Executor executor, Blender blender, RandomState random,
                                                         StructureManager structures, ChunkAccess chunk) {
        return CompletableFuture.supplyAsync(() -> fill(chunk), executor);
    }

    private ChunkAccess fill(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        IrisTerrain.Snapshot snapshot = terrain.chunk(pos.x, pos.z);
        LevelHeightAccessor bounds = chunk.getHeightAccessorForGeneration();
        int bottom = Math.max(getMinY(), bounds.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), bounds.getMaxBuildHeight());
        Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        Heightmap floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

        for (int sectionY = (top - 1) >> 4; sectionY >= (bottom >> 4); sectionY--) {
            int base = sectionY << 4;
            LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sectionY));
            section.acquire();
            try {
                for (int y = Math.min(base + 16, top) - 1; y >= Math.max(base, bottom); y--) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState state = snapshot.block(x, y, z);
                            if (state.is(Blocks.AIR)) {
                                continue;
                            }
                            section.setBlockState(x, y & 15, z, state, false);
                            surface.update(x, y, z, state);
                            floor.update(x, y, z, state);
                            blockPos.set(pos.getMinBlockX() + x, y, pos.getMinBlockZ() + z);
                            if (state.hasBlockEntity()) {
                                deferBlockEntity(chunk, blockPos);
                            }
                            if (state.hasPostProcess(chunk, blockPos)) {
                                chunk.markPosForPostprocessing(blockPos);
                            }
                        }
                    }
                }
            } finally {
                section.release();
            }
        }
        return chunk;
    }

    // Match WorldGenRegion.setBlock for protochunks. Instantiate at promotion to a level chunk.
    private static void deferBlockEntity(ChunkAccess chunk, BlockPos pos) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", "DUMMY");
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        chunk.setBlockEntityNbt(tag);
    }

    @Override
    public void buildSurface(WorldGenRegion region, StructureManager structures, RandomState random, ChunkAccess chunk) {
        // Iris already supplied the surface during NOISE.
    }

    @Override
    public void applyCarvers(WorldGenRegion region, long seed, RandomState random, BiomeManager biomes,
                             StructureManager structures, ChunkAccess chunk, GenerationStep.Carving step) {
        // Iris already carved the terrain during NOISE.
    }

    @Override
    public void spawnOriginalMobs(WorldGenRegion region) {
        ChunkPos center = region.getCenter();
        WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(region.getSeed()));
        random.setDecorationSeed(region.getSeed(), center.getMinBlockX(), center.getMinBlockZ());
        NaturalSpawner.spawnMobsForChunkGeneration(region,
                region.getBiome(center.getWorldPosition().atY(region.getMaxBuildHeight() - 1)), center, random);
    }

    @Override
    public void addDebugScreenInfo(List<String> lines, RandomState random, BlockPos pos) {
        lines.add("Iris dimension: auram");
    }
}
