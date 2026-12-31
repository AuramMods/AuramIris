package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessorSmoke.TestWorld;
import art.arcane.iris.auram.engine.ForgeWorldManager.TileDemand;
import art.arcane.iris.auram.halls.HallDemandFixture;
import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.memory.HeapHeadroomMonitor;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.EngineWorldManagerProvider;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.runtime.PreservationRegistry;
import art.arcane.iris.integration.Identifier;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.IrisServices;
import art.arcane.iris.structure.object.FixtureTiles;
import art.arcane.iris.structure.object.IrisObjectPlacement;
import art.arcane.iris.structure.object.ObjectFixture;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.iris.world.storage.matter.TileWrapper;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.collection.KMap;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.matter.MatterUpdate;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Mapped smoke main. Supply --forge for the two checks requiring patched Forge classes. */
public final class ForgeWorldHooksSmoke {
    private static final BlockPos SPAWNER = new BlockPos(65 * 16 + 1, -61, 37);
    private static final BlockPos SIGN = SPAWNER.east();
    private static final BlockPos PLAIN = SPAWNER.east(16);
    private static final BlockPos VAULT_SIGN = new BlockPos(-65, -61, 37);

    private ForgeWorldHooksSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("auram-world-hooks-");
        try {
            changes();
            inventory();
            session(root, registries, null);
            session(root, registries, new WarmWorker());
            if (List.of(args).contains("--forge")) forgeOnly();
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeWorldHooksSmoke");
    }

    private static void session(Path root, RegistryAccess registries, WarmWorker worker) throws Exception {
        try (var platform = ForgePlatform.bind(root.resolve("iris"), registries, Thread.currentThread())) {
            var input = PilotPack.install(platform.packsFolder().toPath(), -64, 384, 384);
            var live = new TestWorld(hallState("irisworldgen:vault"), hallState("irisworldgen:trial_spawner"));
            live.blocks.put(point(SPAWNER), platform.registries().block("minecraft:spawner"));
            live.blocks.put(point(SIGN), platform.registries().block("minecraft:oak_sign"));
            var world = IrisWorld.builder().platformIdentity(live.name()).platformWorld(live).name("minecraft_overworld")
                    .worldFolder(root.toFile()).seed(104729L).minHeight(-64).maxHeight(320).build();
            var data = IrisData.openRuntime(input.toFile());
            var target = new EngineTarget(world, data.getDimensionLoader().load("auram"), data);
            if (worker != null) {
                EngineWorldManagerProvider provider = engine -> new ForgeWorldManager(engine,
                        (IrisResources) IrisServices.get(PreservationRegistry.class), worker, worker.heap, () -> worker.now);
                IrisServices.register(EngineWorldManagerProvider.class, provider);
            }
            var engine = new IrisEngine(target, IrisEngine.InitializationMode.RUNTIME);
            try {
                var mantle = engine.getMantle().getMantle();
                if (worker == null) {
                    var chunk = mantle.useChunk(-33, 2);
                    try {
                        chunk.flag(MantleFlag.REAL, true);
                        chunk.getOrCreate(0).<MatterUpdate>slice(MatterUpdate.class).set(1, 3, 5, new MatterUpdate(true));
                    } finally {
                        chunk.release();
                    }
                    var pack = OverworldPack.install(root.resolve("test-pack"));
                    storeHall(engine, pack, -1, "vault");
                    storeHall(engine, pack, 0, "breeze");
                    storePassive(engine, live, SPAWNER, ObjectFixture.of(null, "minecraft:skeleton", null, null));
                    storePassive(engine, live, SIGN, ObjectFixture.of(null, null, null, List.of("Dungeon", "", "", "")));
                    storePassive(engine, live, PLAIN, null);
                    storePassive(engine, live, VAULT_SIGN, null);
                    loot(pack, platform);
                } else {
                    require(!mantle.isChunkLoaded(-33, 2), "expected cold plate");
                    worker.checkWarmups(engine);
                    require(!mantle.isChunkLoaded(200, 200), "created absent plate");
                    require(!mantle.withLoadedChunk(-34, 2, c -> true), "created absent slot");
                    require(mantle.withLoadedChunk(-33, 2, c -> c.isFlagged(MantleFlag.REAL)
                            && c.get(1, 3, 5, MatterUpdate.class).isUpdate()), "lost persisted update");
                    worker.checkHall(engine, live, -1, "irisworldgen:vault");
                    worker.checkHall(engine, live, 0, "irisworldgen:trial_spawner");
                    worker.checkPassive(engine, live);
                }
            } finally {
                engine.close();
            }
        }
    }

