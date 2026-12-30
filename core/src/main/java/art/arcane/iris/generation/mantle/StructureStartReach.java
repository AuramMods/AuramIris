package art.arcane.iris.generation.mantle;

import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.GenerationFailures;
import art.arcane.iris.generation.runtime.GenerationMeter;
import art.arcane.iris.generation.runtime.WorkAhead;
import art.arcane.iris.generation.stream.ProvisionalAnswerException;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import art.arcane.iris.structure.placement.IrisStructurePlacement;
import art.arcane.iris.structure.placement.StructurePlacementGrid;
import art.arcane.iris.structure.placement.StructurePlacementScope;
import art.arcane.volmlib.util.cache.CacheKey;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * The structure starts of an engine and the chunks each of them touches, read off the placement grids. Where a start
 * counts is up to its biome and the ground it finds, which takes the rivers around it, so both are worked out only once a
 * chunk that start could reach asks.
 */
final class StructureStartReach {
    private static final int AREA_BITS = 4;
    private static final int AREA_MASK = (1 << AREA_BITS) - 1;
    private static final long MAXIMUM_AREAS = 16_384L;

    private static final Comparator<StructureStart> ORDER = Comparator.comparingInt(StructureStart::chunkX).thenComparingInt(StructureStart::chunkZ)
            .thenComparingInt(start -> start.key().ordinal());

    private final Engine engine;
    private final int revision;
    private final long seed;
    private final ToIntFunction<IrisStructurePlacement> blocks;
    private final FallbackReach fallback;
    private final Footprints footprints;
    private final List<IrisStructurePlacement> placements = new ArrayList<>();
    private final Cache<Long, Start[]> areas = Caffeine.newBuilder().maximumSize(MAXIMUM_AREAS).build();
    private final int maximumChunks;

    StructureStartReach(Engine engine, int revision, Collection<IrisStructurePlacement> placements,
                        ToIntFunction<IrisStructurePlacement> blocks, Footprints footprints) {
        this(engine, revision, placements, blocks, (placement, x, z) -> null, footprints);
    }

    /**
     * @param blocks     how far from its start a placement can reach at most
     * @param fallback   what a later spot can reach without settling the earlier ones
     * @param footprints what a start really touches
     */
    StructureStartReach(Engine engine, int revision, Collection<IrisStructurePlacement> placements,
                        ToIntFunction<IrisStructurePlacement> blocks, FallbackReach fallback, Footprints footprints) {
        this.engine = engine;
        this.revision = revision;
        this.seed = engine.getSeedManager().getMantle();
        this.blocks = blocks;
        this.fallback = fallback;
        this.footprints = footprints;
        int maximum = 0;
        for (IrisStructurePlacement placement : placements) {
            int chunks = chunks(placement);
            if (chunks > 0) {
                this.placements.add(placement);
                maximum = Math.max(maximum, chunks);
            }
        }
        this.maximumChunks = maximum;
    }

    int revision() {
        return revision;
    }

    /** The structures that may have a block in the chunk, always in the same order. */
    List<StructureStart> building(int chunkX, int chunkZ) {
        ChunkArea chunk = ChunkArea.around(chunkX, chunkZ, 0);
        planTogether(chunk);
        List<StructureStart> found = new ArrayList<>();
        forEachStart(chunk, start -> {
            if (!mayTouch(start, chunk)) {
                return;
            }
            List<Site> sites = start.sites;
            // Without a final answer the structure decides itself what it has in the chunk.
            for (Site site : sites == null ? sites(start, placementsAt(start)) : sites) {
                if (sites == null || site.footprint.blocks().contains(chunkX, chunkZ)) {
                    found.add(site.start);
                }
            }
        });
        found.sort(ORDER);
        return found;
    }

    /** The lowest world height a start that may touch the chunk builds at: {@link Integer#MAX_VALUE} without one, {@link Integer#MIN_VALUE} when unknown. */
    int lowestTouching(int chunkX, int chunkZ) {
        ChunkArea chunk = ChunkArea.around(chunkX, chunkZ, 0);
        planTogether(chunk);
        int[] lowest = {Integer.MAX_VALUE};
        forEachStart(chunk, start -> {
            if (mayTouch(start, chunk)) {
                lowest[0] = Math.min(lowest[0], lowestY(start));
            }
        });
        return lowest[0];
    }

