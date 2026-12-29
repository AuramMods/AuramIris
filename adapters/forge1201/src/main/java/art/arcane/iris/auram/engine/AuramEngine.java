package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.terrain.InferredType;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.IrisWorld;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.hunk.Hunk;
import net.minecraft.core.RegistryAccess;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** One saved Overworld owns the process-wide Iris services until its final chunk has drained. */
public final class AuramEngine implements AutoCloseable {
    private final ForgePlatform platform;
    private final IrisEngine engine;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final int minY;
    private final int height;
    private final RiverField rivers;
    private boolean closed;

    private AuramEngine(ForgePlatform platform, IrisEngine engine, long seed, int minY, int height) {
        this.platform = platform;
        this.engine = engine;
        this.minY = minY;
        this.height = height;
        // PilotPack keeps the saved dimension. Leave the original version's terrain intact.
        this.rivers = engine.getDimension().getVersion() >= 2
                ? new RiverField(seed, this::naturalGroundY, this::seaIntent) : null;
    }

    public static AuramEngine open(Path worldDirectory, long seed, int minY, int height) {
        return open(worldDirectory, seed, minY, height, height);
    }

    public static AuramEngine open(Path worldDirectory, long seed, int minY, int height, int logicalHeight) {
        var server = ForgePlatform.server();
        AuramEngine opened = open(worldDirectory, seed, minY, height, logicalHeight,
                server.registryAccess(), server.getRunningThread());
        try {
            opened.platform.listen(opened.engine);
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

    static AuramEngine open(Path worldDirectory, long seed, int minY, int height, int logicalHeight,
                            RegistryAccess access, Thread serverThread) {
        Path root = worldDirectory.toAbsolutePath().normalize();
        ForgePlatform platform = ForgePlatform.bind(root.resolve("iris"), access, serverThread);
        IrisData data = null;
        IrisEngine engine = null;
        try {
            Path pack = PilotPack.install(platform.packsFolder().toPath(), minY, height, logicalHeight);
            data = IrisData.openRuntime(pack.toFile());
            IrisDimension dimension = data.getDimensionLoader().load("auram");
            if (dimension == null) {
                throw new IllegalStateException("Cannot load Iris dimension auram from " + pack);
            }
            int waterY = dimension.getFluidHeight() + dimension.getMinHeight();
            if (dimension.getMinHeight() != minY || dimension.getMaxHeight() != minY + height
                    || dimension.getLogicalHeight() != logicalHeight || waterY != TerrainColumn.WATER_TOP) {
                throw new IllegalStateException("Saved Iris pack " + pack + " spans [" + dimension.getMinHeight()
                        + ", " + dimension.getMaxHeight() + "), logical height " + dimension.getLogicalHeight()
                        + ", water Y " + waterY + ". Live Overworld requires [" + minY + ", " + (minY + height)
                        + "), logical height " + logicalHeight + ", water Y " + TerrainColumn.WATER_TOP);
            }
            IrisWorld world = IrisWorld.builder()
                    .platformIdentity("minecraft:overworld").name("minecraft_overworld")
                    .worldFolder(root.toFile()).seed(seed).minHeight(minY).maxHeight(minY + height).build();
            engine = new IrisEngine(new EngineTarget(world, dimension, data), IrisEngine.InitializationMode.RUNTIME);
            if (world.getRawWorldSeed() != seed) {
                throw new IllegalStateException("Saved Iris seed differs from the Minecraft seed in " + root);
            }
            return new AuramEngine(platform, engine, seed, minY, height);
        } catch (RuntimeException | Error failure) {
            try (platform) {
                if (engine != null) {
                    engine.close();
                } else if (data != null) {
                    data.close();
                }
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // RiverField calls these synchronously inside column() or shapeChannels(). Both paths
    // hold the lifecycle read lock and a sparse scope, and neither callback consults rivers.
    private int naturalGroundY(int x, int z) {
        int local = engine.getComplex().naturalTrueHeight(x, z);
        return minY + Math.max(0, Math.min(height - 1, local));
    }

    private boolean seaIntent(int x, int z) {
        return engine.getComplex().getBridgeStream().get(x, z) == InferredType.SEA;
    }

    public record Inspection(String region, String profile, long column) {}

    private boolean available() {
        return !closed && !engine.isShuttingDown() && !engine.hasFailed();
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
                        complex.naturalSurfaceBiome(x, z).getLoadKey(), column(x, z));
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public int groundY(int blockX, int blockZ) {
        return TerrainColumn.groundY(column(blockX, blockZ));
    }

    /** Final raw column before native surface, carving and decoration. */
    public long column(int blockX, int blockZ) {
        lifecycle.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("Auram engine is closed");
            }
            ChunkBakeCache.enterSparse();
            try {
                int natural = naturalGroundY(blockX, blockZ);
                return rivers == null ? TerrainColumn.pack(natural, false) : rivers.sample(blockX, blockZ, natural);
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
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
                return new Terrain(minY, blocks, biomes);
            } catch (Exception failure) {
                throw new IllegalStateException("Iris generation failed at chunk " + chunkX + "," + chunkZ, failure);
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    // Use the actual Iris paint as the input. Keep every block outside the changed interval,
    // including submerged ground beneath the channel and the original sea above it.
    private void shapeChannels(int originX, int originZ, Hunk<NativeBlockState> blocks) {
        NativeBlockState water = platform.registries().block("minecraft:water");
        ChunkBakeCache.enterSparse();
        try {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int natural = paintedGroundY(blocks, x, z);
                    long column = rivers.sample(originX + x, originZ + z, natural);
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

    // Raw solids are continuous from the floor. Find the transition without walking
    // through hundreds of air blocks over each column in a tall Overworld.
    private int paintedGroundY(Hunk<NativeBlockState> blocks, int x, int z) {
        int bottom = 0;
        int top = height;
        while (bottom < top) {
            int y = (bottom + top) >>> 1;
            NativeBlockState state = blocks.getRaw(x, y, z);
            if (state != null && state.isSolid()) {
                bottom = y + 1;
            } else {
                top = y;
            }
        }
        return minY + bottom - 1;
    }

    @Override
    public void close() {
        lifecycle.writeLock().lock();
        try {
            if (!closed) {
                // Keep services bound on an incomplete drain so Iris can retry its own shutdown.
                engine.close();
                closed = true;
                platform.close();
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

        private Terrain(int minY, Hunk<NativeBlockState> blocks, Hunk<NativeBiome> biomes) {
            this.minY = minY;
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
            if (biome == null || !"minecraft:plains".equals(biome.key())) {
                throw new IllegalStateException("Expected Iris plains at " + x + "," + worldY + "," + z
                        + ", got " + (biome == null ? "no biome" : biome.key()));
            }
            return biome.key();
        }

        private int localY(int x, int worldY, int z) {
            Objects.checkIndex(x, 16);
            Objects.checkIndex(z, 16);
            return Objects.checkIndex(worldY - minY, blocks.getHeight());
        }
    }
}
