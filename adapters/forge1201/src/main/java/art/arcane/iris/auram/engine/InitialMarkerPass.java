package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.InitialMarkerMatter.Receipt;
import art.arcane.iris.generation.runtime.BiomeEnvironment;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.MarkerSpot;
import art.arcane.iris.pack.value.IrisPosition;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.entity.IrisMarker;
import art.arcane.iris.world.entity.IrisSpawner;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.collection.KList;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.math.Rarity;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterMarker;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.ref.WeakReference;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/** Initial authored inhabitants only. Neither ambient completion nor live spawn cooldowns belong here. */
final class InitialMarkerPass {
    private static final int CAPACITY = 512;
    private static final int BATCH = 64;
    private static final int ATTEMPTS = 8;
    private final Thread owner = Thread.currentThread();
    private final LinkedHashMap<ChunkKey, Scan> queue = new LinkedHashMap<>();
    private final Engine engine;
    private final Mantle<Matter> mantle;
    private final World world;
    private final long session;
    private boolean ticking;
    private boolean closed;
    private boolean reported;

    interface World extends MarkerSpot.Space {
        boolean enabled();
        boolean loaded(int x, int z);
        default boolean safe(int cx, int cz) {
            if (!enabled()) return false;
            for (int x = cx - 1; x <= cx + 1; x++) for (int z = cz - 1; z <= cz + 1; z++) {
                if (!loaded(x, z)) return false;
            }
            return true;
        }

        void prefetch(ChunkKey key);
        void warm(ChunkKey key);
        BiomeEnvironment environment(int x, int relativeY, int z);
        BlockState getBlockState(BlockPos pos);
        boolean pendingBreak(BlockPos marker);
        boolean matches(BlockPos marker, NativeBlockState carrier);
        boolean fluid(BlockPos spawn, IrisEntity entity);
        void spawn(BlockPos marked, BlockPos spawn, IrisEntity entity, RNG rng, int ordinal);
    }

    InitialMarkerPass(Engine engine, World world) {
        this.engine = engine;
        this.mantle = engine.getMantle().getMantle();
        this.world = world;
        this.session = engine.getGenerationSessionId();
    }

    boolean current() {
        return !closed && Thread.currentThread() == owner && !engine.isShuttingDown() && !engine.hasFailed()
                && !engine.isStudio() && !engine.isPreview() && engine.getGenerationSessionId() == session
                && !mantle.isClosed() && engine.getMantle().getMantle() == mantle;
    }

    void close() {
        closed = true;
        queue.clear();
    }

    boolean idle(ChunkKey key) {
        return current() && !ticking && !queue.containsKey(key);
    }

    boolean acceptsDistant() {
        return queue.size() < 16;
    }

    void offer(ChunkKey key) {
        if (key != null && !ticking && current() && queue.size() < CAPACITY) queue.computeIfAbsent(key, Scan::new);
    }

    void tick() {
        if (ticking || !current() || !world.enabled()) return;
        ticking = true;
        try {
            long start = System.nanoTime();
            int left = Math.min(8, queue.size());
            while (left-- > 0) {
                var key = queue.keySet().iterator().next();
                var scan = queue.remove(key);
                boolean done;
                try {
                    done = advance(scan);
                    if (scan.attempted) reported = false;
                } catch (RuntimeException | LinkageError failure) {
                    if (!reported) IrisLogging.reportError("Iris initial marker at " + key, failure);
                    reported = true;
                    // Drop a failed hint. A future visit can recover only still-unclaimed sites.
                    done = true;
                }
                if (!current()) return;
                if (!done && queue.size() < CAPACITY) queue.putIfAbsent(key, scan);
                // One group per tick, even when all native attempts are vetoed.
                if (scan.attempted || System.nanoTime() - start >= 1_500_000L || !world.enabled()) return;
            }
        } finally {
            ticking = false;
        }
    }

    private boolean safe(ChunkKey key) {
        return current() && world.safe(key.x(), key.z());
    }