    // Vanilla registries lack the two Forge blocks. Only their material keys are read by the tile pass.
    private static NativeBlockState hallState(String id) {
        return (NativeBlockState) Proxy.newProxyInstance(NativeBlockState.class.getClassLoader(),
                new Class<?>[]{NativeBlockState.class}, (proxy, method, args) -> {
                    if ("materialKey".equals(method.getName())) return id;
                    throw new AssertionError("Unexpected hall query " + method);
                });
    }

    private static void storeHall(IrisEngine engine, Path pack, int x, String name) throws Exception {
        var file = pack.resolve("snippet/object-block-replacer/proving-halls/" + name + ".json");
        var tile = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject("replace")
                .getAsJsonArray("palette").get(0).getAsJsonObject().getAsJsonObject("tileData");
        KMap<String, Object> properties = new Gson().fromJson(tile, new TypeToken<KMap<String, Object>>() {}.getType());
        var chunk = engine.getMantle().getMantle().useChunk(x >> 4, 2);
        try {
            chunk.flag(MantleFlag.REAL, true);
            chunk.getOrCreate(0).<TileWrapper>slice(TileWrapper.class).set(x & 15, 3, 5,
                    new TileWrapper(new TileData(tile.get("id").getAsString(), properties)));
        } finally {
            chunk.release();
        }
    }

    private static NativeBlockPoint point(BlockPos pos) {
        return new NativeBlockPoint(pos.getX(), pos.getY(), pos.getZ());
    }

    private static void storePassive(IrisEngine engine, TestWorld live, BlockPos pos, ObjectFixture fixture) {
        var chunk = engine.getMantle().getMantle().useChunk(pos.getX() >> 4, pos.getZ() >> 4);
        try {
            chunk.flag(MantleFlag.REAL, true);
            if (fixture != null) {
                var tile = FixtureTiles.saved(live.blocks.get(point(pos)), fixture);
                chunk.getOrCreate(0).<TileWrapper>slice(TileWrapper.class).set(pos.getX() & 15, 3, 5, new TileWrapper(tile));
            }
        } finally {
            chunk.release();
        }
    }

    private static CompoundTag promote(BlockEntity entity) {
        var pending = new CompoundTag();
        ForgeGeneratedEntity.stamp(pending, entity.getBlockPos(), entity.getBlockState());
        entity.load(pending);
        // Vanilla-first mapped tests have no Forge persistentData field. Keep its exact stamp alongside the entity.
        return pending.getCompound("ForgeData");
    }

    // Hold submissions so a simulated collection can occur before the actual maintenance read.
    private static final class WarmWorker extends ScheduledThreadPoolExecutor {
        final HeapHeadroomMonitor heap = new HeapHeadroomMonitor(name -> null, Set.of(), Set.of(), 60, 100, 90);
        final ArrayDeque<Runnable> reads = new ArrayDeque<>();
        long now;

        WarmWorker() { super(1); }
        @Override public void execute(Runnable task) { reads.add(task); }

        void runRead() throws Exception {
            require(reads.size() == 1, "expected one queued read, got " + reads.size());
            schedule(reads.remove(), 0, TimeUnit.SECONDS).get(30, TimeUnit.SECONDS);
        }

