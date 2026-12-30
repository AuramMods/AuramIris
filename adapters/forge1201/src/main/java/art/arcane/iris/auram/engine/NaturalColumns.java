package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.decoration.IrisProceduralBlocks;
import art.arcane.iris.generation.hydrology.cave.HydrologyCaveCell;
import art.arcane.iris.generation.mantle.CarveOwnership;
import art.arcane.iris.generation.mantle.CaveTerrainSnapshot;
import art.arcane.iris.generation.mantle.NamedCaveFluid;
import art.arcane.iris.generation.mantle.ObjectTerrainSampler;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.GenerationSessionException;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.matter.MatterCavern;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The pre-placement surface for one immutable authored engine. Never consults a generated chunk. */
final class NaturalColumns implements AutoCloseable {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState OPEN = Blocks.CAVE_AIR.defaultBlockState();
    private final IrisEngine engine;
    private final IrisEngine.GenerationRuntimeBinding runtime;
    private final boolean detached;
    private final Cache<Long, BlockState[]> columns = CacheBuilder.newBuilder().maximumSize(1024).build();
    // Split the per-runtime 16 MiB budget between raw neighbors and completed centers.
    private static final long CAVE_CACHE_BYTES = 8L << 20;
    private final Cache<ColumnCaves.Key, ColumnCaves.Carved> carved = CacheBuilder.newBuilder()
            .maximumWeight(CAVE_CACHE_BYTES)
            .weigher((ColumnCaves.Key key, ColumnCaves.Carved value) -> weight(value.cells()))
            .build();
    private final Cache<ColumnCaves.Key, CaveTerrainSnapshot> caves = CacheBuilder.newBuilder()
            .maximumWeight(CAVE_CACHE_BYTES)
            .weigher((ColumnCaves.Key key, CaveTerrainSnapshot value) -> weight(value))
            .build();
    private final ExecutorService waterWorker = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "Auram Iris base columns");
        thread.setDaemon(true);
        return thread;
    });

    NaturalColumns(IrisEngine engine) {
        this.engine = engine;
        var water = engine.getComplex().getHydrologyRuntime();
        detached = !engine.isPreview() && water.enabled() && water.settings().persist();
        runtime = detached ? queryRuntime(engine) : engine.getActiveGenerationRuntimeBinding();
    }

    // Publishing a runtime attaches a writable hydrology store. Build a separate, never
    // published runtime at open time for packs with persistent water. The engine owns its
    // retirement before deleting the original snapshot (EngineShutdownSequence.releaseRuntime).
    private static IrisEngine.GenerationRuntimeBinding queryRuntime(IrisEngine engine) {
        var source = engine.getData();
        var loader = IrisData.openRuntime(source.getDataFolder());
        try {
            if (source.hasGenerationRegistryContract()) {
                loader.bindGenerationRegistryContract(source.studioRegistryContract());
            }
            String key = engine.getDimension().getLoadKey();
            var dimension = loader.getDimensionLoader().load(key);
            if (dimension == null) throw new IllegalStateException("Cannot open column dimension " + key);
            var root = source.getDataFolder().toPath();
            return engine.buildDetachedGenerationRuntime(new EngineTarget(engine.getWorld(), dimension, loader),
                    root.resolveSibling(root.getFileName() + ".column-mantle"));
        } catch (RuntimeException | Error failure) {
            if (!loader.isClosed()) loader.close();
            throw failure;
        }
    }

    NoiseColumn column(int x, int z, LevelHeightAccessor level) {
        int min = level.getMinBuildHeight();
        int start = Math.max(min, engine.getMinHeight());
        int end = Math.min(level.getMaxBuildHeight(), engine.getMaxHeight());
        BlockState[] states = new BlockState[level.getHeight()];
        Arrays.fill(states, AIR);
        if (start < end) {
            long key = ChunkPos.asLong(x, z);
            BlockState[] raw = columns.getIfPresent(key);
            if (raw == null) {
                // HydrologyRuntime.rasterSnapshot can only return provisional water on a cold
                // server thread. Do the pure sample on its own worker, never the chunk executor.
                var complex = engine.getComplex();
                raw = complex.isPlatformMainThread() && complex.getHydrologyRuntime().enabled()
                        ? CompletableFuture.supplyAsync(() -> sample(x, z, key), waterWorker).join()
                        : sample(x, z, key);
            }
            System.arraycopy(raw, start - engine.getMinHeight(), states, start - min, end - start);
        }
        return new NoiseColumn(min, states);
    }

    private BlockState[] sample(int x, int z, long key) {
        try (var lease = engine.acquireGenerationLease("auram_base_column");
             var binding = engine.openGenerationRuntimeScope(runtime);
             var scope = IrisContext.open(engine, lease.sessionId(), null);
             // Resolve water only after installing the private binding on the sampling worker.
             var plans = detached ? engine.getComplex().getHydrologyRuntime().detachedColumnLease() : null) {
            var complex = engine.getComplex();
            // The transformed and imported-land samplers can ask for entire finished chunks.
            // Stack metadata alone cannot supply the other dimension's blocks.
            if (complex.getTerrainTransform() != null || engine.getDimensionStackContext() != null
                    || complex.getLand() != null) {
                throw new UnsupportedOperationException(
                        "Authored base columns do not support terrain transforms, dimension stacks or imported land");
            }
            long revision = ProvisionalSampling.revision();
            var painter = new ObjectTerrainSampler(engine);
            var states = new BlockState[engine.getHeight()];
            var terrain = caves(x >> 4, z >> 4, lease.sessionId());
            var planner = complex.getSubterrainPlanner();
            var rooms = planner == null || planner.isEmpty() ? null : planner.chunkSampler(x >> 4, z >> 4);
            var upper = engine.getUpperContext();
            int limit = upper != null && !engine.getDimension().isUpperDimensionCarving()
                    ? upper.getEffectiveSurfaceY(x, z) : states.length;
            int lx = x & 15, lz = z & 15;
            // Start at local zero. ObjectTerrainSampler paints one complete column through
            // EngineMode.paintTerrainColumn, then reuses it for lining and all higher cells.
            for (int y = 0; y < states.length; y++) {
                boolean carve = y > 0 && y < limit;
                var base = painter.block(x, y, z, carve && open(terrain, lx, y + 1, lz),
                        carve && open(terrain, lx, y - 1, lz));
                states[y] = state(base);
                if (!carve) continue;
                var water = terrain.hydrology(lx, y, lz);
                if (water != null) {
                    states[y] = water(water, x, z, base);
                    continue;
                }
                var cell = terrain.cavern(lx, y, lz);
                if (rooms != null) {
                    var room = rooms.sampleCandidates(x, y + engine.getMinHeight(), z);
                    if (CarveOwnership.subterrainClaims(room)) {
                        if (room.solid() || cell != null) states[y] = state(planner.state(room));
                        continue;
                    }
                }
                if (cell == null || complex.isTerrain3DOpening(x, y, z)) continue;
                if (NamedCaveFluid.requiresSupport(cell)) {
                    cell = NamedCaveFluid.resolve(cell, x, y, z, (px, py, pz) ->
                            caves(px >> 4, pz >> 4, lease.sessionId()).composedCavern(px & 15, py, pz & 15));
                }
                states[y] = carve(cell, x, y, z, base);
            }
            if (revision == ProvisionalSampling.revision()) columns.put(key, states);
            return states;
        } catch (GenerationSessionException e) {
            throw new IllegalStateException("Cannot sample Iris base column at " + x + "," + z, e);
        }
    }

    private static int weight(CaveTerrainSnapshot value) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(4096L, value.estimatedRetainedBytes() + 128));
    }

    private CaveTerrainSnapshot caves(int cx, int cz, long session) {
        var key = new ColumnCaves.Key(session, cx, cz);
        var result = caves.getIfPresent(key);
        if (result == null) {
            long revision = ProvisionalSampling.revision();
            result = ColumnCaves.sample(engine, key, carved);
            if (revision == ProvisionalSampling.revision()) caves.put(key, result);
        }
        return result;
    }

    private static boolean open(CaveTerrainSnapshot terrain, int x, int y, int z) {
        var cell = terrain.composedCavern(x, y, z);
        return cell != null && cell.isCavern();
    }

    // IrisCarveModifier applies explicit fluid or dry intent before the local default lava band.
    private BlockState carve(MatterCavern cell, int x, int y, int z, NativeBlockState base) {
        return switch (cell.getLiquid()) {
            case 1 -> state(engine.getComplex().getFluidStream().get(x, z));
            case 2 -> Blocks.LAVA.defaultBlockState();
            case 3 -> OPEN;
            case NamedCaveFluid.WATER -> Blocks.WATER.defaultBlockState();
            default -> base == null || base.isAir() || base.isFluid() ? state(base)
                    : y <= engine.getDimension().getCaveLavaHeight() ? Blocks.LAVA.defaultBlockState() : OPEN;
        };
    }

    // Only the three actions emitted by WaterCaveRasterizer are present in the private window.
    private BlockState water(HydrologyCaveCell water, int x, int z, NativeBlockState base) {
        return switch (water.action()) {
            case WET_SOURCE -> state(engine.getComplex().resolveCaveCellFluid(water.fluidProfileKey(), x, z));
            case DRY_AIR -> OPEN;
            case SEAL_GUARD -> {
                if (base == null || (!base.isFluid() && !base.isWaterLogged()
                        && (!base.isSolid() || IrisProceduralBlocks.isGravityAffected(base)))) {
                    yield state(engine.getComplex().getRockStream().get(x, z));
                }
                yield state(IrisProceduralBlocks.normalizeWaterlogging(base, null, false));
            }
            default -> throw new IllegalStateException("Unexpected base cave water action " + water.action());
        };
    }

    private static BlockState state(NativeBlockState block) {
        if (block == null) return AIR;
        if (block.nativeHandle() instanceof BlockState state) return state;
        throw new IllegalStateException("No Forge block for Iris terrain state " + block.key());
    }

    @Override
    public void close() {
        waterWorker.shutdown();
        columns.invalidateAll();
        caves.invalidateAll();
        carved.invalidateAll();
    }
}