    private boolean advance(Scan scan) {
        scan.attempted = false;
        ChunkKey key = scan.key;
        if (!safe(key)) return true; // A later player/forced hint will rediscover the chunk.
        if (!mantle.isChunkLoaded(key.x(), key.z())) {
            world.prefetch(key);
            return ++scan.coldTries >= 8;
        }
        try (var pin = new Pin()) {
            if (!mantle.withLoadedChunk(key.x(), key.z(), pin)) return ++scan.coldTries >= 8;
            scan.coldTries = 0;
            var chunk = pin.chunk;
            if (!eligible(chunk)) return true;
            // Never combine a partial snapshot or continue a group across regeneration.
            if (scan.source == null) scan.source = new WeakReference<>(chunk);
            else if (!scan.source.refersTo(chunk)) return true;
            if (scan.group != null) {
                dispatch(scan, chunk);
            } else {
                if (!scan.collect(chunk)) return false;
                var site = scan.sites.isEmpty() ? null : scan.sites.first();
                if (site == null) return true;
                if (!resolve(scan, chunk, site)) return false;
                scan.after = scan.sites.pollFirst();
            }
            if (!scan.sites.isEmpty() || scan.group != null) return false;
            if (!scan.more) return true;
            scan.section = 0;
            scan.more = false;
            return false;
        }
    }

    private static boolean eligible(MantleChunk<Matter> chunk) {
        return chunk.isFlagged(MantleFlag.REAL) && !chunk.isFlagged(MantleFlag.INITIAL_SPAWNED_MARKER);
    }

    private boolean resolve(Scan scan, MantleChunk<Matter> chunk, Site site) {
        NativeBlockState carrier;
        synchronized (chunk) {
            if (!site.pending(chunk)) return true;
            carrier = chunk.get(site.x, site.y, site.z, NativeBlockState.class);
        }
        int x = (scan.key.x() << 4) + site.x;
        int z = (scan.key.z() << 4) + site.z;
        int y = engine.getMinHeight() + site.y;
        if (y >= engine.getMaxHeight()) return true;
        BlockPos marked = new BlockPos(x, y, z);
        if (world.pendingBreak(marked)) return true;
        BiomeEnvironment environment;
        try {
            environment = world.environment(x, site.y, z);
        } catch (SavedBiomeUnavailableException unavailable) {
            return !unavailable.isLoading();
        }
        IrisMarker marker = environment.data().getMarkerLoader().load(site.marker.getTag());
        if (marker == null) return true;
        IrisPosition position = new IrisPosition(x, y, z);
        IrisPosition spot = marker.isEmptyAbove()
                ? MarkerSpot.find(position, engine.getMaxHeight() - 1, world) : position;
        if (spot == null || marker.isRemoveOnChange() && carrier != null && !world.matches(marked, carrier)) {
            if (!world.pendingBreak(marked) && safe(scan.key)) site.commit(chunk, true, false);
            return true;
        }

        RNG rng = EntitySpawnSeed.marker(engine.getSeedManager().getEntity(), x, y, z);
        IrisSpawner spawner = choose(marker, environment, rng);
        if (spawner == null || spawner.getInitialSpawns().isEmpty()) return true;
        try (var ignored = engine.openBiomeEnvironmentScope(environment)) {
            var entries = spawner.getInitialSpawns();
            var weighted = Rarity.expandWeighted(entries);
            var entry = (weighted.isEmpty() ? entries : weighted).getRandom(rng);
            if (entry == null || spawner.isCompatExcluded()) return true;
            IrisEntity entity = entry.getRealEntity(engine);
            if (entity == null) return true;
            int count = LootDraw.inclusive(rng, entry.getMinSpawns(), entry.getMaxSpawns());
            if (count <= 0) return true;
            BlockPos spawn = new BlockPos(spot.getX(), spot.getY() + 1, spot.getZ());
            boolean exhaust = marker.shouldExhaust(EntitySpawnSeed.entity(rng.getSeed(), -1));
            if (!safe(scan.key) || world.pendingBreak(marked) || !site.commit(chunk, exhaust, true)) return true;
            scan.group = new Group(environment, marked, spawn, entity, rng.getSeed(), count, exhaust ? null : site);
            scan.ordinal = 0;
        }
        dispatch(scan, chunk);
        return true;
    }

    static IrisSpawner choose(IrisMarker marker, BiomeEnvironment environment, RNG rng) {
        var choices = choices(marker, environment);
        choices.sort(Comparator.comparing(IrisSpawner::getLoadKey, Comparator.nullsFirst(Comparator.naturalOrder())));
        return choices.isEmpty() ? null : choices.getRandom(rng);
    }

    // Repeats preserve author order. Only the deterministic initial pick sorts these.
    static KList<IrisSpawner> choices(IrisMarker marker, BiomeEnvironment environment) {
        var choices = new KList<IrisSpawner>();
        var seen = new HashSet<IrisSpawner>();
        for (String key : marker.getSpawners()) {
            var spawner = environment.data().getSpawnerLoader().load(key);
            if (spawner == null) {
                IrisLogging.error("Cannot load spawner: " + key + " for marker " + marker.getLoadKey());
            } else if (!spawner.isCompatExcluded() && seen.add(spawner)) {
                choices.add(spawner);
            }
        }
        return choices;
    }

