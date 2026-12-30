package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.context.ChunkContext;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.hydrology.cave.HydrologyCaveCell;
import art.arcane.iris.generation.hydrology.raster.ChunkWaterRaster;
import art.arcane.iris.generation.hydrology.underground.WaterCaveRasterizer;
import art.arcane.iris.generation.mantle.CaveCeilingMask;
import art.arcane.iris.generation.mantle.CaveTerrainSnapshot;
import art.arcane.iris.generation.mantle.MantleComponent;
import art.arcane.iris.generation.mantle.MantleWriter;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.runtime.IrisEngineMantle;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import art.arcane.volmlib.util.function.Consumer3;
import art.arcane.volmlib.util.mantle.flag.ReservedFlag;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.mantle.runtime.MantleHooks;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import com.google.common.cache.Cache;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * One disposable carving window. MantleWriter's public constructor prefetches through getChunks,
 * then uses useChunk for neighbours. Neither operation may provision a real region or chunk.
 */
final class ColumnCaves extends Mantle<Matter> {
    record Key(long session, int x, int z) {}

    // Loose rock reads raw cavern masks and cells. Hydrology stays separate for the
    // final column. The private chunks are never REAL and have no object journal.
    record Carved(CaveTerrainSnapshot cells, int cavernSection) {
        static Carved capture(MantleChunk<Matter> chunk, int x, int z) {
            // isCarved tests for a slice even when carving cleared its last cell.
            int section = -1;
            for (int i = 0; i < chunk.sectionCount(); i++) {
                if (chunk.exists(i) && chunk.get(i).hasSlice(MatterCavern.class)) {
                    section = i;
                    break;
                }
            }
            return new Carved(CaveTerrainSnapshot.capture(chunk, x, z), section);
        }

        void restore(MantleChunk<Matter> chunk) {
            if (cavernSection >= 0) chunk.getOrCreate(cavernSection).slice(MatterCavern.class);
            cells.forEachCell((x, y, z, cavern, water) -> {
                Matter section = chunk.getOrCreate(y >> 4);
                if (cavern != null) section.slice(MatterCavern.class).set(x, y & 15, z, cavern);
                if (water != null) section.slice(HydrologyCaveCell.class).set(x, y & 15, z, water);
            });
        }
    }

    private final Cache<Key, Carved> carved;
    private final IrisEngine engine;
    private final long session;
    private final Map<Long, MantleChunk<Matter>> chunks = new HashMap<>();

    private ColumnCaves(IrisEngine engine, long session, Cache<Key, Carved> carved) {
        // The base constructor requires a label for diagnostics. There is no region IO, lock or
        // executor here. Only the chunk access methods below and getWorldHeight are used.
        super(new File("auram-column-memory"), engine.getHeight(), 1, null, null, null,
                IrisEngineMantle.createRuntimeDataAdapter(engine.getData()), MantleHooks.NONE);
        this.engine = engine;
        this.session = session;
        this.carved = carved;
    }

    static CaveTerrainSnapshot sample(IrisEngine engine, Key key, Cache<Key, Carved> carved) {
        var window = new ColumnCaves(engine, key.session(), carved);
        int cx = key.x(), cz = key.z();
        var center = window.getChunk(cx, cz);
        var rock = engine.getMantle().getRegisteredComponents().get(ReservedFlag.LOOSE_ROCK);
        if (enabled(rock)) {
            // LooseRock follows suspended spans across the eight adjacent chunk boundaries.
            window.apply(cx, cz, 1, rock);
        }
        return CaveTerrainSnapshot.capture(center, cx, cz);
    }

    private static boolean enabled(MantleComponent component) {
        return component != null && component.isEnabled();
    }

