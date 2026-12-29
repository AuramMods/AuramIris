package art.arcane.iris.auram.generator;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntBinaryOperator;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/** Iris supplies raw terrain. The native noise generator owns biomes, surface, carvers and decoration. */
public final class IrisChunkGenerator extends NoiseBasedChunkGenerator
        implements UnaryOperator<NoiseBasedChunkGenerator>, IntBinaryOperator,
        Consumer<BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller>>, AutoCloseable {
    private static final Codec<String> DIMENSION = ExtraCodecs.validate(Codec.STRING, key ->
            key.equals("auram") ? DataResult.success(key) : DataResult.error(() -> "Unknown Iris dimension: " + key));

    // Persist the selection only. Start with the normal Overworld inputs when no datapack stem overrides them.
    public static final Codec<IrisChunkGenerator> IRIS_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            DIMENSION.fieldOf("dimension").forGetter(generator -> "auram"),
            RegistryOps.retrieveElement(MultiNoiseBiomeSourceParameterLists.OVERWORLD),
            RegistryOps.retrieveElement(NoiseGeneratorSettings.OVERWORLD)
    ).apply(instance, (key, parameters, settings) ->
            new IrisChunkGenerator(MultiNoiseBiomeSource.createFromPreset(parameters), settings)));

    private final IrisTerrain terrain = new IrisTerrain();
    private volatile BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller> veinFactory;

    private IrisChunkGenerator(BiomeSource source, Holder<NoiseGeneratorSettings> settings) {
        super(source, settings);
    }

    @Override
    protected Codec<? extends ChunkGenerator> codec() {
        return IRIS_CODEC;
    }

    // AuramTerrain calls this after dimension bake, before startup modifiers edit the live generator.
    @Override
    public IrisChunkGenerator apply(NoiseBasedChunkGenerator base) {
        return new IrisChunkGenerator(base.getBiomeSource(), base.generatorSettings());
    }

    // The paired AuramTerrain bake hook installs this on the new live instance only.
    @Override
    public synchronized void accept(BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller> factory) {
        if (veinFactory != null) {
            throw new IllegalStateException("Iris ore vein factory already installed");
        }
        veinFactory = Objects.requireNonNull(factory);
    }

    void bind(ServerLevel level) {
        terrain.bind(level);
    }

    @Override
    public void close() {
        terrain.close();
    }

    /** Highest occupied solid block at exact block coordinates, for native preliminary surface queries. */
    @Override
    public int applyAsInt(int x, int z) {
        return terrain.groundY(x, z);
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level, RandomState random) {
        return firstFreeY(terrain.groundY(x, z), type, level);
    }

    // The Auram pack has continuous solid columns, then water through Y 62 (checked at engine open), then air.
    int firstFreeY(int groundY, Heightmap.Types type, LevelHeightAccessor level) {
        int highest = type.isOpaque().test(Blocks.WATER.defaultBlockState()) ? Math.max(groundY, 62) : groundY;
        int bottom = Math.max(getMinY(), level.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
        int firstFree = Math.min(highest + 1, top);
        return firstFree > bottom ? firstFree : level.getMinBuildHeight();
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
        return CompletableFuture.supplyAsync(() -> fill(chunk, random), executor);
    }

    // Inclusive iron and copper ranges from OreVeinifier.VeinType. The generation ceiling is exclusive.
    private static boolean overlapsVeins(int bottom, int top) {
        return bottom < top && ((bottom <= -8 && top > -60) || (bottom <= 50 && top > 0));
    }

    private ChunkAccess fill(ChunkAccess chunk, RandomState random) {
        ChunkPos pos = chunk.getPos();
        LevelHeightAccessor bounds = chunk.getHeightAccessorForGeneration();
        int bottom = Math.max(getMinY(), bounds.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), bounds.getMaxBuildHeight());
        NoiseGeneratorSettings settings = generatorSettings().value();
        BlockState defaultBlock = settings.defaultBlock();
        NoiseChunk.BlockStateFiller veins = null;
        if (settings.oreVeinsEnabled() && overlapsVeins(bottom, top)) {
            var factory = veinFactory;
            if (factory == null) {
                throw new IllegalStateException("Iris ore veins require the AuramTerrain generator bridge");
            }
            veins = Objects.requireNonNull(factory.apply(random, pos), "AuramTerrain returned no ore vein filler");
        }

        IrisTerrain.Snapshot snapshot = terrain.chunk(pos.x, pos.z);
        Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        Heightmap floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        FillPos blockPos = new FillPos();
        boolean veinHost = veins != null && Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(defaultBlock);

        for (int sectionY = (top - 1) >> 4; sectionY >= (bottom >> 4); sectionY--) {
            int base = sectionY << 4;
            LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sectionY));
            section.acquire();
            try {
                for (int y = Math.min(base + 16, top) - 1; y >= Math.max(base, bottom); y--) {
                    boolean veinLayer = veinHost && overlapsVeins(y, y + 1);
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState state = snapshot.block(x, y, z);
                            if (state.is(Blocks.AIR)) {
                                continue;
                            }
                            blockPos.set(pos.getMinBlockX() + x, y, pos.getMinBlockZ() + z);
                            if (veinLayer && state == defaultBlock) {
                                BlockState replacement = veins.calculate(blockPos);
                                if (replacement != null) {
                                    state = replacement;
                                }
                            }
                            section.setBlockState(x, y & 15, z, state, false);
                            surface.update(x, y, z, state);
                            floor.update(x, y, z, state);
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

    // Shared only within one fill. The vein rule and block callbacks use the same absolute coordinates.
    private static final class FillPos extends BlockPos.MutableBlockPos implements DensityFunction.FunctionContext {
        @Override public int blockX() { return getX(); }
        @Override public int blockY() { return getY(); }
        @Override public int blockZ() { return getZ(); }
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
    public void addDebugScreenInfo(List<String> lines, RandomState random, BlockPos pos) {
        lines.add("Iris dimension: auram");
    }
}