        // The sign has a stamp but no payload. Its plate also holds a vault outside this player window.
        void checkVaultCooldown(IrisEngine engine, DeferredChunkWriteProcessor processor) throws Exception {
            var manager = (ForgeWorldManager) engine.getWorldManager();
            var mantle = engine.getMantle().getMantle();
            var sign = new SignBlockEntity(VAULT_SIGN, Blocks.OAK_SIGN.defaultBlockState());
            var stamp = promote(sign);
            var key = new ChunkKey(VAULT_SIGN.getX() >> 4, VAULT_SIGN.getZ() >> 4);
            var interests = new ForgeChunkInterests();
            Runnable visit = () -> interests.checkTiles(key, processor, manager, Map.of(VAULT_SIGN, sign),
                    (pos, entity) -> stamp);
            processor.setPlayers(List.of(key));
            visit.run();
            runRead();
            require(mantle.isChunkLoaded(-1, 2) && processor.tick(1).completed() == 1, "sign did not load vault plate");
            processor.setPlayers(List.of());
            mantle.trim(-1);
            mantle.unloadTectonicPlate(Integer.MAX_VALUE);
            require(!mantle.isChunkLoaded(-1, 2) && manager.underPressure(), "expected a cold vault under pressure");
            processor.setPlayers(List.of(key));
            for (int tick = 0; tick < 160; tick++) {
                now += TimeUnit.MILLISECONDS.toNanos(50);
                visit.run();
            }
            require(reads.isEmpty(), "passive probe bypassed its own cooldown");
            processor.setPlayers(List.of());
        }

        void checkHall(IrisEngine engine, TestWorld live, int x, String id) throws Exception {
            var manager = (ForgeWorldManager) engine.getWorldManager();
            var mantle = engine.getMantle().getMantle();
            var pos = new BlockPos(x, -61, 37);
            int cx = x >> 4;
            require(heap.pressure() > 0 && !mantle.isChunkLoaded(cx, 2), "expected pressure and a cold hall");
            var stamp = new CompoundTag();
            stamp.putString("block", id);
            stamp.putLong("pos", pos.asLong());
            var data = new CompoundTag();
            data.put("irisworldgen:generated", stamp);
            var hall = new HallDemandFixture(pos, id);
            var callbacks = new DeferredChunkWriteProcessor.Callbacks(tile -> {
                require(tile.position().x() == x && tile.position().y() == -61 && tile.position().z() == 37,
                        "wrong hall position");
                var payload = tile.tile().getProperties();
                require(id.equals(payload.get("id")) && hall.apply(ForgeTileLootCallbacks.compound(payload)),
                        "hall rejected the authored payload");
                return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
            }, custom -> { throw new AssertionError("custom"); }, loot -> { throw new AssertionError("loot"); }, live);
            try (var processor = DeferredChunkWriteProcessor.open(engine, live, callbacks)) {
                ForgeDeferredWrites.requestHallConfig(pos, id, id, new CompoundTag(), processor, manager);
                ForgeDeferredWrites.requestHallConfig(pos.above(), id, id, data, processor, manager);
                ForgeDeferredWrites.requestHallConfig(pos, id, "minecraft:spawner", data, processor, manager);
                stamp.putBoolean("tile", true);
                ForgeDeferredWrites.requestHallConfig(pos, id, id, data, processor, manager);
                stamp.remove("tile");
                live.missing = true;
                ForgeDeferredWrites.requestHallConfig(pos, id, id, data, processor, manager);
                live.missing = false;
                require(reads.isEmpty() && processor.queuedChunks() == 0, "invalid hall requested work");

                Runnable request = () -> ForgeDeferredWrites.requestHallConfig(pos, id, id, data, processor, manager);
                require(!hall.ready(false, request) && reads.isEmpty(), "wrong key or absent player triggered demand");
                boolean vault = id.equals("irisworldgen:vault");
                if (vault) {
                    checkVaultCooldown(engine, processor);
                } else {
                    // The sign's cooldown expired. A trial spawner must take this queued probe's slot.
                    processor.requestTileConfig(VAULT_SIGN.getX() >> 4, 2, manager, TileDemand.PASSIVE);
                    require(reads.size() == 1, "passive sign did not recover after cooldown");
                }
                processor.enqueue(99, 99);
                for (int tick = 0; tick < 20; tick++) {
                    manager.prefetch(mantle, cx, 2);
                    require(!hall.ready(true, request), "hall activated before its configuration arrived");
                    if (tick == 0) require(reads.size() == 1, "passive probe blocked first Hall request");
                }
                require(!mantle.isChunkLoaded(cx, 2), "synchronous hall read");
                runRead();
                require(mantle.isChunkLoaded(cx, 2), "queued passive probe displaced a Hall request");
                if (vault) {
                    // A different plate can finish loading before the owner gets its next tick.
                    processor.requestTileConfig(PLAIN.getX() >> 4, 2, manager, TileDemand.PASSIVE);
                    runRead();
                } else {
                    int signX = VAULT_SIGN.getX() >> 4;
                    require(!mantle.isChunkLoaded(signX, 2), "displaced sign was read alongside the spawner");
                    processor.requestTileConfig(signX, 2, manager, TileDemand.PASSIVE);
                    require(reads.size() == 1, "displaced sign could not retry immediately");
                    runRead();
                    require(mantle.isChunkLoaded(signX, 2), "retried sign plate stayed cold");
                }
                require(processor.tick(1).completed() == 1 && hall.ready(true, () -> {
                    throw new AssertionError("configured hall requested another read");
                }), "cold hall did not receive its configuration ahead of background hints");
                mantle.trim(-1);
                mantle.unloadTectonicPlate(Integer.MAX_VALUE);
                require(!mantle.isChunkLoaded(cx, 2), "failed to evict hall");
                if (!vault) {
                    require(!mantle.isChunkLoaded(VAULT_SIGN.getX() >> 4, 2), "failed to evict sign");
                    processor.requestTileConfig(VAULT_SIGN.getX() >> 4, 2, manager, TileDemand.PASSIVE);
                    require(reads.isEmpty(), "completed sign read lost its cooldown");
                }
                for (int tick = 0; tick < 29; tick++) {
                    now += TimeUnit.MILLISECONDS.toNanos(500);
                    ForgeDeferredWrites.requestHallConfig(pos, id, id, data, processor, manager);
                }
                require(reads.isEmpty(), "stale pending hall bypassed backoff");
            }
        }