    private static int lowestY(Start start) {
        List<Site> sites = start.sites;
        return sites == null ? Integer.MIN_VALUE : sites.stream().mapToInt(site -> site.footprint.lowestY()).min().orElse(Integer.MAX_VALUE);
    }

    /** Finds out what every start touches that could reach one of the chunks, before they ask. */
    void plan(ChunkArea chunks, Consumer<Runnable> unknown) {
        forEachStart(chunks, start -> {
            if (start.sites == null) {
                unknown.accept(() -> start.lookAt(() -> widest(start, chunks)));
            }
        });
    }

    /** Finds out what the starts near the chunk touch. That takes long for a town, and nothing waits for the others. */
    private void planTogether(ChunkArea chunk) {
        List<Runnable> unknown = new ArrayList<>();
        plan(chunk, unknown::add);
        WorkAhead.find(engine, unknown);
    }

    /** Every start of the grids whose placements could reach one of the chunks. */
    private void forEachStart(ChunkArea chunks, Consumer<Start> consumer) {
        if (placements.isEmpty()) {
            return;
        }
        for (int areaX = (chunks.minX() - maximumChunks) >> AREA_BITS; areaX <= (chunks.maxX() + maximumChunks) >> AREA_BITS; areaX++) {
            for (int areaZ = (chunks.minZ() - maximumChunks) >> AREA_BITS; areaZ <= (chunks.maxZ() + maximumChunks) >> AREA_BITS; areaZ++) {
                for (Start start : areas.get(CacheKey.key(areaX, areaZ), this::scan)) {
                    if (start.possible.overlaps(chunks) && start.couldReach(chunks)) {
                        consumer.accept(start);
                    }
                }
            }
        }
    }

    private Start[] scan(long area) {
        int minX = CacheKey.keyX(area) << AREA_BITS;
        int minZ = CacheKey.keyZ(area) << AREA_BITS;
        Long2IntOpenHashMap found = new Long2IntOpenHashMap();
        for (IrisStructurePlacement placement : placements) {
            int chunks = chunks(placement);
            StructurePlacementGrid.forEachStart(placement, minX, minZ, minX | AREA_MASK, minZ | AREA_MASK, seed,
                    (chunkX, chunkZ) -> found.mergeInt(CacheKey.key(chunkX, chunkZ), chunks, Math::max));
        }
        Start[] starts = new Start[found.size()];
        int index = 0;
        for (Long2IntMap.Entry entry : found.long2IntEntrySet()) {
            starts[index++] = new Start(CacheKey.keyX(entry.getLongKey()), CacheKey.keyZ(entry.getLongKey()), entry.getIntValue());
        }
        return starts;
    }

    private boolean mayTouch(Start start, ChunkArea chunk) {
        ChunkArea widest = widest(start, chunk);
        return widest != null && widest.overlaps(chunk);
    }

    /** The most the start may touch, null when it touches nothing. */
    private ChunkArea widest(Start start, ChunkArea query) {
        if (start.sites == null) {
            // A queued task may have been overtaken by another query for this start.
            ChunkArea bound = start.drawn;
            if (bound != null && !bound.overlaps(query)) {
                return bound;
            }
            boolean own = start.beginLook();
            long revision = ProvisionalSampling.revision();
            int reach = start.possible.maxX() - start.chunkX;
            try (GenerationMeter.Section ignored = GenerationMeter.plan(GenerationMeter.Stage.STRUCTURE_PLANS, start.chunkX, start.chunkZ, reach)) {
                List<IrisStructurePlacement> candidates = placementsAt(start);
                // Several placements share a union and its lowest Y. Keep their ordering and resolve them together.
                if (candidates.size() == 1 && bound == null && !query.contains(start.chunkX, start.chunkZ)
                        && revision == ProvisionalSampling.revision()) {
                    ChunkArea drawn = fallbackReach(candidates.getFirst(), start);
                    if (drawn != null && !drawn.overlaps(query) && revision == ProvisionalSampling.revision()) {
                        // Only the absolute bound is reusable. A closer query must still decide which spot wins.
                        start.drawn = drawn;
                        return drawn;
                    }
                }
                List<Site> sites = sites(start, candidates);
                if (revision != ProvisionalSampling.revision()) {
                    return start.possible;
                }
                start.sites = sites;
            } catch (ProvisionalAnswerException notFinal) {
                return start.possible;
            } finally {
                if (own) {
                    start.endLook();
                }
            }
        }
        return start.sites.stream().map(site -> site.footprint.widest()).reduce(ChunkArea::union).orElse(null);
    }

