package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.ForgeWorldManager.TileDemand;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.mantle.CustomBlockOwnership;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.integration.Identifier;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.iris.world.storage.matter.TileWrapper;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import art.arcane.volmlib.util.matter.MatterUpdate;

import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Per-level, server-thread consumer. Only coordinates and resumable scans live between ticks. */
public final class DeferredChunkWriteProcessor implements AutoCloseable {
    private static final int CAPACITY = 4096;
    private static final int REFRESH_TICKS = 60;
    private final Thread owner = Thread.currentThread();
    private final Engine engine;
    private final NativeWorld world;
    private final Callbacks callbacks;
    private final Mantle<Matter> mantle;
    private final LinkedHashMap<ChunkKey, DeferredMantlePass> queue = new LinkedHashMap<>();
    private final Set<ChunkKey> players = new LinkedHashSet<>();
    private final Set<ChunkKey> forced = new LinkedHashSet<>();
    // A generated block can be stamped even when it had no authored tile payload.
    // Remember completed tile passes only while the player window still contains them.
    private final Set<ChunkKey> settledTiles = new LinkedHashSet<>();
    private final EnumMap<TileDemand, ChunkKey> requestedTiles = new EnumMap<>(TileDemand.class);
    private int refresh;
    private boolean ticking;
    private boolean closed;

    private DeferredChunkWriteProcessor(Engine engine, NativeWorld world, Callbacks callbacks) {
        this.engine = Objects.requireNonNull(engine);
        this.world = Objects.requireNonNull(world);
        this.callbacks = Objects.requireNonNull(callbacks);
        if (engine.isShuttingDown() || engine.hasFailed() || !engine.getPlatformHooks().isMainThread()
                || engine.isPreview() || engine.isStudio() || engine.getWorld().platformWorld() != world
                || world.nativeHandle() == null) {
            throw new IllegalStateException("Deferred writes require the active Iris world on its owner");
        }
        if (engine.getMinHeight() != world.minHeight() || engine.getMaxHeight() != world.maxHeight()) {
            throw new IllegalArgumentException("Iris and the attached level have different vertical bounds");
        }
        mantle = engine.getMantle().getMantle();
        if (mantle.isClosed()) throw new IllegalStateException("Closed Iris mantle");
    }

    public static DeferredChunkWriteProcessor open(Engine engine, NativeWorld world, Callbacks callbacks) {
        return new DeferredChunkWriteProcessor(engine, world, callbacks);
    }

