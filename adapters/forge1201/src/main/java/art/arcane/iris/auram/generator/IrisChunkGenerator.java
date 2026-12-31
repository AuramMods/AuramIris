package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.ForgeGeneratedEntity;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.MapLike;
import com.mojang.serialization.RecordBuilder;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.LongBinaryOperator;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.util.random.WeightedRandomList;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings.SpawnerData;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;

/** Iris supplies terrain. Forge retains its biome provider, structure starts and decoration pipeline. */
public final class IrisChunkGenerator extends NoiseBasedChunkGenerator
        implements UnaryOperator<NoiseBasedChunkGenerator>, LongFunction<BiomeSource>, IntBinaryOperator, LongBinaryOperator,
        LongSupplier, Consumer<BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller>>, AutoCloseable {
    private static final Codec<String> DIMENSION = ExtraCodecs.validate(Codec.STRING, key ->
            key.equals("auram") ? DataResult.success(key) : DataResult.error(() -> "Unknown Iris dimension: " + key));

    private static final String OVERWORLD = "overworld";
    private static final String STUDIO = "studio-v2-";
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    record Selection(int habitatVersion, Optional<String> pack) {
        // DFU 6 optionalFieldOf swallows malformed fields. Only genuinely missing keys get defaults.
        private static final MapCodec<Selection> CODEC = new MapCodec<>() {
            @Override
            public <T> Stream<T> keys(DynamicOps<T> ops) {
                return Stream.of(ops.createString("habitat_version"), ops.createString("auram_pack"));
            }

            @Override
            public <T> DataResult<Selection> decode(DynamicOps<T> ops, MapLike<T> input) {
                T habitat = input.get("habitat_version");
                T key = input.get("auram_pack");
                // JsonOps also returns null for a present, explicitly null field.
                if (input.entries().anyMatch(entry ->
                        (habitat == null && entry.getFirst().equals(ops.createString("habitat_version")))
                        || (key == null && entry.getFirst().equals(ops.createString("auram_pack"))))) {
                    return DataResult.error(() -> "Null Iris pack or habitat version");
                }
                int version = habitat == null ? 0 : Codec.INT.parse(ops, habitat).result().orElse(-1);
                if (habitat != null && !ops.createInt(version).equals(habitat)) {
                    return DataResult.error(() -> "Expected an integer Iris habitat version");
                }
                return key == null ? DataResult.success(new Selection(version, Optional.empty()))
                        : Codec.STRING.parse(ops, key).map(value -> new Selection(version, Optional.of(value)));
            }

            @Override
            public <T> RecordBuilder<T> encode(Selection selection, DynamicOps<T> ops, RecordBuilder<T> result) {
                if (selection.habitatVersion != 0) {
                    result = result.add("habitat_version", ops.createInt(selection.habitatVersion));
                }
                return selection.pack.isEmpty() ? result : result.add("auram_pack", ops.createString(selection.pack.get()));
            }
        };

        Optional<String> studioFingerprint() {
            return pack.filter(key -> key.startsWith(STUDIO)).map(key -> key.substring(STUDIO.length()));
        }

        private DataResult<Selection> validate() {
            if (habitatVersion < 0 || habitatVersion > IrisBiomeSource.Habitats.LATEST_VERSION) {
                return DataResult.error(() -> "Unsupported Iris habitat version: " + habitatVersion);
            }
            if (pack.isPresent()) {
                if (!OVERWORLD.equals(pack.get())
                        && studioFingerprint().filter(FINGERPRINT.asMatchPredicate()).isEmpty()) {
                    return DataResult.error(() -> "Unknown Iris pack: " + pack.get());
                }
                if (habitatVersion != 0) {
                    return DataResult.error(() -> "Iris auram_pack and pilot habitats cannot be combined");
                }
            }
            return DataResult.success(this);
        }
    }

    // Persist the selection only. Start with the normal Overworld inputs when no datapack stem overrides them.
    public static final Codec<IrisChunkGenerator> IRIS_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            DIMENSION.fieldOf("dimension").forGetter(generator -> "auram"),
            ExtraCodecs.validate(Selection.CODEC, Selection::validate).forGetter((IrisChunkGenerator generator) -> generator.selection),
            RegistryOps.retrieveGetter(Registries.BIOME),
            RegistryOps.retrieveElement(MultiNoiseBiomeSourceParameterLists.OVERWORLD),
            RegistryOps.retrieveElement(NoiseGeneratorSettings.OVERWORLD)
    ).apply(instance, (key, selection, biomes, parameters, settings) ->
            new IrisChunkGenerator(MultiNoiseBiomeSource.createFromPreset(parameters), settings,
                    selection.habitatVersion() == 0 ? null
                            : IrisBiomeSource.Habitats.resolve(biomes, selection.habitatVersion()),
                    selection.pack().isPresent() ? IrisBiomeSource.PackBiomes.resolve(biomes) : null,
                    selection, new AtomicReference<>(), false)));

    private static final int VEIN_MIN_Y = -60;
    private static final int VEIN_MAX_Y = 50;

    // Only the selected Overworld is baked. Keep its decoded references separate from the runtime wrapper.
    private final IrisBiomeSource.Habitats habitats;
    private final IrisBiomeSource.PackBiomes packBiomes;
    private final Selection selection;
    private record StudioRequest(UUID owner, String fingerprint) {}
    // A creation screen can bake several copies. Together they authorize at most one import.
    private final transient AtomicReference<StudioRequest> request;
    private final boolean baked;
    private volatile boolean closed;
    private IrisBiomeSource runtimeSource;
    private volatile IrisSpawnTables spawnTables;
    private IrisOreProjection ores;
    private Function<Holder<Biome>, BiomeGenerationSettings> originalSettings;

    // Drain all terrain queries before releasing the engine and its caches.
    private final ReentrantReadWriteLock queries = new ReentrantReadWriteLock();
    private final IrisTerrain terrain = new IrisTerrain(queries.readLock());
    // Structure queries often inspect many columns in one chunk. A 4x4x4 grid holds about 17 KiB.
    private final Cache<ChunkPos, ColumnVeins> columnVeins = CacheBuilder.newBuilder().maximumSize(32).build();
    private volatile BiFunction<RandomState, ChunkPos, NoiseChunk.BlockStateFiller> veinFactory;

    private IrisChunkGenerator(BiomeSource source, Holder<NoiseGeneratorSettings> settings,
                               IrisBiomeSource.Habitats habitats, IrisBiomeSource.PackBiomes packBiomes,
                               Selection selection, AtomicReference<StudioRequest> request, boolean baked) {
        super(source, settings);
        this.habitats = habitats;
        this.packBiomes = packBiomes;
        this.selection = selection;
        this.request = request;
        this.baked = baked;
    }

    @Override
    protected Codec<? extends ChunkGenerator> codec() {
        return IRIS_CODEC;
    }

    // AuramTerrain calls this after dimension bake, before startup modifiers edit the live generator.
    @Override
    public IrisChunkGenerator apply(NoiseBasedChunkGenerator base) {
        return new IrisChunkGenerator(base.getBiomeSource(), base.generatorSettings(), habitats, packBiomes,
                selection, request, true);
    }

    public Optional<String> auramPack() {
        return selection.pack();
    }

    public IrisChunkGenerator withStudioExport(UUID owner, String fingerprint) {
        if (fingerprint == null || !FINGERPRINT.matcher(fingerprint).matches()) {
            throw new IllegalArgumentException("Expected a Studio v2 fingerprint");
        }
        return copy(STUDIO + fingerprint, new StudioRequest(Objects.requireNonNull(owner), fingerprint));
    }

    public IrisChunkGenerator withBundledOverworld() {
        return copy(OVERWORLD, null);
    }

    private IrisChunkGenerator copy(String key, StudioRequest choice) {
        if (!irisPackSelected() || closed) throw new IllegalStateException("Expected an open Iris Overworld preset");
        BiomeSource source = getBiomeSource();
        if (source instanceof IrisBiomeSource iris) source = iris.delegate();
        return new IrisChunkGenerator(source, generatorSettings(), null, packBiomes,
                new Selection(0, Optional.of(key)), new AtomicReference<>(choice), false);
    }

    public boolean hasStudioRequest(UUID owner) {
        StudioRequest choice = request.get();
        return choice != null && choice.owner().equals(owner)
                && selection.studioFingerprint().filter(choice.fingerprint()::equals).isPresent();
    }

    Optional<String> studioFingerprint() {
        return selection.studioFingerprint();
    }

    // Called only after Create has been confirmed and the new storage is locked. The live
    // Overworld must come from this exact choice, even if another screen selected the same G.
    String consumeStudioRequest(ChunkGenerator live, UUID privateOwner) {
        StudioRequest choice = request.getAndSet(null);
        if (choice == null || !choice.owner().equals(privateOwner)
                || !(live instanceof IrisChunkGenerator iris) || iris.request != request
                || !iris.selection.equals(selection)
                || selection.studioFingerprint().filter(choice.fingerprint()::equals).isEmpty()) {
            throw new IllegalStateException("Studio import requires the selecting owner and matching new world");
        }
        return choice.fingerprint();
    }

    public boolean irisPackSelected() {
        return packBiomes != null;
    }

    public int irisHabitatVersion() {
        return baked && !closed ? selection.habitatVersion() : 0;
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
        if (!baked || closed || (packBiomes == null && habitats == null)) return getBiomeSource();
        if (runtimeSource != null) return runtimeSource;
        if (irisPackSelected()) {
            runtimeSource = new IrisBiomeSource(getBiomeSource(), packBiomes, terrain::packBiome);
        } else {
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
        terrain.bind(level, selection);
        // Only the live Overworld reaches bind. Studio pins must match this exact physical roster
        // and derivative mapping before the gameplay engine opens.
        if (irisPackSelected()) spawnTables = packBiomes.spawnTables();
    }

    void currents(int chunkX, int chunkZ, AuramEngine.CurrentSink sink) {
        terrain.currents(chunkX, chunkZ, sink);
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
                spawnTables = null;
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

    /** AuramTerrain brackets its projection with this thread's provisional-read revision. */
    @Override
    public long getAsLong() {
        return ProvisionalSampling.revision();
    }

    /** Packed v1 column for AuramTerrain climate, at signed block coordinates. */
    @Override
    public long applyAsLong(long x, long z) {
        queries.readLock().lock();
        try {
            long sample = terrain.column(Math.toIntExact(x), Math.toIntExact(z));
            // AuramTerrain v1 accepts only fixed sea level and the pilot's optional wet-channel bit.
            // Keep authored lake elevations in the engine and base queries.
            return irisPackSelected() ? TerrainColumn.pack(TerrainColumn.groundY(sample), false) : sample;
        } finally {
            queries.readLock().unlock();
        }
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level, RandomState random) {
        queries.readLock().lock();
        try {
            if (irisPackSelected()) return terrain.baseHeight(x, z, type, level);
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
        queries.readLock().lock();
        try {
            // Authored snapshots include placed objects. Structure queries always need natural ground.
            if (irisPackSelected()) return terrain.baseColumn(x, z, level);
            int bottom = Math.max(getMinY(), level.getMinBuildHeight());
            int top = Math.min(getMinY() + getGenDepth(), level.getMaxBuildHeight());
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

    // The pilot starts with stone, source water and air before Iris carving and native veins.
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
    public WeightedRandomList<SpawnerData> getMobsAt(Holder<Biome> biome, StructureManager structures,
                                                       MobCategory category, BlockPos pos) {
        var resolved = super.getMobsAt(biome, structures, category, pos);
        var tables = spawnTables;
        // Use the holder supplied by the saved chunk. Sampling terrain again could pick a different winner.
        return tables == null ? resolved : tables.natural(biome, category, resolved);
    }

    @Override
    public void spawnOriginalMobs(WorldGenRegion region) {
        var tables = spawnTables;
        if (tables == null) {
            super.spawnOriginalMobs(region);
            return;
        }
        if (!IrisSpawnTables.initialEnabled(generatorSettings().value().disableMobGeneration(),
                region.getLevel().getGameRules())) return;

        ChunkPos center = region.getCenter();
        var visible = region.getBiome(center.getWorldPosition().atY(region.getMaxBuildHeight() - 1));
        var initial = tables.initial(visible);
        if (initial == visible) {
            super.spawnOriginalMobs(region);
            return;
        }
        NaturalSpawner.spawnMobsForChunkGeneration(region, initial, center,
                IrisSpawnTables.decorationRandom(region.getSeed(), center));
    }

    // Pack generation already includes its own layers and caves. Leave FEATURES and structures native.
    @Override
    public void buildSurface(WorldGenRegion region, StructureManager structures, RandomState random, ChunkAccess chunk) {
        if (!irisPackSelected()) super.buildSurface(region, structures, random, chunk);
    }

    @Override
    public void buildSurface(ChunkAccess chunk, WorldGenerationContext context, RandomState random,
                             StructureManager structures, BiomeManager biomes, Registry<Biome> registry, Blender blender) {
        if (!irisPackSelected()) super.buildSurface(chunk, context, random, structures, biomes, registry, blender);
    }

    @Override
    public void applyCarvers(WorldGenRegion region, long seed, RandomState random, BiomeManager biomes,
                             StructureManager structures, ChunkAccess chunk, GenerationStep.Carving step) {
        if (!irisPackSelected()) super.applyCarvers(region, seed, random, biomes, structures, chunk, step);
    }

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

    // 4024 places its deep stone before the vanilla iron vein pass. Preserve every other authored material.
    private boolean veinHost(BlockState state, BlockState defaultBlock, int y) {
        return state == defaultBlock || (irisPackSelected() && y < 0 && state == Blocks.DEEPSLATE.defaultBlockState());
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
        boolean canPlaceVeins = veins != null && Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(defaultBlock);

        for (int sectionY = (top - 1) >> 4; sectionY >= (bottom >> 4); sectionY--) {
            int base = sectionY << 4;
            LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sectionY));
            section.acquire();
            try {
                for (int y = Math.min(base + 16, top) - 1; y >= Math.max(base, bottom); y--) {
                    boolean veinLayer = canPlaceVeins && overlapsVeins(y, y + 1);
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState state = snapshot.block(x, y, z);
                            if (state.is(Blocks.AIR)) {
                                continue;
                            }
                            blockPos.set(pos.getMinBlockX() + x, y, pos.getMinBlockZ() + z);
                            if (veinLayer && veinHost(state, defaultBlock, y)) {
                                state = veinMaterial(veins, blockPos, state);
                            }
                            section.setBlockState(x, y & 15, z, state, false);
                            surface.update(x, y, z, state);
                            floor.update(x, y, z, state);
                            if (state.hasBlockEntity()) {
                                deferBlockEntity(chunk, blockPos, state);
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
    private void deferBlockEntity(ChunkAccess chunk, BlockPos pos, BlockState state) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", "DUMMY");
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        if (irisPackSelected()) ForgeGeneratedEntity.stamp(tag, pos, state);
        chunk.setBlockEntityNbt(tag);
    }

    @Override
    public void addDebugScreenInfo(List<String> lines, RandomState random, BlockPos pos) {
        lines.add(irisPackSelected() ? "Iris dimension: overworld" : "Iris dimension: auram");
    }
}
