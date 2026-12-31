package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** A bounded, rotating view of the owner thread's interests. No loaded-chunk list or tickets created. */
final class ForgeChunkInterests {
    private static final int PLAYER_WINDOW = 16;
    private static final int FORCED_WINDOW = 32;
    private static final int TILE_PROBES = 16;
    // Cover the worst-case 16 * 9 player chunks and five 32-chunk ticket windows at one per tick.
    private static final int WINDOW_TICKS = 320;
    private static final int REFRESH = 5;
    private final List<ChunkKey> warm = new ArrayList<>();
    private final Set<ChunkKey> players = new LinkedHashSet<>();
    private final Set<ChunkKey> forced = new LinkedHashSet<>();
    private final TicketCursor[] tickets = new TicketCursor[5];
    private record TileCursor(Map<BlockPos, BlockEntity> source, Iterator<Map.Entry<BlockPos, BlockEntity>> entries) {}
    private final Map<ChunkKey, TileCursor> tiles = new HashMap<>();
    private int age;
    private int firstPlayer;
    private int warmIndex;

    ForgeChunkInterests() {
        for (int i = 0; i < tickets.length; i++) tickets[i] = new TicketCursor();
    }

    void tick(ServerLevel level, DeferredChunkWriteProcessor processor) {
        if (age % REFRESH == 0) {
            var roster = level.players();
            var centers = new LinkedHashSet<ChunkKey>();
            for (int i = 0; i < Math.min(PLAYER_WINDOW, roster.size()); i++) {
                var player = roster.get((firstPlayer + i) % roster.size());
                if (!player.isRemoved() && player.level() == level) {
                    var pos = player.chunkPosition();
                    centers.add(new ChunkKey(pos.x, pos.z));
                }
            }
            var data = level.getDataStorage().get(ForcedChunksSavedData::load, ForcedChunksSavedData.FILE_ID);
            var next = sample(data, age == 0);
            if (!centers.equals(players) || !next.equals(forced)) {
                players.clear();
                players.addAll(centers);
                forced.clear();
                forced.addAll(next);
                processor.setPlayers(players);
                processor.setForcedChunks(forced);
                tiles.keySet().removeIf(key -> !processor.needsTileProbe(key));
                warm.clear();
                warm.addAll(players);
                warm.addAll(forced);
                for (var center : centers) {
                    for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                        if (dx != 0 || dz != 0) warm.add(new ChunkKey(center.x() + dx, center.z() + dz));
                    }
                }
            }
        }
        if (++age == WINDOW_TICKS) {
            age = 0;
            int size = level.players().size();
            firstPlayer = size > PLAYER_WINDOW ? (firstPlayer + PLAYER_WINDOW) % size : 0;
        }
    }

    ChunkKey nextWarm() {
        if (warm.isEmpty()) return null;
        if (warmIndex >= warm.size()) warmIndex = 0;
        return warm.get(warmIndex++);
    }

    void clearTileScan(ChunkKey key) {
        tiles.remove(key);
    }

    // Use only the current player window, never a remote forced ticket. The caller already
    // verified FULL. Reading the live map avoids promoting pending entities or acquiring chunks.
    void checkTiles(ServerLevel level, ChunkKey key, DeferredChunkWriteProcessor processor, ForgeWorldManager manager) {
        var chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
        if (chunk == null || chunk.getLevel() != level) {
            clearTileScan(key);
            return;
        }
        checkTiles(key, processor, manager, chunk.getBlockEntities(), (pos, entity) ->
                entity.getLevel() == level && entity.getBlockState() == chunk.getBlockState(pos)
                        ? entity.getPersistentData() : null);
    }

    void checkTiles(ChunkKey key, DeferredChunkWriteProcessor processor, ForgeWorldManager manager,
                    Map<BlockPos, BlockEntity> entities, BiFunction<BlockPos, BlockEntity, CompoundTag> liveData) {
        var cursor = tiles.remove(key);
        if (!processor.needsTileProbe(key) || entities.isEmpty()) return;
        if (cursor == null || cursor.source() != entities) cursor = new TileCursor(entities, entities.entrySet().iterator());
        try {
            var entries = cursor.entries();
            for (int left = TILE_PROBES; left > 0 && entries.hasNext(); left--) {
                var entry = entries.next();
                var pos = entry.getKey();
                if (pos.getX() >> 4 != key.x() || pos.getZ() >> 4 != key.z()) continue;
                if (ForgeGeneratedEntity.pendingPassiveTile(pos, entry.getValue(), liveData)) {
                    processor.requestTileConfig(key.x(), key.z(), manager, ForgeWorldManager.TileDemand.PASSIVE);
                    return;
                }
            }
            if (entries.hasNext()) tiles.put(key, cursor);
        } catch (ConcurrentModificationException changed) {
            // A native edit between visits invalidated this map iterator. Restart next rotation.
        }
    }

    Set<ChunkKey> sample(ForcedChunksSavedData data, boolean rotate) {
        var result = new LinkedHashSet<ChunkKey>();
        if (data == null) {
            for (TicketCursor cursor : tickets) cursor.reset();
            return result;
        }
        // Separate slots prevent a large Forge loader from starving /forceload or the other trackers.
        var blocks = data.getBlockForcedChunks();
        var entities = data.getEntityForcedChunks();
        tickets[0].collect(Map.of(0, data.getChunks()), rotate, result);
        tickets[1].collect(blocks.getChunks(), rotate, result);
        tickets[2].collect(blocks.getTickingChunks(), rotate, result);
        tickets[3].collect(entities.getChunks(), rotate, result);
        tickets[4].collect(entities.getTickingChunks(), rotate, result);
        return result;
    }

    // A ticket owner may have thousands of chunks. Keep a window long enough for resumable mantle
    // passes. Validate every retained ticket against the live set, including between rotations.
    private static final class TicketCursor {
        private record Ticket(Object owner, long pos) {}
        private final List<Ticket> window = new ArrayList<>();
        private Iterator<?> owners;
        private Object owner;
        private LongSet current;
        private LongIterator chunks;
        private int count;

        void reset() {
            window.clear();
            owners = null;
            owner = null;
            current = null;
            chunks = null;
        }

        void collect(Map<?, LongSet> sources, boolean rotate, Set<ChunkKey> result) {
            if (sources.isEmpty()) {
                reset();
                return;
            }
            if (rotate) window.clear();
            window.removeIf(ticket -> {
                LongSet set = sources.get(ticket.owner());
                return set == null || !set.contains(ticket.pos());
            });
            if (owners == null) owners = sources.keySet().iterator();
            try {
                for (int steps = 0; steps < 2 * FORCED_WINDOW && window.size() < FORCED_WINDOW; steps++) {
                    if (chunks == null || current != sources.get(owner) || current.size() != count || !chunks.hasNext()) {
                        if (!owners.hasNext()) {
                            owners = null;
                            chunks = null;
                            current = null;
                            owner = null;
                            break;
                        }
                        owner = owners.next();
                        current = sources.get(owner);
                        if (current == null) {
                            chunks = null;
                            continue;
                        }
                        count = current.size();
                        chunks = current.iterator();
                    } else {
                        long pos;
                        try {
                            pos = chunks.nextLong();
                        } catch (IndexOutOfBoundsException | NullPointerException | java.util.NoSuchElementException stale) {
                            // LongOpenHashSet iterators are not fail-fast. Replacing one ticket
                            // with another can invalidate their backing array at the same size.
                            chunks = null;
                            owners = null;
                            break;
                        }
                        var ticket = new Ticket(owner, pos);
                        if (current.contains(pos) && !window.contains(ticket)) window.add(ticket);
                    }
                }
            } catch (ConcurrentModificationException changed) {
                // The live owner list can change between ticks. Restart discovery next refresh.
                owners = null;
                chunks = null;
            }
            for (var ticket : window) result.add(new ChunkKey(ChunkPos.getX(ticket.pos()), ChunkPos.getZ(ticket.pos())));
        }
    }
}