    private void dispatch(Scan scan, MantleChunk<Matter> chunk) {
        Group group = scan.group;
        // A retained marker may have been invalidated between ticks, after the journal
        // already cleared. Its attempted group can never be claimed a second time.
        if (group.retained != null) {
            synchronized (chunk) {
                if (!group.retained.present(chunk)) {
                    scan.group = null;
                    return;
                }
            }
        }
        scan.attempted = true;
        try (var ignored = engine.openBiomeEnvironmentScope(group.environment)) {
            int left = ATTEMPTS;
            while (scan.ordinal < group.count && left-- > 0) {
                if (!safe(scan.key) || world.pendingBreak(group.marked)) return;
                int ordinal = scan.ordinal++;
                if (group.spawn.getY() < engine.getMinHeight() || group.spawn.getY() >= engine.getMaxHeight()) continue;
                if (group.entity.getSurface().isFluid() && !world.fluid(group.spawn, group.entity)) continue;
                world.spawn(group.marked, group.spawn, group.entity, EntitySpawnSeed.entity(group.seed, ordinal), ordinal);
            }
            if (scan.ordinal == group.count) scan.group = null;
        }
    }

    private record Group(BiomeEnvironment environment, BlockPos marked, BlockPos spawn, IrisEntity entity,
                         long seed, int count, Site retained) {}

    record Site(int x, int y, int z, MatterMarker marker) {
        private static final Comparator<Site> ORDER = Comparator.comparingInt(Site::x)
                .thenComparingInt(Site::y).thenComparingInt(Site::z);

        // Caller holds the chunk monitor. Compare again after resolving the environment and live blocks.
        boolean present(MantleChunk<Matter> chunk) {
            return marker.equals(chunk.get(x, y, z, MatterMarker.class));
        }

        boolean pending(MantleChunk<Matter> chunk) {
            return present(chunk) && chunk.get(x, y, z, Receipt.class) == null;
        }

        boolean retained(MantleChunk<Matter> chunk) {
            return present(chunk) && chunk.get(x, y, z, Receipt.class) == Receipt.ATTEMPTED;
        }

        boolean commit(MantleChunk<Matter> chunk, boolean remove, boolean attempted) {
            synchronized (chunk) {
                if (!eligible(chunk) || !pending(chunk)) return false;
                Matter section = chunk.get(y >> 4);
                if (attempted) section.slice(Receipt.class).set(x, y & 15, z, Receipt.ATTEMPTED);
                if (remove) section.getSlice(MatterMarker.class).set(x, y & 15, z, null);
                return true;
            }
        }
    }

    /** Keep a bounded XYZ prefix across all sections. Dense chunks resume after the previous prefix. */
    private static final class Scan {
        final ChunkKey key;
        final TreeSet<Site> sites = new TreeSet<>(Site.ORDER);
        WeakReference<MantleChunk<Matter>> source;
        int coldTries;
        int section;
        Site after;
        boolean more;
        Group group;
        int ordinal;
        boolean attempted;

        Scan(ChunkKey key) { this.key = key; }

        boolean collect(MantleChunk<Matter> chunk) {
            int slices = 0;
            while (section < chunk.sectionCount() && slices < 8) {
                int index = section++;
                synchronized (chunk) {
                    Matter data = chunk.get(index);
                    if (data == null || !data.hasSlice(MatterMarker.class)) continue;
                    slices++;
                    data.getSlice(MatterMarker.class).iterateSync((x, y, z, marker) -> {
                        if (marker == null || "cave_floor".equals(marker.getTag())
                                || "cave_ceiling".equals(marker.getTag())) return;
                        Site site = new Site(x, (index << 4) + y, z, marker);
                        if (after != null && Site.ORDER.compare(site, after) <= 0) return;
                        if (chunk.get(site.x, site.y, site.z, Receipt.class) != null) return;
                        if (sites.size() == BATCH) {
                            more = true;
                            if (Site.ORDER.compare(site, sites.last()) >= 0) return;
                            sites.pollLast();
                        }
                        sites.add(site);
                    });
                }
            }
            return section == chunk.sectionCount();
        }
    }

    // Only retain the use reference during this step. Native callbacks run outside both locks.
    static final class Pin implements Predicate<MantleChunk<Matter>>, AutoCloseable {
        MantleChunk<Matter> chunk;
        @Override public boolean test(MantleChunk<Matter> chunk) {
            this.chunk = chunk.use();
            return true;
        }
        @Override public void close() {
            if (chunk != null) chunk.release();
        }
    }
}
