package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.context.GenerationStoppedException;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.mantle.AuramCaveMask;
import art.arcane.iris.generation.runtime.EngineMode;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.GenerationSessionException;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.terrain.InferredType;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.structure.placement.StructureReachability;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.hunk.Hunk;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;

/** A single engine target, with its own generation buffers and lifecycle. */
public final class AuramEngine implements AutoCloseable {
    /** Height is a span. Water top is the inclusive world Y, as authored in the dimension JSON. */
    public record Pack(Path directory, String dimensionKey, long seed,
                       int minY, int height, int logicalHeight, int waterTop) {
        public Pack {
            directory = directory.toAbsolutePath().normalize();
            Path key = Path.of(dimensionKey);
            if (dimensionKey.isBlank() || key.isAbsolute() || !key.normalize().equals(key) || key.startsWith("..")) {
                throw new IllegalArgumentException("Invalid Iris dimension key: " + dimensionKey);
            }
        }

        private Path storageRoot(Path storage) {
            Path root = storage.toAbsolutePath().normalize();
            if (root.startsWith(directory)) {
                throw new IllegalArgumentException("Iris storage must be outside the input pack " + directory);
            }
            return root;
        }

        private IrisData snapshot(Optional<String> expectedFingerprint) {
            try {
                // Both the live runtime and preview can resolve files lazily. Keep their input fixed
                // and keep runtime-generated indexes away from the caller's source directory.
                // A pinned world must verify the copied bytes against the saved key, even if
                // the source changed after startup validation or the repository check at bind.
                String hash = expectedFingerprint.isPresent() ? expectedFingerprint.get()
                        : GenerationPackFingerprint.compute(directory, GenerationPackFingerprint.CURRENT_VERSION);
                return IrisData.openStudioCopy(directory, hash);
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot snapshot Iris pack " + directory, failure);
            }
        }

        private IrisDimension load(IrisData data) {
            IrisDimension dimension = data.getDimensionLoader().load(dimensionKey);
            if (dimension == null) {
                throw new IllegalStateException("Cannot load Iris dimension " + dimensionKey + " from " + directory);
            }
            int waterY = dimension.getFluidHeight() + dimension.getMinHeight();
            int maxY = Math.addExact(minY, height);
            if (dimension.getMinHeight() != minY || dimension.getMaxHeight() != maxY
                    || dimension.getLogicalHeight() != logicalHeight || waterY != waterTop) {
                throw new IllegalStateException("Saved Iris pack " + directory + " spans [" + dimension.getMinHeight()
                        + ", " + dimension.getMaxHeight() + "), logical height " + dimension.getLogicalHeight()
                        + ", water Y " + waterY + ". Live Overworld requires [" + minY + ", " + maxY
                        + "), logical height " + logicalHeight + ", water Y " + waterTop);
            }
            return dimension;
        }
    }

    private enum Source { PILOT, PACK, PREVIEW }

    private final EnginePlatformLease binding;
    private final IrisEngine engine;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final Path previewRoot;
    private final boolean pilot;
    private final int minY;
    private final int height;
    private final RiverField rivers;
    private final NaturalColumns naturalColumns;
    private CampPlanner camps;
    private RelicPlanner relics;
    private boolean closed;

    private AuramEngine(EnginePlatformLease binding, IrisEngine engine, Pack pack, Source source, Path previewRoot) {
        this.binding = binding;
        this.engine = engine;
        this.previewRoot = previewRoot;
        this.pilot = source == Source.PILOT;
        this.naturalColumns = pilot ? null : new NaturalColumns(engine);
        this.minY = pack.minY();
        this.height = pack.height();
        this.rivers = pilot && engine.getDimension().getVersion() >= 2
                ? new RiverField(pack.seed(), this::naturalGroundY, this::seaIntent) : null;
    }

    public static AuramEngine open(Path worldDirectory, long seed, int minY, int height) {
        return open(worldDirectory, seed, minY, height, height);
    }

    public static AuramEngine open(Path worldDirectory, long seed, int minY, int height, int logicalHeight) {
        var server = ForgePlatform.server();
        return listen(open(worldDirectory, seed, minY, height, logicalHeight,
                server.registryAccess(), server.getRunningThread()));
    }

    static AuramEngine open(Path worldDirectory, long seed, int minY, int height, int logicalHeight,
                            RegistryAccess access, Thread serverThread) {
        return create(worldDirectory, Source.PILOT, platform -> {
            Path pack = PilotPack.install(platform.packsFolder().toPath(), minY, height, logicalHeight);
            return new Pack(pack, "auram", seed, minY, height, logicalHeight, TerrainColumn.WATER_TOP);
        }, null, access, serverThread, Optional.empty());
    }

