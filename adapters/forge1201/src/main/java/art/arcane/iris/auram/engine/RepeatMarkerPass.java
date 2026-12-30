package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.InitialMarkerMatter.Receipt;
import art.arcane.iris.auram.engine.InitialMarkerPass.Site;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.runtime.BiomeEnvironment;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.MarkerSpot;
import art.arcane.iris.pack.value.IrisPosition;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.entity.IrisSpawner;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.math.Rarity;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterMarker;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;

/** Live marker groups on the gameplay owner, independent of native natural spawning. */
final class RepeatMarkerPass {
    record Population(int mobs, int spawnableChunks) {
        boolean allows(double target) {
            return mobs / (spawnableChunks + 1.0) * 1.28 <= target;
        }
    }

    interface World extends InitialMarkerPass.World {
        boolean hasPlayers();
        Population population();
        Iterator<ChunkPos> visibleChunks();
        int living(ChunkKey key, String category, int limit);
        int light(BlockPos feet);
        boolean trySpawnRepeat(BlockPos marked, BlockPos feet, IrisEntity entity, RNG rng, int ordinal);
    }

    private final Engine engine;
    private final Mantle<Matter> mantle;
    private final World world;
    private final InitialMarkerPass initial;
    private final RNG random;
    private final ChunkPos[] sample = new ChunkPos[64];
    private Iterator<ChunkPos> holders;
    private int seen;
    private int draws;
    private Scan scan;
    private long last;
    private boolean ticking;
    private boolean closed;
    private boolean reported;

    RepeatMarkerPass(Engine engine, World world, InitialMarkerPass initial) {
        this(engine, world, initial, RNG.r);
    }

    RepeatMarkerPass(Engine engine, World world, InitialMarkerPass initial, RNG random) {
        this.engine = engine;
        this.mantle = engine.getMantle().getMantle();
        this.world = world;
        this.initial = initial;
        this.random = random;
    }

    void close() {
        closed = true;
        reset();
    }

    void reset() {
        holders = null;
        seen = draws = 0;
        scan = null;
    }

    void tick(long now) {
        if (closed || ticking || !initial.current()) return;
        ticking = true;
        try {
            if (!world.enabled() || !world.hasPlayers()) {
                reset();
                return;
            }
            var settings = IrisSettings.get().getWorld();
            boolean start = holders == null && scan == null && draws == 0;
            if (start) {
                if (now - last < settings.getAsyncTickIntervalMS()) return;
                last = now;
            }
            var state = world.population();
            if (state == null || !state.allows(settings.getTargetSpawnEntitiesPerChunk())) {
                reset();
                return;
            }
            long began = System.nanoTime();
            if (start) {
                seen = 0;
                holders = world.visibleChunks();
            }
            if (holders != null && !sample(began)) return;
            // Draw with replacement. Retain the current draw while consuming its sites.
            for (int step = 0; step < 8 && !closed; step++) {
                if (scan == null) {
                    if (draws == 0) return;
                    draws--;
                    var pos = sample[random.nextInt(Math.min(seen, sample.length))];
                    scan = new Scan(new ChunkKey(pos.x, pos.z));
                }
                if (!advance(scan)) return;
                scan = null;
                reported = false;
                if (System.nanoTime() - began >= 1_500_000L) return;
            }
        } catch (RuntimeException | LinkageError failure) {
            // An insertion may already have occurred. Never restart an interrupted group.
            reset();
            if (!reported) IrisLogging.reportError("Iris repeat marker pass", failure);
            reported = true;
        } finally {
            ticking = false;
        }
    }

    // Algorithm R covers all ready holders, including chunks with no authored markers.
    private boolean sample(long began) {
        for (int probes = 0; probes < 1024 && holders.hasNext(); probes++) {
            var pos = holders.next();
            if (pos != null) {
                int index = seen++;
                int slot = index < sample.length ? index : random.nextInt(index + 1);
                if (slot < sample.length) sample[slot] = pos;
            }
            if ((probes & 127) == 127 && System.nanoTime() - began >= 1_500_000L) return false;
        }
        if (holders.hasNext()) return false;
        holders = null;
        draws = seen == 0 ? 0 : random.i(2, 12);
        return true;
    }

    private boolean safe(ChunkKey key) {
        return !closed && initial.idle(key) && world.hasPlayers() && world.safe(key.x(), key.z());
    }