        void checkPassive(IrisEngine engine, TestWorld live) throws Exception {
            var manager = (ForgeWorldManager) engine.getWorldManager();
            var mantle = engine.getMantle().getMantle();
            var target = new ChunkKey(65, 2);
            var player = new ChunkKey(66, 2);
            require(manager.underPressure() && !mantle.isChunkLoaded(65, 2), "expected cold dungeon under pressure");
            var spawner = new SpawnerBlockEntity(SPAWNER, Blocks.SPAWNER.defaultBlockState());
            var sign = new SignBlockEntity(SIGN, Blocks.OAK_SIGN.defaultBlockState());
            var plain = new SignBlockEntity(PLAIN, Blocks.OAK_SIGN.defaultBlockState());
            var stamps = Map.of(SPAWNER, promote(spawner), SIGN, promote(sign), PLAIN, promote(plain));
            require(ForgeGeneratedEntity.pendingPassiveTile(SIGN, sign, (pos, entity) -> stamps.get(pos)),
                    "sign cannot request its own configuration");
            var chest = new ChestBlockEntity(SIGN.above(), Blocks.CHEST.defaultBlockState());
            var chestStamp = promote(chest);
            require(!ForgeGeneratedEntity.pendingPassiveTile(chest.getBlockPos(), chest, (pos, entity) -> chestStamp),
                    "storage bypassed its interaction gate");
            var entities = new LinkedHashMap<BlockPos, BlockEntity>();
            for (int i = 0; i < 16; i++) {
                var pos = SPAWNER.above(i + 1);
                entities.put(pos, new SpawnerBlockEntity(pos, spawner.getBlockState()));
            }
            entities.put(SPAWNER, spawner);
            entities.put(SIGN, sign);
            var interests = new ForgeChunkInterests();
            var callbacks = new DeferredChunkWriteProcessor.Callbacks(tile -> {
                var p = tile.position();
                var pos = new BlockPos(p.x(), p.y(), p.z());
                var entity = entities.get(pos);
                require(new ForgeGeneratedEntity.Target(null, entity).pristine(), "non-pristine passive tile");
                ForgeTileLootCallbacks.loadVanillaTile(entity, pos, ForgeGeneratedEntity.typeId(entity),
                        ForgeTileLootCallbacks.compound(tile.tile().getProperties()));
                stamps.get(pos).getCompound("irisworldgen:generated").putBoolean("tile", true);
                return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
            }, custom -> { throw new AssertionError("custom"); }, loot -> { throw new AssertionError("loot"); }, live);
            try (var processor = DeferredChunkWriteProcessor.open(engine, live, callbacks)) {
                var unowned = new CompoundTag();
                Runnable visit = () -> interests.checkTiles(target, processor, manager, entities,
                        (pos, entity) -> stamps.getOrDefault(pos, unowned));
                processor.setForcedChunks(List.of(target));
                visit.run();
                visit.run();
                require(reads.isEmpty(), "forced ticket caused a passive read");
                processor.setPlayers(List.of(player));
                visit.run();
                require(reads.isEmpty(), "unowned tiles triggered demand or probe exceeded budget");
                visit.run();
                require(!mantle.isChunkLoaded(65, 2), "owner loaded cold dungeon synchronously");
                runRead();
                require(processor.tick(1).completed() == 1, "dungeon tile demand lost priority");
                require("minecraft:skeleton".equals(spawner.saveWithoutMetadata().getCompound("SpawnData")
                        .getCompound("entity").getString("id")), "cold skeleton payload missing");
                require("Dungeon".equals(sign.getFrontText().getMessage(0, false).getString()), "cold sign text missing");
                processor.tick(9);
                mantle.trim(-1);
                mantle.unloadTectonicPlate(Integer.MAX_VALUE);
                require(!mantle.isChunkLoaded(65, 2), "dungeon plate not evicted");
                for (int tick = 0; tick < 1200; tick++) {
                    now += TimeUnit.MILLISECONDS.toNanos(50);
                    visit.run();
                    interests.checkTiles(player, processor, manager, Map.of(PLAIN, plain), (pos, e) -> stamps.get(pos));
                    interests.checkTiles(new ChunkKey(66, 1), processor, manager, Map.of(), (pos, e) -> unowned);
                    processor.tick(1);
                }
                require(reads.isEmpty(), "settled tiles or empty hints churned after eviction");
                processor.setPlayers(List.of());
                processor.setPlayers(List.of(player));
                require(processor.needsTileProbe(target), "stale settlement after player returned");
                visit.run();
                visit.run();
                require(reads.isEmpty(), "completed tile receipts triggered a read after player returned");
                var moved = stamps.get(PLAIN);
                require(!ForgeGeneratedEntity.pendingPassiveTile(SIGN, sign, (pos, entity) -> moved),
                        "stamp from a different position triggered demand");
                moved.getCompound("irisworldgen:generated").putBoolean("loot", true);
                require(!ForgeGeneratedEntity.pendingPassiveTile(PLAIN, plain, (pos, entity) -> moved),
                        "spent loot receipt triggered demand");
            }
        }

