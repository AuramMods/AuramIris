package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.matter.Matter;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.common.util.BlockSnapshot;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Owner-thread state for the one gameplay engine admitted by AuramEngine.listen. */
public final class ForgeDeferredWrites implements AutoCloseable {
    static final class Budget {
        private int left;
        private long started;

        void begin() {
            left = 8;
            started = System.nanoTime();
        }

        // Allow one attempt even after a cold scan. Always return between native callbacks.
        boolean take() {
            if (left == 0 || left < 8 && System.nanoTime() - started >= 1_500_000L) return false;
            left--;
            return true;
        }
    }

    private final Budget budget = new Budget();
    private record Change(BlockState before, boolean owned) {}
    private final LinkedHashMap<BlockPos, Change> changes = new LinkedHashMap<>();
    private final Engine engine;
    private final ForgeNativeWorld world;
    private final IrisChunkGenerator generator;
    private MarkerBreaks markerBreaks;
    private ForgeWorldManager manager;
    private Mantle<Matter> mantle;
    private ForgeChunkInterests interests;
    private DeferredChunkWriteProcessor processor;
    private ForgeMarkerWorld markerWorld;
    private InitialMarkerPass markers;
    private RepeatMarkerPass repeats;
    private boolean ticking;
    private boolean closed;
    private boolean reported;

    ForgeDeferredWrites(Engine engine, ForgeNativeWorld world) {
        this.engine = engine;
        this.world = world;
        generator = world.nativeHandle() instanceof ServerLevel level
                && level.getChunkSource().getGenerator() instanceof IrisChunkGenerator iris
                && iris.irisPackSelected() ? iris : null;
        if (generator != null) InitialMarkerMatter.register();
    }

    void tick(MinecraftServer server) {
        if (closed || ticking || !server.isSameThread()) return;
        if (generator == null || engine.isShuttingDown() || engine.hasFailed()
                || !(world.nativeHandle() instanceof ServerLevel level) || level != server.overworld()
                || level.getChunkSource().getGenerator() != generator) {
            close();
            return;
        }
        try {
            ticking = true;
            // Non-blocking admission. If a runtime transition is draining, retry next tick.
            EngineLifecycleTasks.run(engine, "auram_deferred_tick", () -> advance(level));
            reported = false;
        } catch (RuntimeException failure) {
            if (!reported) IrisLogging.reportError("Retrying Iris deferred writes", failure);
            reported = true;
        } finally {
            ticking = false;
        }
    }

    private boolean bindCurrent(ServerLevel level) {
        if (engine.getWorld().platformWorld() != world || engine.isStudio() || engine.isPreview()
                || !(engine.getWorldManager() instanceof ForgeWorldManager active)) {
            retire();
            return false;
        }
        var current = engine.getMantle().getMantle();
        if (manager != active || mantle != current || current.isClosed() || markers == null || !markers.current()) {
            if (processor != null) retire();
            if (current.isClosed()) return false;
            processor = DeferredChunkWriteProcessor.open(engine, world, ForgeGeneratedEntity.callbacks(budget));
            manager = active;
            mantle = current;
            interests = new ForgeChunkInterests();
            markerBreaks = MarkerBreaks.get(level);
            markerWorld = new ForgeMarkerWorld(level, world, engine, active, markerBreaks, () -> current(level));
            markers = new InitialMarkerPass(engine, markerWorld);
            repeats = new RepeatMarkerPass(engine, markerWorld, markers);
        }
        return true;
    }

    private void advance(ServerLevel level) {
        if (!bindCurrent(level)) return;
        markerBreaks.tick(engine, markerWorld);
        confirmChanges(level);
        boolean updates = IrisSettings.get().getWorld().isPostLoadBlockUpdates();
        if (!updates && !markerWorld.enabled()) {
            repeats.reset();
            return;
        }
        interests.tick(level, processor);
        var next = interests.nextWarm();
        markerWorld.tick(markers, next);
        if (repeats != null && current(level)) repeats.tick(System.currentTimeMillis());
        if (!updates || !current(level) || processor == null) return;
        if (next != null) {
            boolean cold = !mantle.isChunkLoaded(next.x(), next.z()) && world.isChunkLoaded(next.x(), next.z());
            if (cold && manager.underPressure() && processor.needsTileProbe(next)) {
                interests.checkTiles(level, next, processor, manager);
            } else {
                interests.clearTileScan(next);
                if (cold) manager.prefetch(mantle, next.x(), next.z());
            }
        }
        // Each pass has its own resumable record and cavern probe limits.
        budget.begin();
        if (processor.tick(1).closed()) retire();
    }