    private boolean advance(Scan cursor) {
        var key = cursor.key;
        if (!safe(key) || !mantle.isChunkLoaded(key.x(), key.z())) return true;
        try (var pin = new InitialMarkerPass.Pin()) {
            if (!mantle.withLoadedChunk(key.x(), key.z(), pin)) return true;
            var chunk = pin.chunk;
            if (!chunk.isFlagged(MantleFlag.REAL)) return true;
            if (cursor.source == null) cursor.source = new WeakReference<>(chunk);
            else if (!cursor.source.refersTo(chunk)) return true;
            cursor.checkInitial(chunk);
            if (cursor.unclaimed) return true;
            if (cursor.section < chunk.sectionCount()) return false;
            if (cursor.sites.isEmpty() && !cursor.sections.isEmpty()) cursor.collect(chunk);
            // Pop before any callback. One group at most per tick, including failed groups.
            for (int i = 0; i < 8 && !cursor.sites.isEmpty(); i++) {
                var result = attempt(key, chunk, cursor.sites.removeFirst());
                if (result == Result.SKIP_CHUNK) return true;
                if (result == Result.GROUP) return false;
            }
            return cursor.sites.isEmpty() && cursor.sections.isEmpty();
        }
    }

    private enum Result { SKIP_SITE, SKIP_CHUNK, GROUP }

    private Result attempt(ChunkKey key, MantleChunk<Matter> chunk, Site site) {
        int x = (key.x() << 4) + site.x();
        int z = (key.z() << 4) + site.z();
        int y = engine.getMinHeight() + site.y();
        var marked = new BlockPos(x, y, z);
        if (y >= engine.getMaxHeight() || !safe(key) || world.pendingBreak(marked)) return Result.SKIP_SITE;
        NativeBlockState carrier;
        synchronized (chunk) {
            if (!site.retained(chunk)) return Result.SKIP_SITE;
            carrier = chunk.get(site.x(), site.y(), site.z(), NativeBlockState.class);
        }
        BiomeEnvironment environment;
        try {
            environment = world.environment(x, site.y(), z);
        } catch (SavedBiomeUnavailableException unavailable) {
            return unavailable.isLoading() ? Result.SKIP_CHUNK : Result.SKIP_SITE;
        }
        var marker = environment.data().getMarkerLoader().load(site.marker().getTag());
        if (marker == null) return Result.SKIP_SITE;
        var position = new IrisPosition(x, y, z);
        var spot = marker.isEmptyAbove() ? MarkerSpot.find(position, engine.getMaxHeight() - 1, world) : position;
        if (spot == null || marker.isRemoveOnChange() && carrier != null && !world.matches(marked, carrier)) {
            commit(key, chunk, site, marked, true);
            return Result.SKIP_SITE;
        }
        var choices = InitialMarkerPass.choices(marker, environment);
        if (choices.isEmpty()) return Result.SKIP_SITE;
        var rng = new RNG(random.nextLong());
        var spawner = choices.getRandom(rng);
        if (spawner == null || spawner.getSpawns().isEmpty()) return Result.SKIP_SITE;
        try (var ignored = engine.openBiomeEnvironmentScope(environment)) {
            var rows = spawner.getSpawns();
            var weighted = Rarity.expandWeighted(rows);
            var entry = (weighted.isEmpty() ? rows : weighted).getRandom(rng);
            if (entry == null || !spawner.canSpawn(engine, key.x(), key.z())) return Result.SKIP_SITE;
            var entity = entry.getRealEntity(engine);
            if (!supported(spawner, entity)) return Result.SKIP_SITE;
            String category = entity.spawnCategory();
            int limit = spawner.getMaxEntitiesPerChunk();
            if (limit <= 0 || !"monster".equals(category)) return Result.SKIP_SITE;
            int living = world.living(key, category, limit);
            int capacity = spawner.remainingCapacity(entity, Map.of(category, living));
            int count = Math.min(capacity, LootDraw.inclusive(rng, entry.getMinSpawns(), entry.getMaxSpawns()));
            if (count <= 0 || count > 2) return Result.SKIP_SITE;
            boolean remove = marker.shouldExhaust(EntitySpawnSeed.entity(rng.getSeed(), -1));
            if (!commit(key, chunk, site, marked, remove)) return Result.SKIP_SITE;
            var feet = new BlockPos(spot.getX(), spot.getY() + 1, spot.getZ());
            dispatch(key, marked, feet, spawner, entity, count, rng.getSeed());
            return Result.GROUP;
        }
    }