    /** The full current set, expressed in chunk coordinates. Shared areas survive departures. */
    public void setPlayers(Collection<ChunkKey> positions) {
        requireOpen();
        var areas = new LinkedHashSet<ChunkKey>();
        for (ChunkKey center : positions) {
            areas.add(center);
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                areas.add(new ChunkKey(center.x() + dx, center.z() + dz));
            }
        }
        replace(players, areas, forced);
        settledTiles.retainAll(areas);
    }

    public void setForcedChunks(Collection<ChunkKey> positions) {
        requireOpen();
        replace(forced, new LinkedHashSet<>(positions), players);
    }

    private void replace(Set<ChunkKey> current, Set<ChunkKey> incoming, Set<ChunkKey> other) {
        for (ChunkKey old : current) {
            if (!incoming.contains(old) && !other.contains(old)) queue.remove(old);
        }
        for (ChunkKey key : incoming) {
            if (!current.contains(key)) offer(key);
        }
        current.clear();
        current.addAll(incoming);
    }

    /** A one-shot arrival hint. Use setPlayers for sustained interests and departures. */
    public void playerChanged(int chunkX, int chunkZ) {
        enqueue(chunkX, chunkZ);
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            enqueue(chunkX + dx, chunkZ + dz);
        }
    }

    public void forcedChunkChanged(int chunkX, int chunkZ, boolean active) {
        requireOpen();
        ChunkKey key = new ChunkKey(chunkX, chunkZ);
        if (active) {
            forced.add(key);
            offer(key);
        } else if (forced.remove(key) && !players.contains(key)) {
            queue.remove(key);
        }
    }

    public void enqueue(int chunkX, int chunkZ) {
        requireOpen();
        offer(new ChunkKey(chunkX, chunkZ));
    }

    boolean needsTileProbe(ChunkKey key) {
        return players.contains(key) && !settledTiles.contains(key);
    }

    // A cold request may take several ticks. Give the newly resident chunk one turn before
    // the rotating backlog, within the normal per-tick budget and all the usual write guards.
    void requestTileConfig(int x, int z, ForgeWorldManager manager, TileDemand demand) {
        requireOpen();
        var key = new ChunkKey(x, z);
        if (!available() || !IrisSettings.get().getWorld().isPostLoadBlockUpdates() || !ready(key)) return;
        offer(key);
        if (!mantle.isChunkLoaded(x, z) && manager.warmTile(mantle, x, z, demand)) {
            requestedTiles.put(demand, key);
        }
    }

    private void offer(ChunkKey key) {
        if (queue.containsKey(key)) return;
        // This is a bounded set of hints. Eviction never acknowledges a mantle record or flag.
        if (queue.size() == CAPACITY) queue.remove(queue.keySet().iterator().next());
        queue.put(key, new DeferredMantlePass(engine, world, callbacks, key));
    }

    public int queuedChunks() {
        requireOwner();
        return queue.size();
    }

    /** At most one attempt per queued coordinate per tick, even after a callback failure. */
    public TickReport tick(int budget) {
        requireOpen();
        if (ticking) throw new IllegalStateException("Recursive deferred tick");
        if (!available()) return new TickReport(0, 0, queue.size(), 0, true);
        var idle = new TickReport(0, 0, queue.size(), 0, false);
        if (budget <= 0 || !IrisSettings.get().getWorld().isPostLoadBlockUpdates()) return idle;
        return EngineLifecycleTasks.call(engine, "auram_deferred_writes", () -> advance(budget), idle);
    }

    private TickReport advance(int budget) {
        if (engine.getMantle().getMantle() != mantle) return new TickReport(0, 0, queue.size(), 0, true);
        if (++refresh >= REFRESH_TICKS) {
            refresh = 0;
            players.forEach(this::offer);
            forced.forEach(this::offer);
        }
        int inspected = 0;
        int completed = 0;
        int failures = 0;
        ticking = true;
        try {
            // Snapshot only the bounded prefix. Reentrant player changes may remove or append keys.
            var keys = queue.keySet().stream();
            var hall = takeResident(TileDemand.HALL);
            var request = hall != null ? hall : takeResident(TileDemand.PASSIVE);
            if (request != null) keys = Stream.concat(Stream.of(request), keys.filter(key -> !key.equals(request)));
            var batch = keys.limit(budget).toList();
            for (var key : batch) {
                if (!available()) break;
                var pass = queue.remove(key);
                if (pass == null) continue;
                inspected++;
                try {
                    if (process(key, pass)) {
                        completed++;
                        continue;
                    }
                } catch (Exception | LinkageError failure) {
                    if (!(failure instanceof SavedBiomeUnavailableException pending
                            && pending.isLoading() && failure.getSuppressed().length == 0)) {
                        failures++;
                        pass.report(failure);
                    }
                }
                if (!closed && queue.size() < CAPACITY) queue.putIfAbsent(key, pass);
            }
        } finally {
            ticking = false;
        }
        return new TickReport(inspected, completed, queue.size(), failures, !available());
    }

    // A passive probe can arrive between a completed Hall read and this owner tick.
    private ChunkKey takeResident(TileDemand demand) {
        var key = requestedTiles.get(demand);
        if (key == null) return null;
        if (!queue.containsKey(key)) requestedTiles.remove(demand);
        else if (mantle.isChunkLoaded(key.x(), key.z())) return requestedTiles.remove(demand);
        return null;
    }

    private boolean ready(ChunkKey key) {
        if (forced.contains(key) && !players.contains(key)
                && engine.getPlatformHooks().isPregeneratorActive(engine)) return false;
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            if (!world.isChunkLoaded(key.x() + dx, key.z() + dz)) return false;
        }
        return true;
    }

    private boolean process(ChunkKey key, DeferredMantlePass pass) throws Exception {
        if (!ready(key)) return false;
        try (var pin = new Pin()) {
            if (!mantle.withLoadedChunk(key.x(), key.z(), pin)) return false;
            boolean complete = pass.run(pin.chunk);
            if (players.contains(key)) {
                if (complete || pin.chunk.isFlagged(MantleFlag.TILE)) settledTiles.add(key);
                else settledTiles.remove(key);
            }
            return complete;
        }
    }

    /**
     * Cancel this open while a target or its cross-chunk storage neighbor has outstanding work.
     * Queue the work for a normal tick. An unrelated deferred provider need not lock a whole chunk.
     */
    public boolean awaitsLoot(NativeBlockPoint position) {
        requireOpen();
        if (!available()) return true;
        if (!IrisSettings.get().getWorld().isPostLoadBlockUpdates()) return false;
        if (!inBounds(position) || !loaded(position)) return true;
        return EngineLifecycleTasks.call(engine, "auram_pending_loot", () -> pendingStorage(position), true);
    }

    private boolean pendingStorage(NativeBlockPoint position) {
        if (engine.getMantle().getMantle() != mantle) return true;
        if (!storage(position)) return false;
        boolean wait = pending(position);
        for (int axis : new int[]{-1, 1}) {
            wait |= adjacent(position.offset(axis, 0, 0));
            wait |= adjacent(position.offset(0, 0, axis));
        }
        return wait;
    }

    private boolean adjacent(NativeBlockPoint next) {
        return !loaded(next) || storage(next) && pending(next);
    }

    private boolean storage(NativeBlockPoint p) {
        return callbacks.hooks().isStorageChest(world.getBlock(p.x(), p.y(), p.z()));
    }

    private boolean pending(NativeBlockPoint p) {
        int cx = p.x() >> 4;
        int cz = p.z() >> 4;
        int x = p.x() & 15;
        int y = p.y() - world.minHeight();
        int z = p.z() & 15;
        boolean ready = mantle.withLoadedChunk(cx, cz, chunk -> {
            MatterUpdate update = chunk.get(x, y, z, MatterUpdate.class);
            return chunk.get(x, y, z, TileWrapper.class) == null && chunk.get(x, y, z, Identifier.class) == null
                    && (update == null || !update.isUpdate());
        });
        if (!ready) enqueue(cx, cz);
        return !ready;
    }

    /** Invalidate an actual replacement, including a player placing the same material again. */
    public boolean invalidate(NativeBlockPoint position) {
        requireOpen();
        if (!available() || !inBounds(position) || !loaded(position)) return false;
        int cx = position.x() >> 4;
        int cz = position.z() >> 4;
        int y = position.y() - world.minHeight();
        boolean changed = EngineLifecycleTasks.call(engine, "auram_invalidate_placement", () ->
                engine.getMantle().getMantle() == mantle && mantle.withLoadedChunk(cx, cz, chunk -> {
                    DeferredMantlePass.invalidate(chunk, position.x() & 15, y, position.z() & 15);
                    return true;
                }), false);
        enqueue(cx, cz);
        return changed;
    }

    private boolean loaded(NativeBlockPoint p) {
        return world.isChunkLoaded(p.x() >> 4, p.z() >> 4);
    }

    private boolean inBounds(NativeBlockPoint p) {
        return p.y() >= world.minHeight() && p.y() < world.maxHeight();
    }

    private boolean available() {
        return !closed && !engine.isShuttingDown() && !engine.hasFailed() && !mantle.isClosed()
                && engine.getWorld().platformWorld() == world && world.nativeHandle() != null;
    }

    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Deferred writes require the owner");
    }

    private void requireOpen() {
        requireOwner();
        if (closed) throw new IllegalStateException("Deferred chunk writer is closed");
    }

    @Override
    public void close() {
        requireOwner();
        if (closed) return;
        if (ticking) throw new IllegalStateException("Close deferred writes after the current tick");
        closed = true;
        queue.clear();
        players.clear();
        settledTiles.clear();
        requestedTiles.clear();
        forced.clear();
    }

    // withLoadedChunk holds the region lock and chunk monitor. Only take a use reference inside it.
    // Never call an arbitrary provider, a level method or a second mantle lookup under that lock.
    private static final class Pin implements Predicate<MantleChunk<Matter>>, AutoCloseable {
        private MantleChunk<Matter> chunk;

        @Override public boolean test(MantleChunk<Matter> resident) {
            chunk = resident.use();
            return true;
        }

        @Override public void close() {
            if (chunk != null) chunk.release();
        }
    }

    public enum ApplyResult {
        APPLIED,
        DEFERRED
    }

    public enum UpdateCause {
        EXPOSED_CAVERN,
        MATTER_UPDATE
    }

    public record ChunkKey(int x, int z) {
    }

    public record TickReport(int inspected, int completed, int queued, int failures, boolean closed) {
    }

    public record TileRequest(Engine engine, NativeWorld world, MantleChunk<Matter> chunk,
                              NativeBlockPoint position, NativeBlockState state, TileData tile) {
    }

    public record CustomRequest(Engine engine, NativeWorld world, MantleChunk<Matter> chunk,
                                NativeBlockPoint position, NativeBlockState state, Identifier identifier,
                                CustomBlockOwnership existingOwnership) {
    }

    public record CustomResult(boolean complete, CustomBlockOwnership.Entry ownership) {
        public CustomResult {
            if (!complete && ownership != null) {
                throw new IllegalArgumentException("Deferred custom content cannot claim ownership");
            }
        }

        public static CustomResult deferred() {
            return new CustomResult(false, null);
        }

        public static CustomResult applied() {
            return new CustomResult(true, null);
        }

        public static CustomResult applied(CustomBlockOwnership.Entry ownership) {
            return new CustomResult(true, Objects.requireNonNull(ownership, "ownership"));
        }
    }

    public record UpdateRequest(Engine engine, NativeWorld world, MantleChunk<Matter> chunk,
                                NativeBlockPoint position, NativeBlockState state, MatterCavern cavern,
                                MatterUpdate update) {
        public UpdateCause cause() {
            return cavern != null ? UpdateCause.EXPOSED_CAVERN : UpdateCause.MATTER_UPDATE;
        }
    }

    @FunctionalInterface
    public interface TileApplier {
        ApplyResult apply(TileRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface CustomApplier {
        CustomResult apply(CustomRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface LootApplier {
        ApplyResult apply(UpdateRequest request) throws Exception;
    }

    public interface BindingHooks {
        boolean isExposedFluid(NativeWorld world, NativeBlockPoint position, MatterCavern cavern);

        boolean isStorage(NativeBlockState state);

        boolean isStorageChest(NativeBlockState state);

        ApplyResult refresh(UpdateRequest request) throws Exception;
    }

    public record Callbacks(TileApplier tiles, CustomApplier custom, LootApplier loot, BindingHooks hooks) {
        public Callbacks {
            Objects.requireNonNull(tiles, "tiles");
            Objects.requireNonNull(custom, "custom");
            Objects.requireNonNull(loot, "loot");
            Objects.requireNonNull(hooks, "hooks");
        }
    }
}
