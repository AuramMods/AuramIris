package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.Callbacks;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.CustomRequest;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.TileRequest;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.UpdateRequest;
import art.arcane.iris.generation.mantle.CustomBlockOwnership;
import art.arcane.iris.generation.mantle.DeferredPlacementRecords;
import art.arcane.iris.generation.mantle.DeferredPlacementRecords.Pending;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.integration.Identifier;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.world.storage.matter.TileWrapper;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import art.arcane.volmlib.util.matter.MatterUpdate;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;

import static art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult.APPLIED;
import static art.arcane.volmlib.util.mantle.flag.MantleFlag.*;

/** One destination. The flags and unconsumed records, never the queue, are the durable checkpoint. */
final class DeferredMantlePass {
    private static final int RECORD_LIMIT = 256;
    private final Engine engine;
    private final NativeWorld world;
    private final Callbacks callbacks;
    private final ChunkKey key;
    private int remaining;
    private Caverns caverns;
    private boolean reported;

    DeferredMantlePass(Engine engine, NativeWorld world, Callbacks callbacks, ChunkKey key) {
        this.engine = engine;
        this.world = world;
        this.callbacks = callbacks;
        this.key = key;
    }

    void report(Throwable failure) {
        if (!reported) {
            reported = true;
            IrisLogging.reportError("Retrying Iris deferred writes in " + world.name() + " at " + key, failure);
        }
    }

    boolean run(MantleChunk<Matter> chunk) throws Exception {
        remaining = RECORD_LIMIT;
        if (!chunk.isFlagged(REAL) || !removeInvalidated(chunk)) return false;
        synchronized (chunk) {
            // A late record must reopen its pass even if the previous snapshot was complete.
            reopen(chunk, TILE, TileWrapper.class);
            reopen(chunk, CUSTOM, Identifier.class);
            reopen(chunk, UPDATE, MatterUpdate.class);
        }
        return claim(chunk, ETCHED, () ->
                claim(chunk, TILE, () -> drain(chunk, TileWrapper.class, this::tile))
                && claim(chunk, CUSTOM, () -> drain(chunk, Identifier.class, this::custom))
                && claim(chunk, UPDATE, () -> fluids(chunk) && drain(chunk, MatterUpdate.class, this::update))
                && !pending(chunk, TileWrapper.class) && !pending(chunk, Identifier.class)
                && !pending(chunk, MatterUpdate.class));
    }

    private static void reopen(MantleChunk<Matter> chunk, MantleFlag flag, Class<?> type) {
        if ((chunk.isFlagged(ETCHED) || chunk.isFlagged(flag)) && pending(chunk, type)) {
            chunk.flag(flag, false);
            chunk.flag(ETCHED, false);
        }
    }

    private static boolean pending(MantleChunk<Matter> chunk, Class<?> type) {
        return !batch(chunk, type, 1, value -> true).isEmpty();
    }

    // Use the core snapshot order (section, then slice iteration) without allocating a list for
    // the whole chunk. Each pass takes at most its remaining budget plus one continuation marker.
    private static <T> List<Pending<T>> batch(MantleChunk<Matter> chunk, Class<T> type, int limit,
                                               Predicate<T> accept) {
        var result = new ArrayList<Pending<T>>();
        synchronized (chunk) {
            for (int i = 0; i < chunk.sectionCount() && result.size() < limit; i++) {
                Matter section = chunk.get(i);
                if (section == null || !section.hasSlice(type)) continue;
                int baseY = i << 4;
                section.getSlice(type).iterateSync((x, y, z, value) -> {
                    if (result.size() < limit && value != null && accept.test(value)) {
                        result.add(new Pending<>(new NativeBlockPoint(x, baseY + y, z), value));
                    }
                });
            }
        }
        return result;
    }

    // tryClaim does not wait for generation or publish a half-finished flag to a concurrent save.
    private static boolean claim(MantleChunk<Matter> chunk, MantleFlag flag, Step step) throws Exception {
        if (chunk.isFlagged(flag)) return true;
        if (!chunk.tryClaim(flag)) return false;
        boolean done = false;
        try {
            done = step.run();
            return done;
        } finally {
            if (done) chunk.completeClaim(flag);
            else chunk.abandonClaim(flag);
        }
    }

    private <T> boolean drain(MantleChunk<Matter> chunk, Class<T> type, Action<T> apply) throws Exception {
        for (var record : batch(chunk, type, remaining + 1, value -> true)) {
            if (remaining-- <= 0) return false;
            if (!DeferredPlacementRecords.isPending(chunk, type, record)) continue;
            var p = absolute(record.position());
            if (p.y() < world.minHeight() || p.y() >= world.maxHeight()) return false;
            NativeBlockState live = world.getBlock(p.x(), p.y(), p.z());
            if (live == null || !apply.run(chunk, record, p, live)) return false;
            synchronized (chunk) {
                // A synchronous provider can invalidate or replace this cell during its callback.
                if (DeferredPlacementRecords.isPending(chunk, type, record)) {
                    setExisting(chunk, record.position(), type, null);
                }
            }
        }
        synchronized (chunk) {
            if (pending(chunk, type)) return false;
            chunk.deleteSlices(type);
            return true;
        }
    }