        void checkWarmups(IrisEngine engine) throws Exception {
            var manager = (ForgeWorldManager) engine.getWorldManager();
            var mantle = engine.getMantle().getMantle();
            manager.prefetch(mantle, -34, 2);
            heap.override(50);
            runRead();
            require(!mantle.isChunkLoaded(-33, 2), "queued hint ignored new pressure");

            manager.warm(mantle, -33, 2);
            runRead();
            require(mantle.isChunkLoaded(-33, 2), "demand blocked by pressure or cooldown");
            mantle.trim(-1);
            mantle.unloadTectonicPlate(Integer.MAX_VALUE);
            require(!mantle.isChunkLoaded(-33, 2), "fixture did not evict the plate");

            // Explicit demand for another chunk of the same plate still serves the probe.
            require(manager.warmTile(mantle, -34, 2, TileDemand.PASSIVE), "missing queued passive request");
            manager.warm(mantle, -33, 2);
            runRead();
            require(mantle.isChunkLoaded(-33, 2), "same-plate replacement did not load");
            mantle.trim(-1);
            mantle.unloadTectonicPlate(Integer.MAX_VALUE);
            require(!mantle.isChunkLoaded(-33, 2) && !manager.warmTile(mantle, -34, 2, TileDemand.PASSIVE),
                    "same-plate replacement lost its passive cooldown");

            for (int tick = 0; tick < 1200; tick++) {
                now += TimeUnit.MILLISECONDS.toNanos(50);
                manager.prefetch(mantle, -34 + tick % 2, 2);
            }
            require(reads.isEmpty(), "stationary interests resubmitted an evicted plate under pressure");

            heap.override(90);
            manager.prefetch(mantle, -34, 2);
            runRead();
            require(mantle.isChunkLoaded(-33, 2), "stationary interest did not recover");
            mantle.trim(-1);
            mantle.unloadTectonicPlate(Integer.MAX_VALUE);
            require(!mantle.isChunkLoaded(-33, 2), "second eviction failed");
            now += TimeUnit.SECONDS.toNanos(3);
            manager.prefetch(mantle, -33, 2);
            require(reads.isEmpty(), "another chunk bypassed plate backoff");
            manager.prefetch(mantle, 200, 200);
            runRead();
            now += TimeUnit.SECONDS.toNanos(12);
            manager.prefetch(mantle, -34, 2);
            require(reads.size() == 1, "stationary hint did not retry after backoff");
            heap.override(50);
            manager.warm(mantle, -33, 2);
            runRead();
            require(mantle.isChunkLoaded(-33, 2), "queued hint swallowed explicit demand");
        }
    }