    private ChunkArea fallbackReach(IrisStructurePlacement placement, Start start) {
        try {
            return fallback.of(placement, start.chunkX, start.chunkZ);
        } catch (RuntimeException failure) {
            GenerationFailures.rethrowEngineFailure(failure);
            return null;
        }
    }

    private List<IrisStructurePlacement> placementsAt(Start start) {
        return StructurePlacementScope.startsAt(engine, start.chunkX, start.chunkZ, candidate -> chunks(candidate) > 0);
    }

    private List<Site> sites(Start start, List<IrisStructurePlacement> candidates) {
        List<Site> found = new ArrayList<>();
        int ordinal = 0;
        for (IrisStructurePlacement placement : candidates) {
            StructureStart own = StructureStart.of(start.chunkX, start.chunkZ, ordinal++, placement);
            Footprint footprint = footprints.of(placement, start.chunkX, start.chunkZ,
                    ChunkArea.around(start.chunkX, start.chunkZ, chunks(placement)));
            if (footprint != null) {
                found.add(new Site(own, footprint));
            }
        }
        return List.copyOf(found);
    }

    private int chunks(IrisStructurePlacement placement) {
        return placement.getDistribution() == null ? 0 : Math.ceilDiv(blocks.applyAsInt(placement), 16);
    }

    @FunctionalInterface
    interface FallbackReach {
        /** A conservative bound in world chunks, or null when only the full planner can answer. */
        ChunkArea of(IrisStructurePlacement placement, int chunkX, int chunkZ);
    }

    @FunctionalInterface
    interface Footprints {
        /**
         * What the placement touches when it starts in the chunk, null for nothing.
         *
         * @param possible all it could reach, whatever it draws
         */
        Footprint of(IrisStructurePlacement placement, int chunkX, int chunkZ, ChunkArea possible);
    }

    @FunctionalInterface
    interface Footprint {
        /** At least all chunks a structure reads, writes or clears something in, known without another look at the terrain. */
        ChunkArea widest();

        /** The chunks the structure itself has blocks in. They all lie in the widest area. */
        default ChunkArea blocks() {
            return widest();
        }

        /** The lowest world height it builds at, {@link Integer#MIN_VALUE} when only its blocks tell. */
        default int lowestY() {
            return Integer.MIN_VALUE;
        }

        static Footprint of(ChunkArea area) {
            return () -> area;
        }
    }

    /** What one placement starts in a chunk. */
    private record Site(StructureStart start, Footprint footprint) {
    }

    private static final class Start {
        private final int chunkX;
        private final int chunkZ;
        private final ChunkArea possible;
        private volatile ChunkArea drawn;
        private volatile List<Site> sites;
        private final AtomicBoolean looking = new AtomicBoolean();

        private Start(int chunkX, int chunkZ, int possibleChunks) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.possible = ChunkArea.around(chunkX, chunkZ, possibleChunks);
        }

        private boolean couldReach(ChunkArea chunks) {
            ChunkArea bound = drawn;
            return bound == null || sites != null || bound.overlaps(chunks);
        }

        /** Asks the question unless another thread is at the start, which leaves this one free for the next start. */
        private void lookAt(Runnable question) {
            if (beginLook()) {
                try {
                    question.run();
                } finally {
                    endLook();
                }
            }
        }

        /** False when another look at the start has not ended yet. */
        private boolean beginLook() {
            return looking.compareAndSet(false, true);
        }

        private void endLook() {
            looking.set(false);
        }
    }
}
