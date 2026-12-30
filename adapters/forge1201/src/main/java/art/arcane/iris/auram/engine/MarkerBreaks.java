package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterMarker;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Owner-thread work that survives a cold mantle, a pending saved biome, or a level reopen. */
final class MarkerBreaks extends SavedData {
    private static final String FILE = "irisworldgen_marker_breaks";
    private final LinkedHashMap<BlockPos, Pending> pending = new LinkedHashMap<>();

    static MarkerBreaks get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(MarkerBreaks::load, MarkerBreaks::new, FILE);
    }

    boolean pending(BlockPos pos) {
        return pending.containsKey(pos);
    }

    // Retain only successful removals. Avoid journal entries for ordinary resident blocks.
    // A denied lease or unavailable plate leaves the original marker identity unknown until END.
    void removalResult(Engine engine, BlockPos pos, boolean removed) {
        if (!removed) return;
        var entry = new Pending();
        try {
            boolean observed = EngineLifecycleTasks.call(engine, "auram_marker_removed", () ->
                    entry.observe(engine.getMantle().getMantle(), pos, pos.getY() - engine.getMinHeight()), false);
            if (observed && entry.tag == null) return;
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Deferring Iris marker break at " + pos, failure);
        }
        pending.put(pos.immutable(), entry);
        setDirty();
    }

    // Forge posts before the last veto and snapshot rollback. Take one nonblocking lease
    // for the whole transaction. Ordinary resident blocks and cave tags need no journal row.
    void placing(Engine engine, Map<BlockPos, BlockState> before, BooleanSupplier canceled) {
        var transaction = new Transaction(canceled);
        try {
            if (EngineLifecycleTasks.run(engine, "auram_marker_placed", () -> {
                var mantle = engine.getMantle().getMantle();
                before.forEach((pos, state) -> {
                    var entry = new Pending();
                    if (entry.observe(mantle, pos, pos.getY() - engine.getMinHeight()) && entry.tag == null) return;
                    provision(pos, state, transaction, entry);
                });
            })) return;
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Deferring Iris marker placement", failure);
        }
        before.forEach((pos, state) -> provision(pos, state, transaction, new Pending()));
    }

    private void provision(BlockPos pos, BlockState before, Transaction transaction, Pending entry) {
        Pending prior = pending.get(pos);
        if (prior != null && (entry.tag == null || prior.tag == null || entry.tag.equals(prior.tag))) {
            // A placement may never downgrade a successful removal, even in the same tick.
            if (prior.placements == null) return;
            entry.placements = prior.placements;
            if (entry.tag == null) entry.tag = prior.tag;
        } else {
            entry.placements = new ArrayList<>();
        }
        entry.placements.add(new Placement(BlockStateParser.serialize(before), transaction));
        pending.put(pos.immutable(), entry);
        setDirty();
    }

    // Always run inside the gameplay lease, even with both block updates and mob spawning off.
    // Keep the entry visible throughout resolution. A reentrant newer break wins at this position.
    void tick(Engine engine, InitialMarkerPass.World world) {
        int budget = Math.min(32, pending.size());
        while (budget-- > 0) {
            var head = pending.entrySet().iterator().next();
            BlockPos pos = head.getKey();
            Pending entry = head.getValue();
            boolean complete = false;
            try {
                complete = resolve(engine, world, pos, entry);
            } catch (SavedBiomeUnavailableException unavailable) {
                if (!unavailable.isLoading()) entry.report(pos, unavailable);
            } catch (RuntimeException failure) {
                entry.report(pos, failure);
            }
            if (!pending.remove(pos, entry)) continue;
            if (complete) setDirty();
            else pending.put(pos, entry);
        }
    }

    private boolean resolve(Engine engine, InitialMarkerPass.World world, BlockPos pos, Pending entry) {
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        // Settle vetoes before parking, even if Minecraft has already unloaded the chunk.
        if (entry.placements != null) {
            entry.placements.removeIf(p -> p.transaction.settle());
            if (entry.placements.isEmpty()) return true;
        }
        if (!world.loaded(x, z)) return false;
        if (entry.placements != null) {
            var live = world.getBlockState(pos);
            if (live.isAir()) return true;
            String state = BlockStateParser.serialize(live);
            if (entry.placements.stream().allMatch(p -> p.before.equals(state))) return true;
            // The placement survived. Neither a cold mantle nor subsequent edits can undo it.
            entry.placements = null;
            setDirty();
        }
        var mantle = engine.getMantle().getMantle();
        if (!mantle.isChunkLoaded(x, z)) {
            world.warm(new ChunkKey(x, z));
            return false;
        }
        int y = pos.getY() - engine.getMinHeight();
        // A queued break must not veto a later marker if the old biome stays unavailable.
        var observed = new Pending();
        if (!observed.observe(mantle, pos, y)) return false;
        if (observed.tag == null || entry.tag != null && !entry.tag.equals(observed.tag)) return true;
        if (entry.tag == null) {
            entry.tag = observed.tag;
            setDirty();
        }
        var environment = world.environment(pos.getX(), y, pos.getZ());
        var marker = environment.data().getMarkerLoader().load(entry.tag);
        if (marker != null && !marker.isRemoveOnChange()) return true;
        if (!world.loaded(x, z) || engine.getMantle().getMantle() != mantle) return false;
        return mantle.withLoadedChunk(x, z, chunk -> {
            if (!chunk.isFlagged(MantleFlag.REAL)) return false;
            if (pending.get(pos) != entry) return true;
            int lx = pos.getX() & 15;
            int lz = pos.getZ() & 15;
            var current = chunk.get(lx, y, lz, MatterMarker.class);
            if (current != null && entry.tag.equals(current.getTag())) {
                chunk.get(y >> 4).getSlice(MatterMarker.class).set(lx, y & 15, lz, null);
            }
            return true;
        });
    }

    private record Placement(String before, Transaction transaction) {}

    // All snapshots share one outcome. Release the Forge event at the first budgeted check,
    // including when the rest of a large placement is parked behind cold chunks.
    private static final class Transaction {
        static final Transaction ACCEPTED = new Transaction(null);
        private BooleanSupplier check;
        private boolean canceled;

        Transaction(BooleanSupplier check) { this.check = check; }

        boolean vetoed() { return check == null ? canceled : check.getAsBoolean(); }

        boolean settle() {
            if (check != null) {
                canceled = check.getAsBoolean();
                check = null;
            }
            return canceled;
        }
    }

    private static final class Pending {
        String tag;
        ArrayList<Placement> placements; // null means a confirmed edit
        boolean reported;

        boolean observe(Mantle<Matter> mantle, BlockPos pos, int y) {
            return mantle.withLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4, chunk -> {
                if (!chunk.isFlagged(MantleFlag.REAL)) return false;
                var marker = chunk.get(pos.getX() & 15, y, pos.getZ() & 15, MatterMarker.class);
                if (marker != null && !"cave_floor".equals(marker.getTag()) && !"cave_ceiling".equals(marker.getTag())) {
                    tag = marker.getTag();
                }
                return true;
            });
        }

        void report(BlockPos pos, RuntimeException failure) {
            if (!reported) IrisLogging.reportError("Pending Iris marker break at " + pos, failure);
            reported = true;
        }
    }

    @Override public CompoundTag save(CompoundTag data) {
        var rows = new ListTag();
        pending.forEach((pos, entry) -> {
            var row = new CompoundTag();
            row.putLong("Pos", pos.asLong());
            if (entry.tag != null) row.putString("Marker", entry.tag);
            if (entry.placements != null) {
                var states = new ListTag();
                for (var placement : entry.placements) {
                    if (!placement.transaction.vetoed()) states.add(StringTag.valueOf(placement.before));
                }
                if (states.isEmpty()) return;
                row.put("Before", states);
            }
            rows.add(row);
        });
        data.put("Pending", rows);
        return data;
    }

    static MarkerBreaks load(CompoundTag data) {
        var result = new MarkerBreaks();
        var rows = data.getList("Pending", Tag.TAG_COMPOUND);
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.getCompound(i);
            if (!row.contains("Pos", Tag.TAG_LONG)) continue;
            var entry = new Pending();
            if (row.contains("Marker", Tag.TAG_STRING)) entry.tag = row.getString("Marker");
            if (row.contains("Before")) {
                var states = row.getList("Before", Tag.TAG_STRING);
                if (states.isEmpty()) continue;
                entry.placements = new ArrayList<>();
                for (int j = 0; j < states.size(); j++) {
                    entry.placements.add(new Placement(states.getString(j), Transaction.ACCEPTED));
                }
            }
            result.pending.put(BlockPos.of(row.getLong("Pos")), entry);
        }
        return result;
    }
}