    private static void loot(Path installed, ForgePlatform platform) {
        var pack = IrisData.openRuntime(installed.toFile());
        try {
            var placement = IrisObjectPlacement.filledFrom("buildings/ruin");
            var table = ForgeTileLootCallbacks.pickPlacement(placement, pack,
                    platform.registries().block("minecraft:chest"), LootDraw.containerRng(104729L, -1, 65, 16));
            require(table != null && "buildings/ruin".equals(table.getLoadKey()), "missing barn loot");
            var a = new SimpleContainer(27);
            var b = new SimpleContainer(27);
            var pos = new BlockPos(-1, 65, 16);
            ForgeIrisLoot.fill(a, List.of(table), 104729L, pos);
            ForgeIrisLoot.fill(b, List.of(table), 104729L, pos);
            require(!a.isEmpty(), "empty barn chest");
            for (int i = 0; i < 27; i++) require(ItemStack.matches(a.getItem(i), b.getItem(i)), "unstable slot " + i);
        } finally {
            pack.close();
        }
    }

    private static void inventory() {
        var staged = new SimpleContainer(3);
        staged.setItem(0, new ItemStack(Items.BONE, 5));
        staged.setItem(1, new ItemStack(Items.PAPER, 3));
        var destination = new SimpleContainer(3);
        destination.setItem(2, new ItemStack(Items.EMERALD));
        require(!ForgeTileLootCallbacks.commitItems(destination, staged)
                && destination.getItem(0).isEmpty() && destination.getItem(2).is(Items.EMERALD), "occupied inventory");
        destination.clearContent();
        require(ForgeTileLootCallbacks.commitItems(destination, staged), "failed native commit");
        require(!ForgeTileLootCallbacks.commitItems(destination, staged)
                && destination.getItem(0).getCount() == 5, "duplicate native fill");
        var reactive = new SimpleContainer(3) {
            @Override public void setItem(int slot, ItemStack item) {
                super.setItem(slot, item);
                if (slot == 0) super.setItem(1, new ItemStack(Items.EMERALD));
            }
        };
        require(ForgeTileLootCallbacks.commitItems(reactive, staged) && reactive.getItem(1).is(Items.EMERALD),
                "overwrote mod slot during commit");
    }