    private boolean tile(MantleChunk<Matter> chunk, Pending<TileWrapper> record, NativeBlockPoint p,
                         NativeBlockState live) throws Exception {
        var data = record.value().getData();
        if (data == null || data.getMaterialKey() == null) return false;
        String material = data.getMaterialKey().strip().toLowerCase(Locale.ROOT);
        if (!material.contains(":")) material = "minecraft:" + material;
        if (!material.equals(live.materialKey())) return false;
        return callbacks.tiles().apply(new TileRequest(engine, world, chunk, p, live, data)) == APPLIED;
    }

    private boolean custom(MantleChunk<Matter> chunk, Pending<Identifier> record, NativeBlockPoint p,
                           NativeBlockState live) throws Exception {
        var local = record.position();
        CustomBlockOwnership ownership;
        synchronized (chunk) {
            ownership = get(chunk, local, CustomBlockOwnership.class);
            if (ownership != null) {
                // A crash can leave the receipt and its original identifier together.
                return ownership.entries().stream().anyMatch(entry ->
                        !entry.invalidated() && entry.identifier().equals(record.value()));
            }
            var carrier = get(chunk, local, NativeBlockState.class);
            if (carrier != null && !carrier.isAir() && !sameCarrier(carrier, live)) return false;
        }
        var result = callbacks.custom().apply(new CustomRequest(engine, world, chunk, p, live,
                record.value(), ownership));
        if (result == null || !result.complete()) return false;
        var receipt = result.ownership();
        if (receipt != null) {
            if (!receipt.identifier().equals(record.value()) || receipt.invalidated()) {
                throw new IllegalArgumentException("Invalid custom placement receipt at " + p);
            }
            synchronized (chunk) {
                if (DeferredPlacementRecords.isPending(chunk, Identifier.class, record)) {
                    DeferredPlacementRecords.remember(engine, chunk, local, receipt);
                } else {
                    // The provider finished after invalidation. Queue token-specific removal without
                    // asking the platform scheduler to run another callback inside the chunk lock.
                    var stale = new CustomBlockOwnership.Entry(receipt.identifier(), receipt.token(), true);
                    var prior = get(chunk, local, CustomBlockOwnership.class);
                    var next = prior == null ? new CustomBlockOwnership(List.of(stale)) : prior.add(stale);
                    chunk.getOrCreate(local.y() >> 4).<CustomBlockOwnership>slice(CustomBlockOwnership.class)
                            .set(local.x(), local.y() & 15, local.z(), next);
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean sameCarrier(NativeBlockState expected, NativeBlockState live) {
        String key = expected.materialKey();
        return Objects.equals(key, live.materialKey())
                || live.isAir() && ("minecraft:fire".equals(key) || "minecraft:soul_fire".equals(key));
    }

    private boolean update(MantleChunk<Matter> chunk, Pending<MatterUpdate> record, NativeBlockPoint p,
                           NativeBlockState live) throws Exception {
        if (!record.value().isUpdate()) return true;
        var request = new UpdateRequest(engine, world, chunk, p, live, null, record.value());
        engine.blockUpdatedMetric();
        if (!callbacks.hooks().isStorage(live)) return callbacks.hooks().refresh(request) == APPLIED;
        if (!callbacks.hooks().isStorageChest(live)) return true;
        synchronized (chunk) {
            var authored = get(chunk, record.position(), NativeBlockState.class);
            if (authored != null && !Objects.equals(authored.materialKey(), live.materialKey())) return false;
        }
        return callbacks.loot().apply(request) == APPLIED;
    }

    // The public core removeInvalidated overload acquires a new chunk. Use the held reference
    // instead, and keep unsuccessful provider removals pending even on already-etched chunks.
    private boolean removeInvalidated(MantleChunk<Matter> chunk) {
        for (var record : batch(chunk, CustomBlockOwnership.class, remaining + 1,
                ownership -> ownership.entries().stream().anyMatch(CustomBlockOwnership.Entry::invalidated))) {
            var local = record.position();
            for (var token : record.value().entries()) {
                if (!token.invalidated()) continue;
                if (remaining-- <= 0) return false;
                synchronized (chunk) {
                    var current = get(chunk, local, CustomBlockOwnership.class);
                    if (current == null || !current.entries().contains(token)) continue;
                }
                if (!engine.getPlatformHooks().removeCustomBlock(engine, absolute(local), token)) return false;
                synchronized (chunk) {
                    var current = get(chunk, local, CustomBlockOwnership.class);
                    if (current != null) setExisting(chunk, local, CustomBlockOwnership.class, current.remove(token));
                }
            }
        }
        return true;
    }

    static void invalidate(MantleChunk<Matter> chunk, int x, int y, int z) {
        synchronized (chunk) {
            var local = new NativeBlockPoint(x, y, z);
            setExisting(chunk, local, TileWrapper.class, null);
            setExisting(chunk, local, Identifier.class, null);
            setExisting(chunk, local, MatterUpdate.class, null);
            var ownership = get(chunk, local, CustomBlockOwnership.class);
            if (ownership != null) setExisting(chunk, local, CustomBlockOwnership.class, ownership.invalidate());
        }
    }

    private static <T> void setExisting(MantleChunk<Matter> chunk, NativeBlockPoint p, Class<T> type, T value) {
        Matter section = chunk.get(p.y() >> 4);
        if (section != null && section.hasSlice(type)) {
            section.getSlice(type).set(p.x() & 15, p.y() & 15, p.z() & 15, value);
        }
    }

    private static <T> T get(MantleChunk<Matter> chunk, NativeBlockPoint p, Class<T> type) {
        return chunk.get(p.x() & 15, p.y(), p.z() & 15, type);
    }

    private NativeBlockPoint absolute(NativeBlockPoint p) {
        return new NativeBlockPoint((key.x() << 4) + (p.x() & 15), world.minHeight() + p.y(),
                (key.z() << 4) + (p.z() & 15));
    }

    private boolean fluids(MantleChunk<Matter> chunk) throws Exception {
        if (caverns == null || !caverns.source.refersTo(chunk)) caverns = new Caverns(chunk);
        return caverns.refresh(chunk);
    }

    /** Search top down, then refresh the highest exposed fluid in each column in X/Z order. */
    private final class Caverns {
        private final WeakReference<MantleChunk<Matter>> source;
        private final int[] highest = new int[256];
        private final BitSet fluids = new BitSet();
        private int section;
        private int column;

        Caverns(MantleChunk<Matter> chunk) {
            source = new WeakReference<>(chunk);
            Arrays.fill(highest, -1);
            section = chunk.sectionCount();
        }

        boolean refresh(MantleChunk<Matter> chunk) throws Exception {
            int probes = 512;
            int sections = 8;
            while (section > 0 || !fluids.isEmpty()) {
                if (fluids.isEmpty()) {
                    synchronized (chunk) {
                        Matter data = chunk.get(section - 1);
                        if (data == null || !data.hasSlice(MatterCavern.class)) {
                            section--;
                            continue;
                        }
                        if (sections-- == 0) return false;
                        // Snapshot a single section's sparse fluid positions, never a live slice.
                        var positions = new BitSet();
                        data.getSlice(MatterCavern.class).iterateSync((x, y, z, value) -> {
                            if (value != null && !value.isAir()) positions.set((y << 8) | (x << 4) | z);
                        });
                        fluids.or(positions);
                        section--;
                    }
                }
                for (int cell = fluids.length() - 1; cell >= 0; cell = fluids.previousSetBit(cell - 1)) {
                    int index = cell & 255;
                    if (highest[index] < 0) {
                        if (probes-- == 0) return false;
                        int y = (section << 4) + (cell >> 8);
                        var local = new NativeBlockPoint(index >> 4, y, index & 15);
                        MatterCavern value;
                        synchronized (chunk) {
                            value = get(chunk, local, MatterCavern.class);
                        }
                        if (value != null && callbacks.hooks().isExposedFluid(world, absolute(local), value)) {
                            highest[index] = y;
                        }
                    }
                    fluids.clear(cell);
                }
            }
            while (column < highest.length) {
                int y = highest[column];
                if (y >= 0) {
                    if (remaining-- <= 0) return false;
                    var local = new NativeBlockPoint(column >> 4, y, column & 15);
                    var p = absolute(local);
                    MatterCavern value;
                    synchronized (chunk) {
                        value = get(chunk, local, MatterCavern.class);
                    }
                    if (value != null && callbacks.hooks().isExposedFluid(world, p, value)) {
                        var state = world.getBlock(p.x(), p.y(), p.z());
                        if (state == null) return false;
                        var request = new UpdateRequest(engine, world, chunk, p, state, value, null);
                        engine.blockUpdatedMetric();
                        if (callbacks.hooks().refresh(request) != APPLIED) return false;
                    }
                }
                column++;
            }
            return true;
        }
    }

    @FunctionalInterface
    private interface Step {
        boolean run() throws Exception;
    }

    @FunctionalInterface
    private interface Action<T> {
        boolean run(MantleChunk<Matter> chunk, Pending<T> record, NativeBlockPoint p,
                    NativeBlockState live) throws Exception;
    }
}
