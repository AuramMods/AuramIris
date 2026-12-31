package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.ForgeNativeWorld;
import art.arcane.iris.auram.engine.OverworldPack;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.generation.mantle.AuramCaveMask;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;

/** Per-save terrain shared by structure queries and the NOISE step. */
final class IrisTerrain implements AutoCloseable {
    // At most 24 MiB of compressed block references (64 vanilla or 22 tall chunks).
    private static final int CACHE_LAYERS = 64 * 384;
    private static final int MASK_CAPACITY = 32;
    private static final int MAX_STATES = 4096;
    private final Map<Long, Snapshot> chunks = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Snapshot> eldest) {
            return size() > capacity;
        }
    });
    private final Map<Long, AuramCaveMask> caveMasks = Collections.synchronizedMap(
            new LinkedHashMap<>(MASK_CAPACITY, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, AuramCaveMask> eldest) {
                    return size() > MASK_CAPACITY;
                }
            });
    private final Map<String, BlockState> palette = new HashMap<>();
    private final Lock queries;
    private int minY;
    private int height;
    private int capacity;
    private volatile AuramEngine engine;
    private volatile ColumnCache columns;
    private HolderLookup<Block> registry;

    IrisTerrain(Lock queries) {
        this.queries = queries;
    }

    synchronized void bind(ServerLevel level, IrisChunkGenerator.Selection selection) {
        if (engine != null) {
            throw new IllegalStateException("Iris generator already bound");
        }
        Path world = level.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        registry = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        minY = level.getMinBuildHeight();
        height = level.getHeight();
        capacity = Math.max(1, CACHE_LAYERS / height);
        AuramEngine opened = selection.pack().isPresent() ? openOverworld(level, world, selection.studioFingerprint())
                : AuramEngine.open(world, level.getSeed(), minY, height, level.dimensionType().logicalHeight());
        columns = new ColumnCache(opened::column);
        engine = opened;
    }

    private static AuramEngine openOverworld(ServerLevel level, Path world, Optional<String> fingerprint) {
        Path root = world.resolve("iris");
        var nativeWorld = new ForgeNativeWorld(level);
        var pack = fingerprint.isPresent() ? AuramGenerators.requirePin(world, fingerprint.get(), level.getSeed())
                : OverworldPack.pack(root, level.getSeed());
        var generator = level.getChunkSource().getGenerator();
        if (level.getMinBuildHeight() != pack.minY() || level.getHeight() != pack.height()
                || level.dimensionType().logicalHeight() != pack.logicalHeight()
                || generator.getMinY() != pack.minY() || generator.getGenDepth() != pack.height()
                || generator.getSeaLevel() != pack.waterTop() + 1) {
            throw new IllegalStateException("Iris Overworld requires min Y " + pack.minY() + ", height "
                    + pack.height() + ", logical height " + pack.logicalHeight() + " and sea level "
                    + (pack.waterTop() + 1) + ". Live level has min Y " + level.getMinBuildHeight()
                    + ", height " + level.getHeight() + ", logical height " + level.dimensionType().logicalHeight()
                    + ", generator min Y " + generator.getMinY() + ", depth " + generator.getGenDepth()
                    + " and sea level " + generator.getSeaLevel());
        }
        return AuramEngine.openPack(root.resolve("runtime").resolve(pack.dimensionKey()), pack, nativeWorld, fingerprint);
    }

    Holder<Biome> packBiome(int quartX, int quartY, int quartZ, Holder<Biome> nativeWinner,
                            Function<String, Holder<Biome>> resolve) {
        queries.lock();
        try {
            AuramEngine active = engine;
            return active == null ? nativeWinner : active.packBiome(quartX, quartY, quartZ, nativeWinner, resolve);
        } finally {
            queries.unlock();
        }
    }

    // The biome wrapper exists before LevelEvent.Load. An unbound sample leaves the native winner intact.
    AuramEngine.HabitatSample habitat(int x, int z) {
        queries.lock();
        try {
            AuramEngine active = engine;
            return active == null ? null : active.habitat(x, z, column(x, z));
        } finally {
            queries.unlock();
        }
    }

    Optional<CampPlanner.Plan> planCamp(int x, int z, long layoutSeed, LongBinaryOperator packedColumns,
                                        CampPlanner.Habitat habitat) {
        queries.lock();
        try {
            AuramEngine active = engine;
            return active == null ? Optional.empty() : active.planCamp(x, z, layoutSeed, packedColumns, habitat);
        } finally {
            queries.unlock();
        }
    }

    Optional<CampPlanner.Plan> planRelic(RelicPlanner.Kind kind, int x, int z, long layoutSeed,
                                         LongBinaryOperator packedColumns, CampPlanner.Habitat habitat) {
        queries.lock();
        try {
            AuramEngine active = engine;
            if (active == null) return Optional.empty();
            return active.planRelic(kind, x, z, layoutSeed, packedColumns, habitat);
        } finally {
            queries.unlock();
        }
    }

    void currents(int chunkX, int chunkZ, AuramEngine.CurrentSink sink) {
        queries.lock();
        try {
            AuramEngine active = engine;
            if (active != null) active.currents(chunkX, chunkZ, sink);
        } finally {
            queries.unlock();
        }
    }

    // Command reads run on the server thread, like bind and close. Never start a decoded preset.
    String dimensionLabel() {
        return engine == null ? null : engine.dimensionLabel();
    }

    AuramEngine.Inspection inspect(int x, int z) {
        return engine == null ? null : engine.inspect(x, z);
    }

    long column(int x, int z) {
        ColumnCache active = columns;
        if (active == null) {
            throw new IllegalStateException("Iris terrain requested outside the Overworld lifetime");
        }
        return active.get(x, z);
    }

    // Keep scalar reads off the chunk generation monitor. A collision or racing miss only costs a resample.
    static final class ColumnCache {
        @FunctionalInterface
        interface Sampler {
            long sample(int x, int z);
        }

        private record Sample(int x, int z, long column) {}

        private final AtomicReferenceArray<Sample> samples = new AtomicReferenceArray<>(8192);
        private final Sampler sampler;

        ColumnCache(Sampler sampler) {
            this.sampler = sampler;
        }

        long get(int x, int z) {
            int hash = ChunkPos.hash(x, z);
            int slot = (hash ^ (hash >>> 16)) & (samples.length() - 1);
            Sample sample = samples.get(slot);
            if (sample != null && sample.x == x && sample.z == z) {
                return sample.column;
            }
            long revision = ProvisionalSampling.revision();
            long column = sampler.sample(x, z);
            // A pending hydrology plan can give the owner a temporary natural height. Never publish
            // that answer or evict a worker's completed sample while the owner is still reading it.
            if (revision == ProvisionalSampling.revision()) {
                samples.compareAndSet(slot, sample, new Sample(x, z, column));
            }
            return column;
        }
    }

    // The generator drains interior queries before close. Never hold a map lock across Iris.
    private AuramEngine activeEngine() {
        AuramEngine active = engine;
        if (active == null) {
            throw new IllegalStateException("Iris terrain requested outside the Overworld lifetime");
        }
        return active;
    }

    int baseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level) {
        return activeEngine().baseHeight(x, z, type, level);
    }

    NoiseColumn baseColumn(int x, int z, LevelHeightAccessor level) {
        return activeEngine().baseColumn(x, z, level);
    }

    AuramCaveMask caveMask(int chunkX, int chunkZ) {
        AuramEngine active = activeEngine();
        long key = ChunkPos.asLong(chunkX, chunkZ);
        AuramCaveMask cached = caveMasks.get(key);
        if (cached != null) {
            return cached;
        }
        AuramCaveMask sampled = active.caveMask(chunkX, chunkZ);
        AuramCaveMask prior = caveMasks.putIfAbsent(key, sampled);
        return prior != null ? prior : sampled;
    }

    // Structure queries may reuse a completed snapshot, but must never start generation.
    Snapshot cachedChunk(int chunkX, int chunkZ) {
        return chunks.get(ChunkPos.asLong(chunkX, chunkZ));
    }

    Snapshot chunk(int chunkX, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        Snapshot cached = chunks.get(key);
        return cached != null ? cached : generate(chunkX, chunkZ, key);
    }

    // Serialize engine misses through the copy. No map lock spans generation or river planning.
    private synchronized Snapshot generate(int chunkX, int chunkZ, long key) {
        AuramEngine active = activeEngine();
        Snapshot cached = chunks.get(key);
        if (cached != null) {
            return cached;
        }

        AuramEngine.Terrain terrain = active.generate(chunkX, chunkZ);
        BlockState[] blocks = new BlockState[height * 256];
        for (int y = minY; y < minY + height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    String name = terrain.block(x, y, z);
                    BlockState state = palette.get(name);
                    if (state == null) {
                        try {
                            state = parse(name);
                        } catch (CommandSyntaxException | IllegalArgumentException e) {
                            throw new IllegalArgumentException("Invalid Iris block state " + name + " at "
                                    + (chunkX * 16 + x) + ", " + y + ", " + (chunkZ * 16 + z), e);
                        }
                        if (palette.size() >= MAX_STATES) {
                            palette.clear();
                        }
                        palette.put(name, state);
                    }
                    blocks[index(x, y - minY, z)] = state;
                }
            }
        }
        Snapshot snapshot = new Snapshot(minY, blocks);
        chunks.put(key, snapshot);
        return snapshot;
    }

    private BlockState parse(String name) throws CommandSyntaxException {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Missing block state");
        }
        StringReader input = new StringReader(name);
        BlockState state = BlockStateParser.parseForBlock(registry, input, false).blockState();
        if (input.canRead()) {
            throw new IllegalArgumentException("Trailing data in block state");
        }
        return state;
    }

    private static int index(int x, int localY, int z) {
        return localY * 256 + z * 16 + x;
    }

    static final class Snapshot {
        private final int minY;
        private final BlockState[] blocks;

        private Snapshot(int minY, BlockState[] blocks) {
            this.minY = minY;
            this.blocks = blocks;
        }

        BlockState block(int x, int y, int z) {
            return blocks[index(x, y - minY, z)];
        }
    }

    @Override
    public synchronized void close() {
        columns = null;
        chunks.clear();
        caveMasks.clear();
        palette.clear();
        registry = null;
        if (engine != null) {
            AuramEngine current = engine;
            engine = null;
            current.close();
        }
    }
}
