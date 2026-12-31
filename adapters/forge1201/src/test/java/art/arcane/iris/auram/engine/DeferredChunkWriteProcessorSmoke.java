package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.BindingHooks;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.Callbacks;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.CustomResult;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.UpdateRequest;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.mantle.CustomBlockOwnership;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.integration.Identifier;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.iris.world.storage.matter.TileWrapper;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.collection.KMap;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import art.arcane.volmlib.util.matter.MatterUpdate;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult.APPLIED;
import static art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
import static art.arcane.volmlib.util.mantle.flag.MantleFlag.*;

/** Standalone Java 17 smoke. Real engine, typed slices, claims, plate persistence and platform hooks. */
public final class DeferredChunkWriteProcessorSmoke {
    private static final NativeBlockPoint TARGET = new NativeBlockPoint(-1, -63, 40);
    private static final Identifier ID = Identifier.fromString("fixture:chair");
    private static final CustomBlockOwnership.Entry TOKEN = new CustomBlockOwnership.Entry(ID, "chair-1", false);

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("iris-deferred-");
        try {
            session(root, registries, false);
            session(root, registries, true);
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS DeferredChunkWriteProcessorSmoke");
    }

    private static void session(Path root, RegistryAccess registries, boolean reopen) throws Exception {
        try (var platform = ForgePlatform.bind(root.resolve("iris"), registries, Thread.currentThread())) {
            Path pack = PilotPack.install(platform.packsFolder().toPath(), -64, 384, 384);
            var world = new TestWorld(platform.registries().block("minecraft:chest"),
                    platform.registries().block("minecraft:stone"));
            var target = IrisWorld.builder().platformIdentity(world.name()).name("minecraft_overworld")
                    .worldFolder(root.toFile()).seed(world.seed()).minHeight(-64).maxHeight(320)
                    .platformWorld(world).build();
            var data = IrisData.openRuntime(pack.toFile());
            var dimension = data.getDimensionLoader().load("auram");
            var engine = new IrisEngine(new EngineTarget(target, dimension, data), IrisEngine.InitializationMode.RUNTIME);
            try {
                var mantle = engine.getMantle().getMantle();
                if (reopen) {
                    finishReload(engine, world, mantle);
                } else {
                    limits(engine, world, mantle);
                    seam(engine, world, mantle);
                    changed(engine, world, mantle);
                    interruptPass(engine, world, mantle);
                }
            } finally {
                engine.close();
            }
        }
    }