    private boolean current(ServerLevel level) {
        return !closed && generator != null && level.getServer().isSameThread() && world.nativeHandle() == level
                && level.getServer().overworld() == level && level.getChunkSource().getGenerator() == generator
                && !engine.isShuttingDown() && !engine.hasFailed();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void use(PlayerInteractEvent.RightClickBlock event) {
        guard(event);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void attack(PlayerInteractEvent.LeftClickBlock event) {
        guard(event);
    }

    private void guard(PlayerInteractEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !current(level)) return;
        BlockPos pos = event.getPos();
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        if (!world.isChunkLoaded(x, z) || !level.isInWorldBounds(pos)) return;
        var state = world.getBlock(pos.getX(), pos.getY(), pos.getZ());
        if (state == null || !state.isStorageChest() || !ForgeGeneratedEntity.pendingOwner(world, level, pos)) return;
        // Never run a write during the interaction. Defer only a still-owned, unspent container.
        boolean wait = EngineLifecycleTasks.call(engine, "auram_container_interaction", () -> {
            if (!bindCurrent(level)) return false;
            if (!processor.awaitsLoot(point(pos))) return false;
            if (!mantle.isChunkLoaded(x, z)) {
                manager.warm(mantle, x, z);
            } else {
                var other = partner((BlockState) state.nativeHandle(), pos);
                if (other != null) {
                    int cx = other.getX() >> 4;
                    int cz = other.getZ() >> 4;
                    if (!mantle.isChunkLoaded(cx, cz) && world.isChunkLoaded(cx, cz)) manager.warm(mantle, cx, cz);
                }
            }
            return true;
        }, true);
        if (wait) event.setCanceled(true);
    }

    // Only a matching-key use or a spawner with an eligible nearby player calls this.
    // Never apply the tile here. The normal deferred pass rechecks ownership and pristine state.
    public static void requestHallConfig(ServerLevel level, BlockEntity entity) {
        var pos = entity.getBlockPos();
        var writes = activeOwner(level, pos);
        if (writes == null || entity.isRemoved() || entity.getLevel() != level
                || !entity.getType().isValid(entity.getBlockState())) return;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) != entity
                || chunk.getBlockState(pos) != entity.getBlockState()) return;
        EngineLifecycleTasks.run(writes.engine, "auram_hall_config", () -> {
            // Binding can open SavedData. Leave that to the normal tick, including after a session change.
            if (writes.processor != null && writes.markers.current()
                    && writes.manager == writes.engine.getWorldManager()) {
                requestHallConfig(pos, ForgeGeneratedEntity.blockId(entity), ForgeGeneratedEntity.typeId(entity),
                        entity.getPersistentData(), writes.processor, writes.manager);
            }
        });
    }

    static void requestHallConfig(BlockPos pos, String block, String type, CompoundTag data,
                                  DeferredChunkWriteProcessor processor, ForgeWorldManager manager) {
        if (ForgeGeneratedEntity.pendingHall(pos, block, type, data)) {
            processor.requestTileConfig(pos.getX() >> 4, pos.getZ() >> 4, manager, ForgeWorldManager.TileDemand.HALL);
        }
    }

    private static ForgeDeferredWrites activeOwner(ServerLevel level, BlockPos pos) {
        if (!level.getServer().isSameThread() || level != level.getServer().overworld()
                || !(level.getChunkSource().getGenerator() instanceof IrisChunkGenerator iris) || !iris.irisPackSelected()
                || !(IrisPlatforms.getOrNull() instanceof ForgePlatform platform)
                || !(platform.scheduler() instanceof ForgeTasks tasks)) return null;
        var writes = tasks.deferredWrites();
        if (writes == null || !writes.current(level)
                || writes.engine.getWorld().platformWorld() != writes.world
                || writes.engine.isStudio() || writes.engine.isPreview() || !level.isInWorldBounds(pos)) return null;
        return writes;
    }

    @FunctionalInterface
    public interface CarpetCheck {
        void complete(boolean removed);
    }

    // A refill may bypass Forge placement events entirely. Observe only the vertical
    // neighbor in the mined block's already loaded chunk, never a speculative item use.
    public static CarpetCheck supportedCarpet(Level source, BlockPos support) {
        if (!(source instanceof ServerLevel level)) return null;
        var writes = activeOwner(level, support);
        if (writes == null || level.captureBlockSnapshots || level.restoringBlockSnapshots) return null;
        int x = support.getX() >> 4;
        int z = support.getZ() >> 4;
        var chunk = level.getChunkSource().getChunkNow(x, z);
        if (chunk == null) return null;
        return supportedCarpet(support, pos -> {
            if (activeOwner(level, pos) != writes || level.captureBlockSnapshots || level.restoringBlockSnapshots
                    || !writes.world.isChunkLoaded(x, z)
                    || level.getChunkSource().getChunkNow(x, z) != chunk) return null;
            return chunk.getBlockState(pos);
        }, pos -> MarkerBreaks.get(level).removalResult(writes.engine, pos, true));
    }

    static CarpetCheck supportedCarpet(BlockPos support, Function<BlockPos, BlockState> read, Consumer<BlockPos> lost) {
        var above = support.above().immutable();
        var before = read.apply(above);
        if (before == null || !(before.getBlock() instanceof CarpetBlock)) return null;
        return removed -> {
            if (!removed) return;
            var after = read.apply(above);
            if (after != null && after.isAir()) lost.accept(above);
        };
    }

    // The Forge break event below precedes cancellation. Marker invalidation uses only the
    // actual removal result and never infers a break from the block present at tick end.
    public static void removalResult(ServerLevel level, BlockPos pos, boolean removed) {
        var writes = activeOwner(level, pos);
        if (writes == null) return;
        // The player may break a block before the first deferred tick has bound its queues.
        MarkerBreaks.get(level).removalResult(writes.engine, pos, removed);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void breaking(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !current(level)) return;
        var pos = event.getPos();
        var before = event.getState();
        if (!world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        var entity = chunk == null || !before.hasBlockEntity() ? null : chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        remember(pos, before, entity != null && ForgeGeneratedEntity.owns(entity, pos));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void placing(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !current(level)) return;
        if (event instanceof BlockEvent.EntityMultiPlaceEvent multi) {
            multi.getReplacedBlockSnapshots().stream().limit(64).forEach(this::placed);
        } else placed(event.getBlockSnapshot());

        // A support break can drop the carrier without a player break at the marker.
        // Include placements into air, independently of the speculative tile queue.
        if (level.restoringBlockSnapshots || engine.getWorld().platformWorld() != world
                || engine.isStudio() || engine.isPreview()) return;
        var snapshots = event instanceof BlockEvent.EntityMultiPlaceEvent multi
                ? multi.getReplacedBlockSnapshots() : List.of(event.getBlockSnapshot());
        var before = new LinkedHashMap<BlockPos, BlockState>();
        for (var snapshot : snapshots) {
            var pos = snapshot.getPos();
            if (snapshot.getLevel() == level && level.isInWorldBounds(pos)) {
                // A transaction may write the same coordinate several times, even reverting it.
                before.putIfAbsent(pos.immutable(), snapshot.getReplacedBlock());
            }
        }
        if (!before.isEmpty()) MarkerBreaks.get(level).placing(engine, before, event::isCanceled);
    }

    private void placed(BlockSnapshot snapshot) {
        remember(snapshot.getPos(), snapshot.getReplacedBlock(), ForgeGeneratedEntity.stamped(snapshot.getTag()));
    }

    private void remember(BlockPos pos, BlockState before, boolean owned) {
        if (before.isAir() || changes.size() >= 512) return;
        changes.putIfAbsent(pos.immutable(), new Change(before, owned));
    }

    // Forge events precede cancellation/rollback. Confirm the surviving replacement on END.
    // If the plate is cold, leave the hint queued. The entity receipt independently prevents
    // overwriting an unowned replacement while waiting or after a restart.
    private void confirmChanges(ServerLevel level) {
        int budget = Math.min(8, changes.size());
        while (budget-- > 0) {
            var head = changes.entrySet().iterator().next();
            BlockPos pos = head.getKey();
            Change change = changes.remove(pos);
            int x = pos.getX() >> 4;
            int z = pos.getZ() >> 4;
            if (!world.isChunkLoaded(x, z)) continue;
            var chunk = level.getChunkSource().getChunkNow(x, z);
            if (chunk == null) continue;
            var live = chunk.getBlockState(pos);
            var entity = live.hasBlockEntity() ? chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) : null;
            if (!replaced(change.before(), change.owned(), live,
                    entity != null && ForgeGeneratedEntity.owns(entity, pos))) continue;
            if (!processor.invalidate(point(pos))) {
                if (!mantle.isChunkLoaded(x, z)) manager.warm(mantle, x, z);
                changes.put(pos, change);
                continue;
            }
            BlockPos other = partner(change.before(), pos);
            if (other != null) processor.enqueue(other.getX() >> 4, other.getZ() >> 4);
        }
    }

    static boolean replaced(BlockState before, boolean owned, BlockState live, boolean stillOwned) {
        return !stillOwned && (owned || live.getBlock() != before.getBlock());
    }

    static BlockPos partner(BlockState state, BlockPos pos) {
        return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                ? pos.relative(ChestBlock.getConnectedDirection(state)) : null;
    }

    private static NativeBlockPoint point(BlockPos pos) {
        return new NativeBlockPoint(pos.getX(), pos.getY(), pos.getZ());
    }

    private void retire() {
        changes.clear();
        if (repeats != null) repeats.close();
        repeats = null;
        if (markers != null) markers.close();
        markers = null;
        markerWorld = null;
        markerBreaks = null;
        if (processor != null) processor.close();
        processor = null;
        interests = null;
        manager = null;
        mantle = null;
    }

    @Override public void close() {
        closed = true;
        retire();
    }
}
