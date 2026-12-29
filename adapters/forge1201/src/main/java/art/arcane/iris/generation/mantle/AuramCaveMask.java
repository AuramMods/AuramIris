package art.arcane.iris.generation.mantle;

import art.arcane.iris.generation.cave.field.HeightBand;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.runtime.GenerationSessionException;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.volmlib.util.cache.CacheKey;
import art.arcane.volmlib.util.mantle.flag.ReservedFlag;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.matter.Matter;

import java.util.BitSet;
import java.util.HashMap;

/** Dry openings in Auram's raw stone before native veins, surface rules and carvers. */
public final class AuramCaveMask {
    private static final AuramCaveMask EMPTY = new AuramCaveMask(0, 0, new BitSet());

    private final int minY;
    private final int height;
    private final BitSet openings;

    private AuramCaveMask(int minY, int height, BitSet openings) {
        this.minY = minY;
        this.height = height;
        this.openings = openings;
    }

    /** Called under the adapter's lifecycle read lock. No generated chunk is required or published. */
    public static AuramCaveMask sample(IrisEngine engine, int chunkX, int chunkZ) {
        try (var lease = engine.acquireGenerationLease("auram_cave_mask");
             var scope = IrisContext.open(engine, lease.sessionId(), null)) {
            var components = engine.getMantle().getRegisteredComponents();
            if (!components.get(ReservedFlag.CARVED).isEnabled()) {
                return EMPTY;
            }

            var complex = engine.getComplex();
            var copy = new CarvedCopy(engine);
            // LooseRock can follow a suspended piece into the surrounding eight chunks.
            // Each copy has its own radius-zero writer, including those across a chunk edge.
            var copies = new HashMap<Long, MantleChunk<Matter>>();
            MantleLooseRockComponent.Chunks chunks = (x, z) -> copies.computeIfAbsent(CacheKey.key(x, z),
                    key -> copy.read(complex, x, z, HeightBand.UNLIMITED, chunk -> chunk));
            var center = chunks.at(chunkX, chunkZ);
            if (components.get(ReservedFlag.LOOSE_ROCK).isEnabled()) {
                var waterCaves = complex.getHydrologyRuntime().waterCaves(chunkX, chunkZ,
                        MantleLooseRockComponent.WATER_CAVE_REACH);
                MantleLooseRockComponent.open(chunks, engine.getMinHeight(), engine.getHeight(), complex,
                        waterCaves, chunkX, chunkZ);
            }

            int lavaHeight = engine.getDimension().getCaveLavaHeight();
            BitSet openings = new BitSet();
            CaveTerrainSnapshot.capture(center, chunkX, chunkZ).forEachCell((x, y, z, cell, water) -> {
                if (y <= 0) return;
                // The bundled profile is dry. Liquid code 3 explicitly prevents default lava.
                if (water != null || NamedCaveFluid.holdsFluid(cell) || (cell.isAir() && y <= lavaHeight)) {
                    throw new IllegalStateException("Unexpected fluid in Auram's dry cave profile at chunk "
                            + chunkX + "," + chunkZ + " local " + x + "," + y + "," + z);
                }
                if (cell.isCavern()) openings.set(index(x, y, z));
            });
            return openings.isEmpty() ? EMPTY : new AuramCaveMask(engine.getMinHeight(), engine.getHeight(), openings);
        } catch (GenerationSessionException e) {
            throw new IllegalStateException("Cannot sample Iris caves at chunk " + chunkX + "," + chunkZ, e);
        }
    }

    public boolean contains(int localX, int worldY, int localZ) {
        int y = worldY - minY;
        return (localX | localZ) >>> 4 == 0 && y >= 0 && y < height && openings.get(index(localX, y, localZ));
    }

    private static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }
}