    private static void limits(IrisEngine engine, TestWorld world, Mantle<Matter> mantle) throws Exception {
        var chunk = mantle.getChunk(5, 3);
        for (int i = 0; i < 257; i++) put(chunk, i & 15, 1 + (i >> 8), i >> 4 & 15,
                MatterUpdate.class, new MatterUpdate(true));
        int[] applied = {0};
        var callbacks = new Callbacks(t -> unexpected(), c -> unexpected(), u -> {
            applied[0]++;
            return APPLIED;
        }, world);
        try (var writer = DeferredChunkWriteProcessor.open(engine, world, callbacks)) {
            writer.setForcedChunks(List.of(new ChunkKey(5, 3)));
            writer.enqueue(5, 3);
            require(writer.queuedChunks() == 1 && writer.tick(0).inspected() == 0, "budget or dedup");
            var settings = IrisSettings.get().getWorld();
            boolean previous = settings.postLoadBlockUpdates;
            try {
                settings.postLoadBlockUpdates = false;
                require(writer.tick(1).inspected() == 0 && !writer.awaitsLoot(TARGET), "updates disabled");
            } finally {
                settings.postLoadBlockUpdates = previous;
            }
            require(writer.tick(16).inspected() == 1 && applied[0] == 0, "uncommitted chunk");
            chunk.flag(REAL, true);
            require(chunk.tryClaim(ETCHED), "fixture claim");
            try {
                require(writer.tick(16).completed() == 0 && applied[0] == 0 && chunk.isClaimed(ETCHED),
                        "contested claim consumed");
            } finally {
                chunk.abandonClaim(ETCHED);
            }
            require(writer.tick(16).completed() == 0 && applied[0] == 256, "record bound");
            require(!chunk.isFlagged(ETCHED) && !chunk.isClaimed(UPDATE) && !chunk.inUse(), "paused claim");
            require(writer.tick(1).completed() == 1 && applied[0] == 257, "bounded continuation");
            writer.forcedChunkChanged(5, 3, false);
            writer.setPlayers(List.of(new ChunkKey(5, 3), new ChunkKey(5, 3)));
            require(writer.queuedChunks() == 9, "player interest");
            writer.setPlayers(List.of(new ChunkKey(6, 3)));
            require(writer.queuedChunks() == 9, "stale player area");
            writer.setPlayers(List.of());
            require(writer.queuedChunks() == 0, "departed player");
            writer.enqueue(6, 3);
            require(writer.tick(1).completed() == 0 && !mantle.withLoadedChunk(6, 3, slot -> true),
                    "missing slot created on a resident plate");
            writer.setForcedChunks(List.of(new ChunkKey(6, 3)));
            writer.setForcedChunks(List.of());
            int before = mantle.getLoadedRegionCount();
            writer.enqueue(271, -271);
            require(writer.tick(8).inspected() == 1 && writer.queuedChunks() == 1
                    && before == mantle.getLoadedRegionCount(), "cold plate created");
            var offThread = new FutureTask<>(() -> {
                try {
                    writer.tick(1);
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            });
            new Thread(offThread, "deferred-write-worker-test").start();
            require(offThread.get(5, TimeUnit.SECONDS), "worker admitted");
            world.active = false;
            require(writer.tick(8).closed() && writer.queuedChunks() == 1, "retired world");
            world.active = true;
        }
    }

    private static void seam(IrisEngine engine, TestWorld world, Mantle<Matter> mantle) {
        var left = mantle.getChunk(8, 4);
        var right = mantle.getChunk(9, 4);
        left.flag(REAL, true);
        right.flag(REAL, true);
        put(right, 0, 0, 4, MatterUpdate.class, new MatterUpdate(true));
        NativeBlockPoint clicked = new NativeBlockPoint(143, -64, 68);
        var callbacks = new Callbacks(t -> unexpected(), c -> unexpected(), u -> {
            require(u.position().equals(clicked.offset(1, 0, 0)), "seam or minimum Y");
            return APPLIED;
        }, world);
        try (var writer = DeferredChunkWriteProcessor.open(engine, world, callbacks)) {
            require(writer.awaitsLoot(clicked) && writer.queuedChunks() == 1, "unprotected other half");
            require(writer.tick(1).completed() == 1 && !writer.awaitsLoot(clicked), "seam not released");
        }
    }

    private static void changed(IrisEngine engine, TestWorld world, Mantle<Matter> mantle) {
        var chunk = mantle.getChunk(2, 3);
        chunk.flag(REAL, true);
        chunk.flag(ETCHED, true);
        chunk.flag(TILE, true);
        put(chunk, 3, 383, 1, TileWrapper.class, tile("first"));
        put(chunk, 3, 383, 1, Identifier.class, ID);
        put(chunk, 3, 383, 1, MatterUpdate.class, new MatterUpdate(true));
        var p = new NativeBlockPoint(35, 319, 49);
        int[] tiles = {0};
        var callbacks = new Callbacks(t -> {
            require(t.position().equals(p), "top Y or destination");
            tiles[0]++;
            put(chunk, 3, 383, 1, TileWrapper.class, tile("replacement"));
            return APPLIED;
        }, c -> unexpected(), u -> unexpected(), world);
        try (var writer = DeferredChunkWriteProcessor.open(engine, world, callbacks)) {
            writer.enqueue(2, 3);
            world.changed = true;
            require(writer.tick(1).completed() == 0 && tiles[0] == 0, "changed material overwritten");
            world.changed = false;
            require(writer.tick(1).completed() == 0 && tiles[0] == 1, "stale flag or lost replacement");
            require("replacement".equals(chunk.get(3, 383, 1, TileWrapper.class).getData().getProperties()
                    .get("text")), "callback replacement deleted");
            require(writer.invalidate(p) && writer.tick(1).completed() == 1, "player invalidation");
            require(!writer.awaitsLoot(p) && tiles[0] == 1, "same-material replacement");
        }
    }

    private static void interruptPass(IrisEngine engine, TestWorld world, Mantle<Matter> mantle) {
        var chunk = mantle.getChunk(-1, 2);
        chunk.flag(REAL, true);
        put(chunk, 15, 1, 8, TileWrapper.class, tile("authored"));
        put(chunk, 10, 3, 9, Identifier.class, ID);
        put(chunk, 15, 1, 8, MatterUpdate.class, new MatterUpdate(true));
        put(chunk, 6, 73, 8, MatterUpdate.class, new MatterUpdate(true));
        for (int y : new int[]{12, 13}) put(chunk, 4, y, 7, MatterCavern.class,
                new MatterCavern(true, "", (byte) 1));
        List<String> order = new ArrayList<>();
        var callbacks = new Callbacks(t -> {
            require(t.position().equals(TARGET) && t.chunk().inUse() && t.chunk().isClaimed(ETCHED),
                    "signed coordinate or missing reference");
            order.add("tile");
            return order.size() == 1 ? DEFERRED : APPLIED;
        }, c -> {
            order.add("custom");
            if (order.size() == 3) throw new IOException("injected custom failure");
            return CustomResult.applied(TOKEN);
        }, u -> {
            order.add("loot:" + u.position().y());
            if (!u.position().equals(TARGET)) throw new SavedBiomeUnavailableException("loading", true);
            return APPLIED;
        }, world);
        var writer = DeferredChunkWriteProcessor.open(engine, world, callbacks);
        try (writer) {
            world.missing = true;
            writer.enqueue(-1, 2);
            int reads = world.reads;
            require(writer.tick(10).inspected() == 1 && world.reads == reads && order.isEmpty(), "missing corner");
            world.missing = false;
            require(writer.awaitsLoot(TARGET), "unguarded loot");
            require(writer.tick(1).completed() == 0 && !chunk.isFlagged(TILE), "tile deferral");
            var independent = mantle.getChunk(11, 9);
            independent.flag(REAL, true);
            writer.enqueue(11, 9);
            var failed = writer.tick(2);
            require(failed.failures() == 1 && failed.completed() == 1 && independent.isFlagged(ETCHED)
                    && chunk.isFlagged(TILE) && !chunk.isFlagged(CUSTOM)
                    && !chunk.inUse() && !chunk.isClaimed(ETCHED), "custom failure checkpoint or starvation");
            var report = writer.tick(1);
            require(report.failures() == 0 && report.queued() == 1, "pending saved biome");
            require(order.equals(List.of("tile", "tile", "custom", "custom", "loot:-63", "loot:9")),
                    "pass order " + order);
            require(world.fluids.equals(List.of(-51)), "highest exposed fluid " + world.fluids);
            checkpoint(chunk);
        }
        writer.close();
        require(writer.queuedChunks() == 0 && !engine.isClosed() && !mantle.isClosed(), "close ownership");
        try {
            writer.tick(1);
            throw new AssertionError("retired processor reused");
        } catch (IllegalStateException expected) {
            checkpoint(chunk);
        }
    }

    private static void checkpoint(MantleChunk<Matter> chunk) {
        require(!chunk.inUse() && !chunk.isClaimed(ETCHED) && !chunk.isClaimed(UPDATE), "leaked reference");
        require(chunk.isFlagged(TILE) && chunk.isFlagged(CUSTOM) && !chunk.isFlagged(UPDATE)
                && !chunk.isFlagged(ETCHED), "wrong durable flags");
        require(chunk.get(15, 1, 8, TileWrapper.class) == null && chunk.get(10, 3, 9, Identifier.class) == null
                && chunk.get(15, 1, 8, MatterUpdate.class) == null
                && chunk.get(6, 73, 8, MatterUpdate.class) != null, "wrong pending records");
        require(chunk.get(10, 3, 9, CustomBlockOwnership.class).entries().equals(List.of(TOKEN)), "lost receipt");
    }

    private static void finishReload(IrisEngine engine, TestWorld world, Mantle<Matter> mantle) {
        // The fixture explicitly reloads the persisted plate, as the external binding would.
        var chunk = mantle.getChunk(-1, 2);
        checkpoint(chunk);
        int[] filled = {0};
        var callbacks = new Callbacks(t -> unexpected(), c -> unexpected(), u -> {
            require(u.position().equals(new NativeBlockPoint(-10, 9, 40)), "replayed successful update");
            filled[0]++;
            return APPLIED;
        }, world);
        try (var writer = DeferredChunkWriteProcessor.open(engine, world, callbacks)) {
            writer.forcedChunkChanged(-1, 2, true);
            require(writer.tick(1).completed() == 1 && filled[0] == 1, "reopened retry");
            require(chunk.isFlagged(UPDATE) && chunk.isFlagged(ETCHED) && !chunk.inUse(), "completion flags");
            writer.enqueue(-1, 2);
            require(writer.tick(1).completed() == 1 && filled[0] == 1, "replayed etched chunk");
            require(writer.invalidate(new NativeBlockPoint(-6, -61, 41)), "invalidation denied");
            require(writer.tick(1).completed() == 0 && chunk.get(10, 3, 9, CustomBlockOwnership.class)
                    .entries().get(0).invalidated(), "unavailable provider lost token");
        }
    }

    private static TileWrapper tile(String value) {
        var values = new KMap<String, Object>();
        values.put("text", value);
        return new TileWrapper(new TileData("minecraft:chest", values));
    }

    private static <T> void put(MantleChunk<Matter> chunk, int x, int y, int z, Class<T> type, T value) {
        chunk.getOrCreate(y >> 4).<T>slice(type).set(x, y & 15, z, value);
    }

    private static <T> T unexpected() {
        throw new AssertionError("Unexpected deferred callback");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static final class TestWorld implements NativeWorld, BindingHooks {
        final Thread owner = Thread.currentThread();
        final NativeBlockState chest;
        final NativeBlockState stone;
        final List<Integer> fluids = new ArrayList<>();
        final Map<NativeBlockPoint, NativeBlockState> blocks = new HashMap<>();
        boolean active = true;
        boolean missing;
        boolean changed;
        int reads;

        TestWorld(NativeBlockState chest, NativeBlockState stone) {
            this.chest = chest;
            this.stone = stone;
        }

        @Override public String name() { return "minecraft:overworld"; }
        @Override public long seed() { return 104729L; }
        @Override public int minHeight() { return -64; }
        @Override public int maxHeight() { return 320; }
        @Override public Object nativeHandle() {
            require(owner == Thread.currentThread(), "off-owner handle read");
            return active ? this : null;
        }
        @Override public boolean isChunkLoaded(int x, int z) {
            require(nativeHandle() != null, "retired world");
            return !(missing && x == 0 && z == 3);
        }
        @Override public NativeBlockState getBlock(int x, int y, int z) {
            require(isChunkLoaded(x >> 4, z >> 4), "unloaded block");
            reads++;
            return blocks.getOrDefault(new NativeBlockPoint(x, y, z), changed || x == 0 ? stone : chest);
        }
        @Override public boolean isStorage(NativeBlockState state) { return state.isStorage(); }
        @Override public boolean isStorageChest(NativeBlockState state) { return state.isStorageChest(); }
        @Override public boolean isExposedFluid(NativeWorld world, NativeBlockPoint p, MatterCavern cavern) {
            return cavern.isWater();
        }
        @Override public ApplyResult refresh(UpdateRequest request) {
            require(request.cavern() != null, "unexpected refresh");
            fluids.add(request.position().y());
            return APPLIED;
        }
        @Override public void setBlock(int x, int y, int z, NativeBlockState block, int flags) { unexpected(); }
        @Override public NativeBiome getBiome(int x, int y, int z) { return unexpected(); }
        @Override public long getTime() { return 0; }
        @Override public boolean isStorming() { return false; }
        @Override public boolean isThundering() { return false; }
    }
}