    /** Use the supplied native world for live callbacks. A headless runtime can omit it. */
    public static AuramEngine openPack(Path storage, Pack pack, NativeWorld world) {
        return openPack(storage, pack, world, Optional.empty());
    }

    public static AuramEngine openPack(Path storage, Pack pack, NativeWorld world, Optional<String> expectedFingerprint) {
        var server = ForgePlatform.server();
        if (!server.isSameThread()) {
            throw new IllegalStateException("Open a live Iris pack on the server thread");
        }
        return listen(openPack(storage, pack, world, server.registryAccess(), server.getRunningThread(),
                expectedFingerprint));
    }

    /** Explicit registry overloads also run offline and never install a Forge event listener. */
    public static AuramEngine openPack(Path storage, Pack pack, NativeWorld world,
                                       RegistryAccess access, Thread serverThread) {
        return openPack(storage, pack, world, access, serverThread, Optional.empty());
    }

    static AuramEngine openPack(Path storage, Pack pack, NativeWorld world, RegistryAccess access,
                                Thread serverThread, Optional<String> expectedFingerprint) {
        if (world instanceof ForgeNativeWorld && Thread.currentThread() != serverThread) {
            throw new IllegalStateException("Open a live Iris pack on the server thread");
        }
        return create(pack.storageRoot(storage), Source.PACK, platform -> pack, world, access, serverThread,
                expectedFingerprint);
    }

    public static AuramEngine openPreview(Path storage, Pack pack) {
        var server = ForgePlatform.server();
        return openPreview(storage, pack, server.registryAccess(), server.getRunningThread());
    }

    public static AuramEngine openPreview(Path storage, Pack pack, RegistryAccess access, Thread serverThread) {
        return create(pack.storageRoot(storage), Source.PREVIEW, platform -> pack, null, access, serverThread,
                Optional.empty());
    }