    @Override
    public MantleChunk<Matter> getChunk(int x, int z) {
        long key = ((long) x << 32) | (z & 0xffffffffL);
        var chunk = chunks.get(key);
        if (chunk == null) {
            chunk = new MantleChunk<>((engine.getHeight() + 15) >> 4, x, z,
                    IrisEngineMantle.createRuntimeDataAdapter(engine.getData()), MantleHooks.NONE);
            chunks.put(key, chunk);
            // Register locally first: the radius-zero writer reacquires its own chunk.
            // Only completed pre-sweep data crosses windows, never a mutable chunk.
            var position = new Key(session, x, z);
            var cached = carved.getIfPresent(position);
            if (cached != null) {
                cached.restore(chunk);
            } else {
                long revision = ProvisionalSampling.revision();
                apply(x, z, 0, engine.getMantle().getRegisteredComponents().get(ReservedFlag.CARVED));
                if (revision == ProvisionalSampling.revision()) {
                    carved.put(position, Carved.capture(chunk, x, z));
                }
            }
        }
        return chunk;
    }

    @Override
    public MantleChunk<Matter> useChunk(int x, int z) {
        return getChunk(x, z).use();
    }

    @Override
    public void getChunks(int minX, int maxX, int minZ, int maxZ, int parallelism,
                          Consumer3<Integer, Integer, MantleChunk<Matter>> visit) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                visit.accept(x, z, getChunk(x, z));
            }
        }
    }

    private void apply(int cx, int cz, int radius, MantleComponent component) {
        var complex = engine.getComplex();
        var context = new ChunkContext(cx << 4, cz << 4, complex, session, false, ChunkContext.PrefillPlan.NONE, null);
        try (var scope = IrisContext.open(engine, session, context);
             var writer = new MantleWriter(engine.getMantle(), this, cx, cz, 0, radius, false)) {
            if (enabled(component)) component.generateLayer(writer, cx, cz, context);
            if (radius == 0 && enabled(engine.getMantle().getRegisteredComponents().get(ReservedFlag.RIVER_HYDROLOGY))) {
                // Match CarvedCopy's water-cave pass. Full hydrology also consults structure
                // ownership for underground pools, which is outside a pre-structure query.
                var caves = complex.getHydrologyRuntime().waterCaves(cx, cz, WaterCaveRasterizer.MEETING);
                if (!caves.isEmpty()) {
                    new WaterCaveRasterizer().write(caves, cx, cz, writer, () -> waterRoof(cx, cz));
                }
            }
        }
    }

    // Mirror CaveCeilingMask.waterCaveTops for the rasterizer's extra border. Each opening must
    // leave two blocks of roof under the lowest ceiling within two blocks and avoid owned rooms.
    private WaterCaveRasterizer.Blocked waterRoof(int cx, int cz) {
        var complex = engine.getComplex();
        var runtime = complex.getHydrologyRuntime();
        int border = WaterCaveRasterizer.MEETING;
        int span = 16 + 2 * border;
        int x0 = (cx << 4) - border;
        int z0 = (cz << 4) - border;
        var rasters = new ChunkWaterRaster[9];
        int[] tops = new int[span * span];
        java.util.Arrays.fill(tops, Integer.MAX_VALUE);
        for (int dz = -2; dz < span + 2; dz++) {
            for (int dx = -2; dx < span + 2; dx++) {
                int x = x0 + dx, z = z0 + dz;
                int tx = x >> 4, tz = z >> 4;
                int slot = (tz - cz + 1) * 3 + (tx - cx + 1);
                if (rasters[slot] == null) {
                    rasters[slot] = CaveCeilingMask.ready(runtime.raster(tx, tz), tx, tz);
                }
                int roof = rasters[slot].caveCeiling(x & 15, z & 15);
                if (roof == Integer.MAX_VALUE) continue;
                for (int rz = Math.max(0, dz - 2); rz <= Math.min(span - 1, dz + 2); rz++) {
                    for (int rx = Math.max(0, dx - 2); rx <= Math.min(span - 1, dx + 2); rx++) {
                        int index = rz * span + rx;
                        tops[index] = Math.min(tops[index], roof - 2);
                    }
                }
            }
        }
        var planner = complex.getSubterrainPlanner();
        var rooms = planner == null ? null : planner.plansForBounds(x0, z0, x0 + span - 1, z0 + span - 1);
        return (x, y, z) -> y > tops[(z - z0) * span + x - x0]
                || (rooms != null && !rooms.isEmpty() && planner.sample(rooms, x, y + engine.getMinHeight(), z).owned());
    }
}