    private static void changes() {
        var chest = Blocks.CHEST.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        require(ForgeDeferredWrites.replaced(chest, true, chest, false), "same-material replacement");
        require(ForgeDeferredWrites.replaced(chest, true, stone, false), "changed-material replacement");
        require(!ForgeDeferredWrites.replaced(chest, true, chest, true), "cancelled break");
        require(!ForgeDeferredWrites.replaced(stone, false, stone, false), "unchanged block");
        BlockPos pos = new BlockPos(-1, -63, 0);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT).setValue(ChestBlock.FACING, Direction.NORTH);
        require(pos.east().equals(ForgeDeferredWrites.partner(left, pos)), "signed double-chest seam");
        var pending = new CompoundTag();
        ForgeGeneratedEntity.stamp(pending, pos, Blocks.OAK_WALL_SIGN.defaultBlockState());
        require("minecraft:sign".equals(pending.getString("id")) && ForgeGeneratedEntity.stamped(pending),
                "wall sign must use entity type id");
        require(ForgeGeneratedEntity.resolve(BuiltInRegistries.BLOCK, Identifier.fromString("minecraft:stone"))
                .nativeHandle() == stone, "native block lookup");
        require(ForgeGeneratedEntity.resolve(BuiltInRegistries.BLOCK, Identifier.fromString("unknown:fixture")) == null,
                "unregistered provider accepted");
        var budget = new ForgeDeferredWrites.Budget();
        require(!budget.take(), "budget before tick");
        budget.begin();
        require(budget.take(), "no first attempt");
        for (int i = 0; i < 7; i++) budget.take();
        require(!budget.take(), "native callback cap");
    }

    /** These APIs are added by Forge and are absent from vanilla-first classpaths. */
    private static void forgeOnly() {
        var data = new ForcedChunksSavedData();
        var interests = new ForgeChunkInterests();
        for (int x = -32; x < 32; x++) data.getChunks().add(ChunkPos.asLong(x, -1));
        var first = interests.sample(data, true);
        var second = interests.sample(data, true);
        require(first.size() == 32 && second.size() == 32 && first.stream().noneMatch(second::contains),
                "ticket window starved");
        data.getChunks().clear();
        require(interests.sample(data, false).isEmpty(), "expired ticket");
        var pos = new BlockPos(-1, 71, 16);
        var state = Blocks.CHEST.defaultBlockState();
        var tag = new CompoundTag();
        ForgeGeneratedEntity.stamp(tag, pos, state);
        var created = BlockEntity.loadStatic(pos, state, tag);
        require(created != null && ForgeGeneratedEntity.owns(created, pos), "lost promotion stamp");
        var reloaded = BlockEntity.loadStatic(pos, state, created.saveWithFullMetadata());
        require(reloaded != null && ForgeGeneratedEntity.owns(reloaded, pos), "lost disk stamp");
        require(!ForgeGeneratedEntity.owns(reloaded, pos.west()), "moved carrier");
        require(ForgeGeneratedEntity.pendingOwner(reloaded, pos), "unused chest omitted from open gate");
        reloaded.getPersistentData().getCompound("irisworldgen:generated").putBoolean("loot", true);
        var spent = BlockEntity.loadStatic(pos, state, reloaded.saveWithFullMetadata());
        require(spent != null && ForgeGeneratedEntity.owns(spent, pos)
                && !ForgeGeneratedEntity.pendingOwner(spent, pos), "spent chest replay after save");
        require(!ForgeGeneratedEntity.owns(new net.minecraft.world.level.block.entity.ChestBlockEntity(pos, state), pos),
                "new player chest owned");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
