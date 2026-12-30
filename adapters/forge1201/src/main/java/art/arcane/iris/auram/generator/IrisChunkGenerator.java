package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.engine.TerrainColumn;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.LongBinaryOperator;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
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
        implements UnaryOperator<NoiseBasedChunkGenerator>, LongFunction<BiomeSource>, IntBinaryOperator, LongBinaryOperator,
        Consumer<BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller>>, AutoCloseable {
    private static final Codec<String> DIMENSION = ExtraCodecs.validate(Codec.STRING, key ->
            key.equals("auram") ? DataResult.success(key) : DataResult.error(() -> "Unknown Iris dimension: " + key));

    // Persist the selection only. Start with the normal Overworld inputs when no datapack stem overrides them.
    public static final Codec<IrisChunkGenerator> IRIS_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            DIMENSION.fieldOf("dimension").forGetter(generator -> "auram"),
            Codec.INT.optionalFieldOf("habitat_version", 0)
                    .flatXmap(version -> version >= 0 && version <= IrisBiomeSource.Habitats.LATEST_VERSION
                            ? DataResult.success(version)
                            : DataResult.error(() -> "Unsupported Iris habitat version: " + version), DataResult::success)
                    .forGetter(IrisChunkGenerator::selectedHabitatVersion),
            RegistryOps.retrieveGetter(Registries.BIOME),
            RegistryOps.retrieveElement(MultiNoiseBiomeSourceParameterLists.OVERWORLD),
            RegistryOps.retrieveElement(NoiseGeneratorSettings.OVERWORLD)
    ).apply(instance, (key, version, biomes, parameters, settings) ->
            new IrisChunkGenerator(MultiNoiseBiomeSource.createFromPreset(parameters), settings,
                    version == 0 ? null : IrisBiomeSource.Habitats.resolve(biomes, version), false)));

    private static final int VEIN_MIN_Y = -60;
    private static final int VEIN_MAX_Y = 50;

    // Only the selected Overworld is baked. Keep its decoded references separate from the runtime wrapper.
    private final IrisBiomeSource.Habitats habitats;
    private final boolean baked;
    private volatile boolean closed;
    private IrisBiomeSource runtimeSource;
    private IrisOreProjection ores;
    private Function<Holder<Biome>, BiomeGenerationSettings> originalSettings;

    // Drain all terrain queries before releasing the engine and its caches.
    private final ReentrantReadWriteLock queries = new ReentrantReadWriteLock();
    private final IrisTerrain terrain = new IrisTerrain(queries.readLock());
    // Structure queries often inspect many columns in one chunk. A 4x4x4 grid holds about 17 KiB.
    private final Cache<ChunkPos, ColumnVeins> columnVeins = CacheBuilder.newBuilder().maximumSize(32).build();
    private volatile BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller> veinFactory;

    private IrisChunkGenerator(BiomeSource source, Holder<NoiseGeneratorSettings> settings,
                               IrisBiomeSource.Habitats habitats, boolean baked) {
        super(source, settings);
        this.habitats = habitats;
        this.baked = baked;
    }

    @Override
    protected Codec<? extends ChunkGenerator> codec() {
        return IRIS_CODEC;
    }

    // AuramTerrain calls this after dimension bake, before startup modifiers edit the live generator.
    @Override
    public IrisChunkGenerator apply(NoiseBasedChunkGenerator base) {
        return new IrisChunkGenerator(base.getBiomeSource(), base.generatorSettings(), habitats, true);
    }

    // Preserve the selected roster when encoding a preset, even before the Overworld is baked.
    private int selectedHabitatVersion() {
        return habitats == null ? 0 : habitats.version();
    }

    public int irisHabitatVersion() {
        return baked && !closed ? selectedHabitatVersion() : 0;
    }

    public boolean irisHabitatsEnabled() {
        return irisHabitatVersion() != 0;
    }

    synchronized void prepareOres(RegistryAccess registries) {
        if (irisHabitatVersion() == 2 && runtimeSource == null) ores = IrisOreProjection.from(registries);
    }

    // AuramTerrain installs this result at createState, after startup modifiers replace the source.
    // The sampler uses the bound world's engine seed once LevelEvent.Load has run.
    @Override
    public synchronized BiomeSource apply(long seed) {
        if (!irisHabitatsEnabled()) {
            return getBiomeSource();
        }
        if (runtimeSource == null) {
            if (ores != null) {
                // Decoration reads this field directly. BiomeFilter and Terrain's sorter read it via the getter.
                originalSettings = generationSettingsGetter;
                generationSettingsGetter = ores.wrap(getBiomeSource().possibleBiomes(), habitats, originalSettings);
                ores = null;
            }
            runtimeSource = new IrisBiomeSource(getBiomeSource(), habitats, terrain::habitat);
        }
        return runtimeSource;
    }

    public Optional<CampPlanner.Plan> planCamp(int x, int z, long layoutSeed, CampPlanner.Habitat habitat) {
        return irisHabitatsEnabled() ? terrain.planCamp(x, z, layoutSeed, this, habitat) : Optional.empty();
    }

    public Optional<CampPlanner.Plan> planRelic(RelicPlanner.Kind kind, int x, int z, long layoutSeed,
                                                CampPlanner.Habitat habitat) {
        if (irisHabitatVersion() != 2) return Optional.empty();
        return terrain.planRelic(kind, x, z, layoutSeed, this, habitat);
    }

    // The paired AuramTerrain bake hook installs this on the new live instance only.
    @Override
    public synchronized void accept(BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller> factory) {
        if (veinFactory != null) {
            throw new IllegalStateException("Iris ore vein factory already installed");
        }
        veinFactory = Objects.requireNonNull(factory);
    }

    synchronized void bind(ServerLevel level) {
        if (closed) {
            throw new IllegalStateException("Iris generator is closed");
        }
        terrain.bind(level);
    }

    public String dimensionLabel() {
        queries.readLock().lock();
        try {
            return terrain.dimensionLabel();
        } finally {
            queries.readLock().unlock();
        }
    }

    public AuramEngine.Inspection inspect(int x, int z) {
        queries.readLock().lock();
        try {
            return terrain.inspect(x, z);
        } finally {
            queries.readLock().unlock();
        }
    }

    @Override
    public void close() {
        queries.writeLock().lock();
        try {
            synchronized (this) {
                closed = true;
                ores = null;
                if (originalSettings != null) {
                    generationSettingsGetter = originalSettings;
                    originalSettings = null;
                }
                if (runtimeSource != null) {
                    runtimeSource.close();
                    runtimeSource = null;
                }
            }
            columnVeins.invalidateAll();
            terrain.close();
        } finally {
            queries.writeLock().unlock();
        }
    }

    /** Highest occupied solid block at exact block coordinates, for native preliminary surface queries. */
    @Override
    public int applyAsInt(int x, int z) {
        queries.readLock().lock();
        try {
            return TerrainColumn.groundY(terrain.column(x, z));
        } finally {
            queries.readLock().unlock();
        }
    }

    /** Packed v1 column for AuramTerrain climate, at signed block coordinates. */
    @Override
    public long applyAsLong(long x, long z) {
        queries.readLock().lock();
        try {
            return terrain.column(Math.toIntExact(x), Math.toIntExact(z));
        } finally {
            queries.readLock().unlock();
        }
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level, RandomState random) {
        queries.readLock().lock();
        try {
            long sample = terrain.column(x, z);
            int firstFree = firstFreeY(sample, type, level);
            int y = firstFree - 1;
            // Only a clipped ceiling below the sealed roof can expose an opening.
            if (firstFree == level.getMinBuildHeight() || y >= TerrainColumn.groundY(sample)) {
                return firstFree;
            }

            int bottom = Math.max(getMinY(), level.getMinBuildHeight());
            // Native veins replace solid stone with other solids, so only the openings matter here.
            NoiseColumn clipped = beforeVeins(x, z, level, bottom, firstFree);
            for (; y >= bottom; y--) {
                if (type.isOpaque().test(clipped.getBlock(y))) {
                    return y + 1;
                }
            }
            return level.getMinBuildHeight();
        } finally {
            queries.readLock().unlock();
        }
    }

    int firstFreeY(long column, Heightmap.Types type, LevelHeightAccessor level) {
        int highest = type.isOpaque().test(Blocks.WATER.defaultBlockState())
                ? TerrainColumn.topY(column) : TerrainColumn.groundY(column);
        int bottom = Math.max(getMinY(), level.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
        int firstFree = Math.min(highest + 1, top);
        return firstFree > bottom ? firstFree : level.getMinBuildHeight();
    }

    @Override
    public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor level, RandomState random) {
        int bottom = Math.max(getMinY(), level.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
        queries.readLock().lock();
        try {
            NoiseColumn result = beforeVeins(x, z, level, bottom, top);
            applyColumnVeins(result, x, z, bottom, top, random);
            return result;
        } finally {
            queries.readLock().unlock();
        }
    }

    // Always return a fresh mutable column. Neither cached representation includes native veins.
    private NoiseColumn beforeVeins(int x, int z, LevelHeightAccessor level, int bottom, int top) {
        var snapshot = terrain.cachedChunk(x >> 4, z >> 4);
        if (snapshot != null) {
            int min = level.getMinBuildHeight();
            BlockState[] states = new BlockState[level.getHeight()];
            Arrays.fill(states, Blocks.AIR.defaultBlockState());
            for (int y = bottom; y < top; y++) {
                states[y - min] = snapshot.block(x & 15, y, z & 15);
            }
            return new NoiseColumn(min, states);
        }

        long sample = terrain.column(x, z);
        NoiseColumn result = rawColumn(sample, level, bottom, top);
        // The saved pack can combine floor-relative noise with shapes at absolute world heights.
        int stoneEnd = Math.min(top, TerrainColumn.groundY(sample) + 1);
        if (bottom < stoneEnd) {
            var mask = terrain.caveMask(x >> 4, z >> 4);
            for (int y = bottom; y < stoneEnd; y++) {
                if (mask.contains(x & 15, y, z & 15)) {
                    result.setBlock(y, Blocks.CAVE_AIR.defaultBlockState());
                }
            }
        }
        return result;
    }

    // The bundled pack starts with stone, source water and air before Iris carving and native veins.
    static NoiseColumn rawColumn(long sample, LevelHeightAccessor level, int bottom, int top) {
        int min = level.getMinBuildHeight();
        BlockState[] column = new BlockState[level.getHeight()];
        Arrays.fill(column, Blocks.AIR.defaultBlockState());
        int stoneEnd = Math.min(top, TerrainColumn.groundY(sample) + 1);
        int waterEnd = Math.min(top, TerrainColumn.waterY(sample) + 1);
        if (stoneEnd > bottom) {
            Arrays.fill(column, bottom - min, stoneEnd - min, Blocks.STONE.defaultBlockState());
        }
        int waterStart = Math.max(bottom, stoneEnd);
        if (waterEnd > waterStart) {
            Arrays.fill(column, waterStart - min, waterEnd - min, Blocks.WATER.defaultBlockState());
        }
        return new NoiseColumn(min, column);
    }

    void applyColumnVeins(NoiseColumn column, int x, int z, int bottom, int top, RandomState random) {
        NoiseGeneratorSettings settings = generatorSettings().value();
        BlockState host = settings.defaultBlock();
        if (!settings.oreVeinsEnabled() || !overlapsVeins(bottom, top)
                || !Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(host)) {
            return;
        }

        ChunkPos pos = new ChunkPos(x >> 4, z >> 4);
        // Startup modifiers can replace the settings holder. Never share grids across settings or seeds.
        ColumnVeins entry = columnVeins.asMap().compute(pos, (key, prior) ->
                prior != null && prior.random == random && prior.settings == settings
                        ? prior : new ColumnVeins(random, settings, createVeins(random, key)));
        // BlockStateFiller has no concurrency contract. Fills use their own independent sampler.
        synchronized (entry) {
            FillPos point = new FillPos();
            for (int y = Math.max(bottom, VEIN_MIN_Y); y < Math.min(top, VEIN_MAX_Y + 1); y++) {
                if (overlapsVeins(y, y + 1) && column.getBlock(y) == host) {
                    point.set(x, y, z);
                    column.setBlock(y, veinMaterial(entry.filler, point, host));
                }
            }
        }
    }

    private record ColumnVeins(RandomState random, NoiseGeneratorSettings settings, NoiseChunk.BlockStateFiller filler) {}

    @Override
    public CompletableFuture<ChunkAccess> fillFromNoise(Executor executor, Blender blender, RandomState random,
                                                         StructureManager structures, ChunkAccess chunk) {
        return CompletableFuture.supplyAsync(() -> fill(chunk, random), executor);
    }

    // Inclusive iron and copper ranges from OreVeinifier.VeinType. The generation ceiling is exclusive.
    private static boolean overlapsVeins(int bottom, int top) {
        return bottom < top && ((bottom <= -8 && top > VEIN_MIN_Y) || (bottom <= VEIN_MAX_Y && top > 0));
    }

    private NoiseChunk.BlockStateFiller createVeins(RandomState random, ChunkPos pos) {
        var factory = veinFactory;
        if (factory == null) {
            throw new IllegalStateException("Iris ore veins require the AuramTerrain generator bridge");
        }
        return Objects.requireNonNull(factory.apply(random, pos), "AuramTerrain returned no ore vein filler");
    }

    private static BlockState veinMaterial(NoiseChunk.BlockStateFiller veins, FillPos point, BlockState host) {
        BlockState replacement = veins.calculate(point);
        return replacement != null ? replacement : host;
    }

    private ChunkAccess fill(ChunkAccess chunk, RandomState random) {
        ChunkPos pos = chunk.getPos();
        LevelHeightAccessor bounds = chunk.getHeightAccessorForGeneration();
        int bottom = Math.max(getMinY(), bounds.getMinBuildHeight());
        int top = Math.min(getMinY() + getGenDepth(), bounds.getMaxBuildHeight());
        NoiseGeneratorSettings settings = generatorSettings().value();
        BlockState defaultBlock = settings.defaultBlock();
        NoiseChunk.BlockStateFiller veins = settings.oreVeinsEnabled() && overlapsVeins(bottom, top)
                ? createVeins(random, pos) : null;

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
                                state = veinMaterial(veins, blockPos, state);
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

    // One mutable position per column or fill, never retained in the cache.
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