    private static AuramEngine listen(AuramEngine opened) {
        try {
            opened.binding.platform().listen(opened.engine);
            return opened;
        } catch (RuntimeException | Error failure) {
            try {
                opened.close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static AuramEngine create(Path storage, Source source, Function<ForgePlatform, Pack> selection,
                                      NativeWorld live, RegistryAccess access, Thread serverThread,
                                      Optional<String> expectedFingerprint) {
        Path root = storage.toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot create Iris storage " + root, failure);
        }
        boolean preview = source == Source.PREVIEW;
        EnginePlatformLease binding = EnginePlatformLease.acquire(root, access, serverThread, preview);
        Path temporary = null;
        IrisData data = null;
        IrisEngine engine = null;
        try {
            Pack pack = selection.apply(binding.platform());
            if (preview) {
                temporary = EnginePlatformLease.temporaryDirectory(root);
                root = temporary;
            }
            data = source == Source.PILOT ? IrisData.openRuntime(pack.directory().toFile())
                    : pack.snapshot(expectedFingerprint);
            if (source == Source.PACK) ForgeIrisLoot.install(data);
            IrisDimension dimension = pack.load(data);
            // Validate the actual private copy, before an unusable engine can replace the active preview.
            if (preview) PreviewBiomes.requireBound(data, dimension, binding.platform().registries());
            String identity = preview ? "iris:" + root.getFileName()
                    : live == null ? "minecraft:overworld" : live.name();
            IrisWorld world = IrisWorld.builder()
                    .platformIdentity(identity).name(identity.replace(':', '_')).platformWorld(live)
                    .worldFolder(root.toFile()).seed(pack.seed()).minHeight(pack.minY())
                    .maxHeight(dimension.getMaxHeight()).build();
            // The core derives mantle-hydrology and iris/engine-data from this engine's own world folder.
            engine = new IrisEngine(new EngineTarget(world, dimension, data), preview
                    ? IrisEngine.InitializationMode.PREVIEW : IrisEngine.InitializationMode.RUNTIME);
            if (world.getRawWorldSeed() != pack.seed()) {
                throw new IllegalStateException("Saved Iris seed differs from the Minecraft seed in " + root);
            }
            if (source == Source.PACK && live instanceof ForgeNativeWorld) {
                // The registry bridge can see the final structure sets only on the live level's owner.
                // Fill the core's per-engine cache here, before a worker can observe an empty set.
                if (!(live.nativeHandle() instanceof ServerLevel)) {
                    throw new IllegalStateException("Cannot prime Iris structures without the active Forge level");
                }
                StructureReachability.reachableKeys(engine);
            }
            return new AuramEngine(binding, engine, pack, source, temporary);
        } catch (RuntimeException | Error failure) {
            try {
                if (engine != null) {
                    engine.close();
                } else if (data != null && !data.isClosed()) {
                    data.close();
                }
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            try (binding) {
                EnginePlatformLease.removeTemporary(temporary);
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // RiverField callbacks run under the caller's lifecycle read lock and sparse scope.
    // Neither callback may consult the shaped column.
    private int naturalGroundY(int x, int z) {
        return worldY(engine.getComplex().naturalTrueHeight(x, z));
    }

    private int worldY(int local) {
        return minY + Math.max(0, Math.min(height - 1, local));
    }

    private boolean seaIntent(int x, int z) {
        return engine.getComplex().getBridgeStream().get(x, z) == InferredType.SEA;
    }

    public record Inspection(String region, String profile, long column) {}

    private boolean available() {
        return !closed && !engine.isShuttingDown() && !engine.hasFailed();
    }

    /** Fingerprint of the loader's verified private copy, independent of later authoring edits. */
    public String generationPackFingerprint() {
        lifecycle.readLock().lock();
        try {
            if (!available()) throw new IllegalStateException("Iris engine is closed.");
            return engine.getData().generationPackFingerprint();
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    Class<? extends EngineMode> modeType() {
        lifecycle.readLock().lock();
        try {
            if (!available()) throw new IllegalStateException("Auram engine is unavailable");
            return engine.getMode().getClass();
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** Sample signed quart coordinates against this source's frozen biome holders. */
    public Holder<Biome> packBiome(int quartX, int quartY, int quartZ, Holder<Biome> nativeWinner,
                                   Function<String, Holder<Biome>> resolve) {
        lifecycle.readLock().lock();
        try {
            if (pilot || !available()) throw new IllegalStateException("Full Iris pack engine unavailable");
            return PackBiomePolicy.sample(engine, quartX, quartY, quartZ, nativeWinner, resolve);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    @FunctionalInterface
    public interface CurrentSink {
        void column(int lx, int lz, double dx, double dz, int bottomY, int topY);
    }

    /** Sample only the authored water interval. Never load a chunk or inspect live blocks on the flow worker. */
    public void currents(int chunkX, int chunkZ, CurrentSink sink) {
        lifecycle.readLock().lock();
        try {
            if (pilot || !available() || engine.getComplex().isPlatformMainThread()) return;
            try (var history = engine.openGenerationHistoryCoordinateScope(chunkX << 4, chunkZ << 4);
                 var lease = engine.acquireGenerationLease("auram_currents");
                 var context = IrisContext.open(engine, lease.sessionId(), null)) {
                var complex = engine.getComplex();
                if (complex.getTerrainTransform() != null || complex.getLand() != null || engine.getDimensionStackContext() != null) return;
                ChunkBakeCache.enterSparse();
                try {
                    sampleCurrents(chunkX, chunkZ, sink);
                } finally {
                    ChunkBakeCache.exitSparse();
                }
            } catch (GenerationSessionException | IOException failure) {
                throw new IllegalStateException("Could not read Iris currents for chunk " + chunkX + "," + chunkZ, failure);
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private void sampleCurrents(int chunkX, int chunkZ, CurrentSink sink) {
        var complex = engine.getComplex();
        var raster = complex.getHydrologyRuntime().raster(chunkX, chunkZ);
        if (raster.empty()) return;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                double dx = raster.downstreamX(lx, lz);
                double dz = raster.downstreamZ(lx, lz);
                if (dx == 0 && dz == 0) continue;
                int x = (chunkX << 4) + lx;
                int z = (chunkZ << 4) + lz;
                // Generation-history seams may have raised the bed, dried it or changed the fluid.
                if (!complex.getWaterRoleStream().get(x, z).flowing() || !complex.resolveWaterFluid(x, z).isWater()) continue;
                int bed = (int) Math.round(complex.getHeightStream().getDouble(x, z));
                int head = (int) Math.round(complex.getWaterHeadStream().getDouble(x, z));
                if (head > bed && bed < height - 1 && head >= 0) {
                    sink.column(lx, lz, dx, dz, worldY(bed + 1), worldY(head));
                }
            }
        }
    }

    public String dimensionLabel() {
        lifecycle.readLock().lock();
        try {
            if (!available()) return null;
            IrisDimension dimension = engine.getDimension();
            return dimension.getLoadKey() + " v" + dimension.getVersion();
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** The natural surface profile precedes the adapter's cuts. The raw column includes them. */
    public Inspection inspect(int x, int z) {
        lifecycle.readLock().lock();
        try {
            if (!available()) return null;
            ChunkBakeCache.enterSparse();
            try {
                var complex = engine.getComplex();
                return new Inspection(complex.getRegionStream().get(x, z).getLoadKey(),
                        complex.naturalSurfaceBiome(x, z).getLoadKey(), sampleColumn(x, z));
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public record HabitatSample(String region, String profile, double rank, long column) {}

    /** Read the natural LAND selector at the same signed origin as the cached post-cut column. */
    public HabitatSample habitat(int x, int z, long column) {
        lifecycle.readLock().lock();
        try {
            if (!pilot || !available() || engine.getDimension().getVersion() < 3) return null;
            ChunkBakeCache.enterSparse();
            try {
                var complex = engine.getComplex();
                var region = complex.getRegionStream().get(x, z);
                return new HabitatSample(region.getLoadKey(), complex.naturalSurfaceBiome(x, z).getLoadKey(),
                        complex.biomePickNoise(region, InferredType.LAND, x, z), column);
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** Only an opted-in generator requests a plan. Keep all planner reads inside the engine lifetime. */
    public Optional<CampPlanner.Plan> planCamp(int x, int z, long layoutSeed, LongBinaryOperator columns,
                                               CampPlanner.Habitat habitat) {
        lifecycle.readLock().lock();
        try {
            if (!pilot || !available() || engine.getDimension().getVersion() < 3) return Optional.empty();
            return campPlanner().plan(x, z, layoutSeed, columns, habitat);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public Optional<CampPlanner.Plan> planRelic(RelicPlanner.Kind kind, int x, int z, long layoutSeed,
                                                LongBinaryOperator columns, CampPlanner.Habitat habitat) {
        lifecycle.readLock().lock();
        try {
            // The installed pack survives upgrades. Earlier saves lack the relic definitions.
            if (!pilot || !available() || engine.getDimension().getVersion() != 4) return Optional.empty();
            return relicPlanner().plan(kind, x, z, layoutSeed, columns, habitat);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    // Serialize first construction only. The plan can call back into terrain and biome sampling.
    private synchronized CampPlanner campPlanner() {
        if (camps == null) camps = new CampPlanner(engine);
        return camps;
    }

    private synchronized RelicPlanner relicPlanner() {
        if (relics == null) relics = new RelicPlanner(engine);
        return relics;
    }

    public int groundY(int blockX, int blockZ) {
        return TerrainColumn.groundY(column(blockX, blockZ));
    }

    /** Iris surface before objects. Unplanned hydrology may return natural heights on the server thread. */
    public long column(int blockX, int blockZ) {
        lifecycle.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("Auram engine is closed");
            }
            ChunkBakeCache.enterSparse();
            try {
                return sampleColumn(blockX, blockZ);
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private long sampleColumn(int x, int z) {
        if (pilot) {
            int natural = naturalGroundY(x, z);
            return rivers == null ? TerrainColumn.pack(natural, false) : rivers.sample(x, z, natural);
        }
        // Use the TerrainColumn layout with Iris's own local water surface. The pilot's
        // fixed sea level and channel bit do not describe authored lakes or stacked terrain.
        int ground = worldY(engine.getHeight(x, z, true));
        int top = Math.max(ground, worldY(engine.getHeight(x, z, false)));
        if ((short) ground != ground || (short) top != top) {
            throw new IllegalArgumentException("Iris heights outside column range: " + ground + ", " + top);
        }
        long occupied = top & 0xffffL;
        return (1L << 56) | (occupied << 32) | (occupied << 16) | (ground & 0xffffL);
    }

    /** Natural authored terrain, independent of generated chunk residency and subsequent placement. */
    public NoiseColumn baseColumn(int blockX, int blockZ, LevelHeightAccessor level) {
        lifecycle.readLock().lock();
        try {
            if (!available()) throw new IllegalStateException("Auram engine is unavailable");
            if (pilot) throw new IllegalStateException("Authored base columns require an explicit pack");
            return naturalColumns.column(blockX, blockZ, level);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public int baseHeight(int blockX, int blockZ, Heightmap.Types type, LevelHeightAccessor level) {
        var column = baseColumn(blockX, blockZ, level);
        var matches = type.isOpaque();
        int bottom = Math.max(level.getMinBuildHeight(), minY);
        for (int y = Math.min(level.getMaxBuildHeight(), minY + height) - 1; y >= bottom; y--) {
            if (matches.test(column.getBlock(y))) return y + 1;
        }
        return level.getMinBuildHeight();
    }

    /** Sample private cave geometry without generating the chunk or retaining live mantle data. */
    public AuramCaveMask caveMask(int chunkX, int chunkZ) {
        lifecycle.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("Auram engine is closed");
            }
            if (!pilot) {
                throw new IllegalStateException("The dry cave mask is only available for the Auram pilot");
            }
            return AuramCaveMask.sample(engine, chunkX, chunkZ);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** Only a disposable preview owns a temporary world. Generation may hold the read lock. */
    public void requestPreviewStop() {
        if (previewRoot != null) engine.requestPreviewStop();
    }

    public Terrain generate(int chunkX, int chunkZ) {
        lifecycle.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("Auram engine is closed");
            }
            Hunk<NativeBlockState> blocks = Hunk.newArrayHunk(16, height, 16);
            Hunk<NativeBiome> biomes = Hunk.newArrayHunk(16, height, 16);
            try {
                engine.generate(chunkX << 4, chunkZ << 4, blocks, biomes, false);
                if (rivers != null) {
                    shapeChannels(chunkX << 4, chunkZ << 4, blocks);
                }
                return new Terrain(minY, blocks, biomes, pilot);
            } catch (GenerationStoppedException stopped) {
                throw stopped;
            } catch (Exception failure) {
                throw new IllegalStateException("Iris generation failed at chunk " + chunkX + "," + chunkZ, failure);
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    // A cave can interrupt the painted stone. Use the same uncarved height as column()
    // and change only (bed, natural], preserving the caves below and the sea above.
    private void shapeChannels(int originX, int originZ, Hunk<NativeBlockState> blocks) {
        NativeBlockState water = binding.platform().registries().block("minecraft:water");
        ChunkBakeCache.enterSparse();
        try {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int worldX = originX + x;
                    int worldZ = originZ + z;
                    int natural = naturalGroundY(worldX, worldZ);
                    long column = rivers.sample(worldX, worldZ, natural);
                    int ground = TerrainColumn.groundY(column);
                    for (int y = ground + 1; y <= natural; y++) {
                        blocks.setRaw(x, y - minY, z, y <= TerrainColumn.waterY(column) ? water : null);
                    }
                }
            }
        } finally {
            ChunkBakeCache.exitSparse();
        }
    }

    @Override
    public void close() {
        lifecycle.writeLock().lock();
        try {
            if (!closed) {
                // Keep services bound on an incomplete drain so Iris can retry its own shutdown.
                engine.close();
                if (naturalColumns != null) naturalColumns.close();
                closed = true;
                camps = null;
                relics = null;
                try (binding) {
                    EnginePlatformLease.removeTemporary(previewRoot);
                }
            }
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    /** The two generation buffers belong exclusively to this chunk. Iris represents untouched space as null. */
    public static final class Terrain {
        private final int minY;
        private final Hunk<NativeBlockState> blocks;
        private final Hunk<NativeBiome> biomes;
        private final boolean pilot;

        private Terrain(int minY, Hunk<NativeBlockState> blocks, Hunk<NativeBiome> biomes, boolean pilot) {
            this.minY = minY;
            this.pilot = pilot;
            this.blocks = blocks;
            this.biomes = biomes;
            // ModeOverworld writes whole biome columns. The fixed Forge source may never read this
            // buffer, so catch unresolved derivatives before returning any blocks to the generator.
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    biome(x, minY, z);
                }
            }
        }

        public String block(int x, int worldY, int z) {
            NativeBlockState state = blocks.getRaw(x, localY(x, worldY, z), z);
            return state == null ? "minecraft:air" : state.key();
        }

        public String biome(int x, int worldY, int z) {
            NativeBiome biome = biomes.getRaw(x, localY(x, worldY, z), z);
            String key = biome == null ? null : biome.key();
            if (key == null || key.isBlank()) {
                throw new IllegalStateException("Unresolved Iris biome at " + x + "," + worldY + "," + z);
            }
            if (pilot && !"minecraft:plains".equals(key)) {
                throw new IllegalStateException("Expected Iris plains at " + x + "," + worldY + "," + z + ", got " + key);
            }
            return key;
        }

        private int localY(int x, int worldY, int z) {
            Objects.checkIndex(x, 16);
            Objects.checkIndex(z, 16);
            return Objects.checkIndex(worldY - minY, blocks.getHeight());
        }
    }
}