    // Only the seven stock repeat rows. Never turn a one-shot authored reward into a repeat.
    private static boolean supported(IrisSpawner spawner, IrisEntity entity) {
        if (entity == null || entity.getLoot() == null || entity.getLoot().getTables() == null
                || !entity.getLoot().getTables().isEmpty()) return false;
        String name = entity.getLoadKey();
        return switch (spawner.getLoadKey()) {
            case "black-tower/guard" -> "black-tower/guard".equals(name) || "buildings/skeleton-guard".equals(name);
            case "buildings/undead" -> "buildings/skeleton".equals(name) || "buildings/zombie".equals(name);
            case "jungle-pyramids/guard", "pyramids/husk", "sunken-palace/guard" -> spawner.getLoadKey().equals(name);
            default -> false;
        };
    }

    private boolean commit(ChunkKey key, MantleChunk<Matter> chunk, Site site, BlockPos marked, boolean remove) {
        if (!safe(key) || world.pendingBreak(marked)) return false;
        synchronized (chunk) {
            if (!chunk.isFlagged(MantleFlag.REAL) || !site.retained(chunk)) return false;
            if (remove) chunk.get(site.y() >> 4).getSlice(MatterMarker.class)
                    .set(site.x(), site.y() & 15, site.z(), null);
            return true;
        }
    }

    private void dispatch(ChunkKey key, BlockPos marked, BlockPos feet, IrisSpawner spawner, IrisEntity entity,
                          int count, long seed) {
        var light = spawner.getAllowedLightLevels();
        boolean success = false;
        try {
            for (int ordinal = 0; ordinal < count; ordinal++) {
                if (!safe(key) || world.pendingBreak(marked)) break;
                if (feet.getY() < engine.getMinHeight() || feet.getY() >= engine.getMaxHeight()) continue;
                if ((light.getMin() > 0 || light.getMax() < 15) && !light.contains(world.light(feet))) continue;
                if (entity.getSurface().isFluid() && !world.fluid(feet, entity)) continue;
                if (world.pendingBreak(marked)) break;
                if (world.trySpawnRepeat(marked, feet, entity, EntitySpawnSeed.entity(seed, ordinal), ordinal)) {
                    success = true;
                }
            }
        } finally {
            // Includes a partial success followed by a later native exception or cancellation.
            if (success) spawner.spawn(engine, key.x(), key.z());
        }
    }

    // Verify the initial barrier across all sections before admitting a single repeat, even
    // after a reopen. Keep only section indices and one section's sites in native iteration order.
    private static final class Scan {
        final ChunkKey key;
        final ArrayDeque<Integer> sections = new ArrayDeque<>();
        final ArrayDeque<Site> sites = new ArrayDeque<>();
        WeakReference<MantleChunk<Matter>> source;
        int section;
        boolean unclaimed;

        Scan(ChunkKey key) { this.key = key; }

        void checkInitial(MantleChunk<Matter> chunk) {
            int slices = 0;
            while (section < chunk.sectionCount() && slices < 8 && !unclaimed) {
                int index = section++;
                synchronized (chunk) {
                    var data = chunk.get(index);
                    if (data == null || !data.hasSlice(MatterMarker.class)) continue;
                    slices++;
                    data.getSlice(MatterMarker.class).iterateSync((x, y, z, marker) -> {
                        if (!authored(marker)) return;
                        if (chunk.get(x, (index << 4) + y, z, Receipt.class) != Receipt.ATTEMPTED) unclaimed = true;
                        if (sections.isEmpty() || sections.getLast() != index) sections.add(index);
                    });
                }
            }
        }

        void collect(MantleChunk<Matter> chunk) {
            int index = sections.removeFirst();
            synchronized (chunk) {
                var data = chunk.get(index);
                if (data == null || !data.hasSlice(MatterMarker.class)) return;
                data.getSlice(MatterMarker.class).iterateSync((x, y, z, marker) -> {
                    if (authored(marker)) sites.add(new Site(x, (index << 4) + y, z, marker));
                });
            }
        }

        private static boolean authored(MatterMarker marker) {
            return marker != null && !"cave_floor".equals(marker.getTag()) && !"cave_ceiling".equals(marker.getTag());
        }
    }
}
