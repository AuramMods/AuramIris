package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.InitialMarkerMatter.Receipt;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.decoration.IrisSurface;
import art.arcane.iris.generation.runtime.BiomeEnvironment;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.runtime.MarkerSpot;
import art.arcane.iris.integration.Identifier;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.value.IrisPosition;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.entity.IrisMarker;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterMarker;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A real saved mantle and the bundled 4024 loader. Only live level queries and insertion are simulated. */
public final class ForgeInitialMarkerSmoke {
    private static final ChunkKey KEY = new ChunkKey(-3, 2);
    private static final String CAPTAIN = "raiders/captain";
    private static final String WATCH = "raiders/watch";
    private static final String GUARD = "sunken-palace/guard";

    private ForgeInitialMarkerSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = AuramEngineSmoke.vanillaRegistries();
        var root = Files.createTempDirectory("iris-marker-");
        try {
            fluids();
            session(root, registries, false);
            session(root, registries, true);
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeInitialMarkerSmoke");
    }

    private static void session(Path root, RegistryAccess registries, boolean reopen) throws Exception {
        try (var platform = ForgePlatform.bind(root.resolve("iris"), registries, Thread.currentThread())) {
            InitialMarkerMatter.register();
            // A small terrain-only engine ensures that loading a marker/entity from the current
            // engine instead of the saved biome's data would fail this fixture.
            var pilot = PilotPack.install(platform.packsFolder().toPath(), -64, 384, 384);
            var target = IrisWorld.builder().platformIdentity("minecraft:overworld").name("minecraft_overworld")
                    .worldFolder(root.toFile()).minHeight(-64).maxHeight(320).seed(104729L).build();
            var data = IrisData.openRuntime(pilot.toFile());
            var dimension = data.getDimensionLoader().load("auram");
            var engine = new IrisEngine(new EngineTarget(target, dimension, data), IrisEngine.InitializationMode.RUNTIME);
            try {
                var pack = IrisData.openRuntime(OverworldPack.install(root.resolve("pack")).toFile());
                try {
                    ForgeIrisLoot.install(pack);
                    var environment = new BiomeEnvironment(1L, data.getBiomeLoader().load("basin"),
                            data.getRegionLoader().load("tidewater"), dimension, pack);
                    var fixture = new Fixture(engine, environment);
                    var breaks = new Fixture(engine, environment);
                    var carpet = platform.registries().block("minecraft:brown_carpet");
                    if (reopen) {
                        breaks.reopenBreaks(root, carpet);
                        fixture.reopen();
                    } else {
                        fixture.firstVisit();
                        fixture.retainedGroupBreak();
                        fixture.placementsBeforeSpawn(platform.registries().block("minecraft:orange_carpet"));
                        fixture.indirectLoss(root, platform.registries().block("minecraft:orange_carpet"));
                        breaks.breaksBeforeSpawn(root, carpet);
                    }
                    breaks.pass.close();
                    require(engine.getData() == data, "biome scope leaked into the engine");
                    fixture.pass.close();
                    require(!fixture.chunk.inUse(), "leaked use reference");
                } finally {
                    pack.close();
                }
            } finally {
                engine.close();
            }
        }
    }

    private record Attempt(String key, BlockPos marker, BlockPos feet, int ordinal, long seed) {}

    private static final class Fixture implements InitialMarkerPass.World {
        final IrisEngine engine;
        final BiomeEnvironment environment;
        final MantleChunk<Matter> chunk;
        final InitialMarkerPass pass;
        final List<Attempt> attempts = new ArrayList<>();
        final List<BlockPos> lookups = new ArrayList<>();
        MarkerBreaks breaks = new MarkerBreaks();
        NativeBlockState liveCarrier;
        boolean enabled = true;
        boolean missing;
        boolean unloaded;
        boolean loading;
        boolean permanentlyUnavailable;
        boolean obstructed;
        boolean redirect;
        boolean replace;
        boolean reenter;
        boolean wet = true;
        int fluidChecks;
        int prefetched;
        int warmed;

        Fixture(IrisEngine engine, BiomeEnvironment environment) {
            this.engine = engine;
            this.environment = environment;
            this.chunk = engine.getMantle().getMantle().getChunk(KEY.x(), KEY.z());
            this.pass = new InitialMarkerPass(engine, this);
        }

        @Override public boolean enabled() { return enabled; }
        @Override public boolean loaded(int x, int z) {
            if (unloaded && x == 1024 && z == 1024) return false;
            return !missing || x != KEY.x() + 1 || z != KEY.z() - 1;
        }
        @Override public void prefetch(ChunkKey key) { prefetched++; }
        @Override public void warm(ChunkKey key) { warmed++; }

        @Override public BiomeEnvironment environment(int x, int y, int z) {
            require(!Thread.holdsLock(chunk), "environment under chunk lock");
            lookups.add(new BlockPos(x, y, z));
            if (loading || permanentlyUnavailable) throw new SavedBiomeUnavailableException("fixture", loading);
            return environment;
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            require(loaded(pos.getX() >> 4, pos.getZ() >> 4), "read unloaded placement");
            return Blocks.ORANGE_CARPET.defaultBlockState();
        }

        @Override public boolean pendingBreak(BlockPos marker) { return breaks.pending(marker); }

        @Override public boolean matches(BlockPos marker, NativeBlockState carrier) {
            return liveCarrier != null && carrier.materialKey().equals(liveCarrier.materialKey());
        }

        @Override public MarkerSpot.Room at(IrisPosition p) {
            if (replace) {
                replace = false;
                put(0, 3, 5, WATCH);
            }
            if (obstructed || redirect && (p.getY() < -40 || p.getX() == -44 && p.getY() == -39)) {
                return MarkerSpot.Room.BLOCKED;
            }
            return MarkerSpot.Room.DRY;
        }

        @Override public boolean fluid(BlockPos spawn, IrisEntity entity) {
            fluidChecks++;
            return wet;
        }

        @Override public void spawn(BlockPos marked, BlockPos feet, IrisEntity entity, RNG rng, int ordinal) {
            require(!Thread.holdsLock(chunk) && chunk.inUse(), "native call under lock or without pin");
            require(engine.getData() == environment.data(), "wrong biome environment during insertion");
            int y = marked.getY() + 64;
            require(chunk.get(marked.getX(), y, marked.getZ(), Receipt.class) == Receipt.ATTEMPTED,
                    "native attempt preceded its claim");
            if (CAPTAIN.equals(entity.getLoadKey())) {
                require(chunk.get(marked.getX(), y, marked.getZ(), MatterMarker.class) == null, "late exhaustion");
            }
            attempts.add(new Attempt(entity.getLoadKey(), marked, feet, ordinal, rng.getSeed()));
            if (reenter) {
                reenter = false;
                pass.offer(KEY);
                pass.tick();
                require(attempts.size() == 1, "recursive spawn");
            }
        }

        private void put(int x, int y, int z, String key) {
            chunk.getOrCreate(y >> 4).<MatterMarker>slice(MatterMarker.class).set(x, y & 15, z, new MatterMarker(key));
        }

        private void visit() {
            pass.offer(KEY);
            pass.offer(KEY);
            pass.tick();
            require(!chunk.inUse(), "chunk still pinned between ticks");
        }

        private void firstVisit() {
            var cold = new InitialMarkerPass(engine, this);
            cold.offer(new ChunkKey(1024, 1024));
            cold.tick();
            cold.close();
            require(prefetched == 1 && warmed == 0 && !engine.getMantle().getMantle().isChunkLoaded(1024, 1024),
                    "cold marker scan forced a demand read");
            put(4, 24, 4, CAPTAIN);
            put(1, 12, 0, "cave_floor");
            put(1, 13, 0, "cave_ceiling");
            visit();
            require(lookups.isEmpty(), "unreal chunk");
            chunk.flag(MantleFlag.REAL, true);
            chunk.flag(MantleFlag.INITIAL_SPAWNED_MARKER, true);
            visit();
            chunk.flag(MantleFlag.INITIAL_SPAWNED_MARKER, false);
            enabled = false;
            visit();
            enabled = true;
            missing = true;
            visit();
            require(lookups.isEmpty(), "completed, disabled, cave or unsafe site resolved");
            loading = true;
            missing = false;
            visit();
            require(lookups.equals(List.of(new BlockPos(-44, 24, 36))) && attempts.isEmpty(), "wrong local Y");
            require(chunk.get(4, 24, 4, Receipt.class) == null, "pending marker consumed");
            loading = false;
            redirect = reenter = true;
            pass.tick(); // Same hint survives a pending biome read.
            long seed = EntitySpawnSeed.marker(engine.getSeedManager().getEntity(), -44, -40, 36).getSeed();
            var expected = new Attempt(CAPTAIN, new BlockPos(-44, -40, 36), new BlockPos(-43, -40, 36),
                    0, EntitySpawnSeed.entity(seed, 0).getSeed());
            require(attempts.equals(List.of(expected)), "redirect, seed or definition " + attempts);
            redirect = false;
            visit();
            require(attempts.size() == 1, "duplicate first group");
            require(chunk.get(1, 12, 0, MatterMarker.class) != null
                    && chunk.get(1, 13, 0, MatterMarker.class) != null, "lost cave markers");

            put(3, 14, 8, CAPTAIN);
            permanentlyUnavailable = true;
            visit();
            require(chunk.get(3, 14, 8, MatterMarker.class) != null, "unavailable consumed");
            permanentlyUnavailable = false;
            obstructed = true;
            visit();
            require(chunk.get(3, 14, 8, MatterMarker.class) == null && attempts.size() == 1, "blocked site");
            obstructed = false;
            put(4, 24, 4, CAPTAIN);
            visit();
            require(attempts.size() == 1, "replayed an already attempted marker");
            put(4, 24, 5, WATCH);
            put(4, 24, 3, "mansion/master");
            put(3, 75, 9, "pyramids/king");
            put(4, 20, 9, WATCH);
            for (int i = 0; i < 6; i++) visit();
            require(attempts.stream().map(Attempt::key).toList().equals(List.of(CAPTAIN, "pyramids/king",
                    "raiders/pillager", "mansion/master", "raiders/pillager")), "XYZ ordering " + attempts);
            require(attempts.get(1).feet().equals(new BlockPos(-45, 12, 41)), "absolute feet Y");
            require(chunk.get(4, 24, 5, MatterMarker.class) != null, "non-exhausting marker removed");
            testGroup();
            replacement();
            weightedAndExhaustion();
            dense();
            require(!chunk.isFlagged(MantleFlag.INITIAL_SPAWNED_MARKER)
                    && !chunk.isFlagged(MantleFlag.INITIAL_SPAWNED)
                    && !chunk.isFlagged(MantleFlag.ETCHED), "claimed unrelated work");
            choices(environment);
        }

        private void testGroup() {
            int from = attempts.size();
            put(2, 51, 7, "pagoda/koi");
            visit();
            var rng = EntitySpawnSeed.marker(engine.getSeedManager().getEntity(), -46, -13, 39);
            int count = LootDraw.inclusive(rng, 3, 5);
            require(attempts.size() == from + count && fluidChecks == count, "inclusive koi count");
            for (int i = 0; i < count; i++) {
                var call = attempts.get(from + i);
                require(call.ordinal == i && call.seed == EntitySpawnSeed.entity(rng.getSeed(), i).getSeed(),
                        "wrong ordinal stream");
            }
            wet = false;
            put(8, 51, 2, GUARD);
            visit();
            visit();
            require(fluidChecks > count && attempts.size() == from + count, "dry fluid marker spawned");
            require(chunk.get(8, 51, 2, Receipt.class) == Receipt.ATTEMPTED
                    && chunk.get(8, 51, 2, MatterMarker.class) != null, "repeat pool lost");
            require(!environment.data().getSpawnerLoader().load(GUARD).getSpawns().isEmpty(), "repeat fixture");
        }

        private void replacement() {
            int from = attempts.size();
            put(0, 3, 5, CAPTAIN);
            replace = true;
            visit();
            require(attempts.size() == from && chunk.get(0, 3, 5, Receipt.class) == null
                    && WATCH.equals(chunk.get(0, 3, 5, MatterMarker.class).getTag()), "consumed replacement");
            visit();
            require(attempts.size() == from + 1 && "raiders/pillager".equals(attempts.get(from).key), "stale plan");
        }

        private void weightedAndExhaustion() {
            for (int i = 0; i < 16; i++) {
                int from = attempts.size();
                put(9, 57, i, "buildings/horse");
                visit();
                var rng = EntitySpawnSeed.marker(engine.getSeedManager().getEntity(), -39, -7, 32 + i);
                // The real 1/3 rarity pair expands to 4 horse entries and 1 donkey.
                String key = rng.nextInt(5) < 4 ? "buildings/horse" : "buildings/donkey";
                require(attempts.size() == from + 1 && key.equals(attempts.get(from).key), "weighted choice");

                from = attempts.size();
                put(10, 57, i, "pyramids/husk");
                visit();
                rng = EntitySpawnSeed.marker(engine.getSeedManager().getEntity(), -38, -7, 32 + i);
                boolean exhaust = EntitySpawnSeed.entity(rng.getSeed(), -1).nextDouble() < 0.25;
                require(attempts.size() == from + LootDraw.inclusive(rng, 1, 2)
                        && (chunk.get(10, 57, i, MatterMarker.class) == null) == exhaust, "husk exhaustion stream");
            }
        }

        private void dense() {
            int from = attempts.size();
            for (int i = 65; i >= 0; i--) put(6, 95 + (i >> 4), i & 15, WATCH);
            for (int i = 0; i < 70; i++) visit();
            require(attempts.size() == from + 66, "lost or replayed a batch");
            for (int i = 0; i < 66; i++) {
                require(attempts.get(from + i).marker.equals(new BlockPos(-42, 31 + (i >> 4), 32 + (i & 15))),
                        "batch order at " + i);
            }
            // A larger authored group must split without rerolling the selection or restarting ordinal zero.
            var entry = environment.data().getSpawnerLoader().load("pagoda/koi").getInitialSpawns().get(0);
            wet = true;
            from = attempts.size();
            try {
                entry.setMinSpawns(10).setMaxSpawns(10);
                put(5, 50, 5, "pagoda/koi");
                visit();
                require(attempts.size() == from + 8, "unbounded group");
                visit();
                require(attempts.size() == from + 10 && attempts.get(from + 9).ordinal == 9, "group continuation");
            } finally {
                entry.setMinSpawns(3).setMaxSpawns(5);
            }
        }

        private void retainedGroupBreak() {
            int from = attempts.size();
            var entry = environment.data().getSpawnerLoader().load(WATCH).getInitialSpawns().get(0);
            int min = entry.getMinSpawns();
            int max = entry.getMaxSpawns();
            try {
                entry.setMinSpawns(10).setMaxSpawns(10);
                put(12, 35, 5, WATCH);
                visit();
                require(attempts.size() == from + 8, "retained group fixture");
                breaks.removalResult(engine, new BlockPos(-36, -29, 37), true);
                breaks.tick(engine, this);
                visit();
                visit();
                require(attempts.size() == from + 8 && chunk.get(12, 35, 5, MatterMarker.class) == null
                        && chunk.get(12, 35, 5, Receipt.class) == Receipt.ATTEMPTED, "continued after break");
            } finally {
                entry.setMinSpawns(min).setMaxSpawns(max);
            }
        }

        private void placementsBeforeSpawn(NativeBlockState carpet) {
            int from = attempts.size();
            var settings = IrisSettings.get().getWorld();
            boolean updates = settings.postLoadBlockUpdates;
            var air = Blocks.AIR.defaultBlockState();
            var repaired = new BlockPos(-35, -29, 32);
            var direct = repaired.south();
            var canceled = direct.south();
            var reverted = canceled.south();
            var optedOut = reverted.south();
            var marker = environment.data().getMarkerLoader().load("pyramids/husk");
            require(marker.isRemoveOnChange(), "pyramid opt-out default");
            for (int z = 0; z < 5; z++) {
                put(13, 35, z, "pyramids/husk");
                chunk.getOrCreate(2).<NativeBlockState>slice(NativeBlockState.class).set(13, 3, z, carpet);
            }
            var id = Identifier.fromString("fixture:pending");
            chunk.getOrCreate(2).<Identifier>slice(Identifier.class).set(13, 3, 0, id);
            try {
                settings.postLoadBlockUpdates = false;
                enabled = false;
                liveCarrier = null;
                // Exercise the direct floor result alone. The separate neighbor probe is covered below.
                breaks.removalResult(engine, repaired.below(), true);
                visit();
                require(!pendingBreak(repaired) && !pendingBreak(repaired.below()), "floor break reached carpet");
                var multi = new LinkedHashMap<BlockPos, BlockState>();
                for (int i = 0; i < 80; i++) multi.put(new BlockPos(-48 + (i & 15), 112 + (i >> 4), 32), air);
                multi.put(new BlockPos(-47, -52, 32), air); // cave_floor
                multi.put(repaired, air);
                multi.put(reverted, Blocks.ORANGE_CARPET.defaultBlockState());
                liveCarrier = carpet;
                breaks.placing(engine, multi, () -> false);
                require(multi.keySet().stream().filter(breaks::pending).toList().equals(List.of(repaired, reverted)),
                        "filtered air, truncated multi or journaled ordinary blocks");
                breaks.removalResult(engine, direct, true);
                boolean[] veto = {false};
                breaks.placing(engine, Map.of(canceled, air, direct, air, repaired, air), () -> veto[0]);
                veto[0] = true; // A later listener vetoes this transaction, including the direct-break position.
                loading = true;
                breaks.tick(engine, this);
                require(!pendingBreak(canceled) && !pendingBreak(reverted) && pendingBreak(repaired)
                        && pendingBreak(direct), "veto, rollback or same-tick break");
                loading = false;
                breaks.tick(engine, this);
                require(chunk.get(13, 35, 0, MatterMarker.class) == null && chunk.get(13, 35, 1, MatterMarker.class) == null
                        && chunk.get(13, 35, 0, Receipt.class) == null, "replacement survived or spent initial receipt");
                require(matches(repaired, chunk.get(13, 35, 0, NativeBlockState.class))
                        && id.equals(chunk.get(13, 35, 0, Identifier.class)), "placement erased other matter");
                marker.setRemoveOnChange(false);
                breaks.placing(engine, Map.of(optedOut, air), () -> false);
                breaks.tick(engine, this);
                require(!pendingBreak(optedOut) && chunk.get(13, 35, 4, MatterMarker.class) != null, "placement opt-out");
            } finally {
                marker.setRemoveOnChange(true);
                settings.postLoadBlockUpdates = updates;
                enabled = true;
                loading = false;
            }
            for (int i = 0; i < 6; i++) visit();
            require(attempts.subList(from, attempts.size()).stream().map(Attempt::marker).distinct().toList()
                    .equals(List.of(canceled, reverted, optedOut)), "repaired pyramid replay or lost placement control");
        }

        private void indirectLoss(Path root, NativeBlockState carpet) throws Exception {
            var settings = IrisSettings.get().getWorld();
            boolean updates = settings.postLoadBlockUpdates;
            int from = attempts.size();
            var center = new BlockPos(-34, -29, 32);
            var failed = center.south();
            var stayed = failed.south();
            var unloaded = stayed.south();
            var optedOut = unloaded.south();
            var orange = Blocks.ORANGE_CARPET.defaultBlockState();
            var air = Blocks.AIR.defaultBlockState();
            var blocks = new LinkedHashMap<BlockPos, BlockState>();
            for (int z = 0; z < 5; z++) {
                put(14, 35, z, z == 4 ? WATCH : "pyramids/husk");
                chunk.getOrCreate(2).<NativeBlockState>slice(NativeBlockState.class).set(14, 3, z, carpet);
                blocks.put(center.south(z), orange);
            }
            try {
                settings.postLoadBlockUpdates = false;
                enabled = false;
                // Simulate the synchronous shape update followed by a direct mod write with no place event.
                for (var pos : List.of(center, failed, stayed, unloaded, optedOut)) {
                    var check = ForgeDeferredWrites.supportedCarpet(pos.below(), above -> {
                        require(above.equals(pos), "read outside the support column");
                        return blocks.get(above);
                    }, lost -> breaks.removalResult(engine, lost, true));
                    require(check != null, "missed supported carpet");
                    if (pos.equals(unloaded)) blocks.remove(pos);
                    else if (!pos.equals(stayed)) blocks.put(pos, air);
                    boolean removed = !pos.equals(failed);
                    check.complete(removed);
                    breaks.removalResult(engine, pos.below(), removed);
                    blocks.put(pos, orange); // The repair wins the race to END.
                    require(!pendingBreak(pos.below()) && pendingBreak(pos) == (pos.equals(center) || pos.equals(optedOut)),
                            "wrong carrier, unsuccessful break or missing after-state");
                }
                require(ForgeDeferredWrites.supportedCarpet(center.below(), p -> Blocks.STONE.defaultBlockState(),
                        p -> { throw new AssertionError("ordinary block"); }) == null, "observed non-carpet");
                liveCarrier = carpet;
                var file = root.resolve("carpet.dat").toFile();
                breaks.save(file);
                breaks = MarkerBreaks.load(NbtIo.readCompressed(file).getCompound("data"));
                require(pendingBreak(center) && pendingBreak(optedOut), "refill lost pending carpet on reopen");
                loading = true;
                breaks.tick(engine, this);
                loading = false;
                require(pendingBreak(center) && chunk.get(14, 35, 0, Receipt.class) == null, "unavailable site spent");
                // Preserve an existing opt-out at a separate site while resolving the stock center.
                var watch = environment.data().getMarkerLoader().load(WATCH);
                boolean original = watch.isRemoveOnChange();
                try {
                    watch.setRemoveOnChange(false);
                    breaks.tick(engine, this);
                    require(!pendingBreak(optedOut) && chunk.get(14, 35, 4, MatterMarker.class) != null, "lost opt-out");
                } finally {
                    watch.setRemoveOnChange(original);
                }
                require(!pendingBreak(center) && chunk.get(14, 35, 0, MatterMarker.class) == null
                        && chunk.get(14, 35, 0, Receipt.class) == null
                        && matches(center, chunk.get(14, 35, 0, NativeBlockState.class)), "direct refill resurrected marker");
            } finally {
                settings.postLoadBlockUpdates = updates;
                enabled = true;
                loading = false;
            }
            for (int i = 0; i < 7; i++) visit();
            require(attempts.subList(from, attempts.size()).stream().map(Attempt::marker).distinct().toList()
                    .equals(List.of(failed, stayed, unloaded, optedOut)), "indirect initial replay or lost control");
        }

        private void breaksBeforeSpawn(Path root, NativeBlockState carpet) throws Exception {
            enabled = false;
            var destroyed = new BlockPos(-36, -29, 32);
            var delayed = destroyed.south();
            var canceled = delayed.south();
            for (int z = 0; z < 3; z++) {
                put(12, 35, z, CAPTAIN);
                chunk.getOrCreate(2).<NativeBlockState>slice(NativeBlockState.class).set(12, 3, z, carpet);
            }
            liveCarrier = null; // Successful break. Air for a full tick with spawning disabled.
            breaks.removalResult(engine, destroyed, true);
            breaks.removalResult(engine, canceled, false);
            breaks.tick(engine, this);
            visit();
            require(lookups.equals(List.of(new BlockPos(-36, 35, 32))), "break environment or relative Y");
            require(chunk.get(12, 35, 0, MatterMarker.class) == null && !pendingBreak(destroyed),
                    "disabled spawning skipped removal");
            require(!pendingBreak(canceled) && chunk.get(12, 35, 2, MatterMarker.class) != null, "canceled break");
            liveCarrier = carpet; // Same material on a later tick, still disabled until after reopen.
            breaks.tick(engine, this);
            visit();
            require(matches(destroyed, chunk.get(12, 35, 0, NativeBlockState.class)), "replacement fixture");

            var retained = new BlockPos(-44, -44, 41);
            var watch = environment.data().getMarkerLoader().load(WATCH);
            boolean original = watch.isRemoveOnChange();
            try {
                watch.setRemoveOnChange(false);
                breaks.removalResult(engine, retained, true);
                breaks.tick(engine, this);
                require(!pendingBreak(retained) && chunk.get(4, 20, 9, MatterMarker.class) != null, "opt-out");
            } finally {
                watch.setRemoveOnChange(original);
            }
            breaks.removalResult(engine, new BlockPos(-47, -52, 32), true);
            breaks.removalResult(engine, new BlockPos(-47, -51, 32), true);
            breaks.removalResult(engine, new BlockPos(-40, -13, 34), true);
            breaks.tick(engine, this);
            require(chunk.get(1, 12, 0, MatterMarker.class) != null
                    && chunk.get(1, 13, 0, MatterMarker.class) != null, "break removed a cave marker");
            require(chunk.get(8, 51, 2, Receipt.class) == Receipt.ATTEMPTED
                    && chunk.get(8, 51, 2, MatterMarker.class) == null, "repeat invalidation or receipt");

            loading = true;
            put(4, 20, 9, CAPTAIN);
            breaks.removalResult(engine, retained, true);
            breaks.removalResult(engine, delayed, true);
            breaks.tick(engine, this);
            require(pendingBreak(delayed) && pendingBreak(retained) && attempts.isEmpty(), "pending break escaped");
            var cold = new BlockPos(16384, -29, 16384);
            unloaded = true;
            breaks.removalResult(engine, cold, true);
            breaks.tick(engine, this);
            require(pendingBreak(cold) && warmed == 0, "warmed for an unloaded native chunk");
            unloaded = false;
            breaks.tick(engine, this);
            require(pendingBreak(cold) && warmed == 1
                    && !engine.getMantle().getMantle().isChunkLoaded(1024, 1024), "cold break loaded a plate");
            // Native unload before confirmation. Save both candidates and a veto with no resident plate.
            unloaded = true;
            var air = Blocks.AIR.defaultBlockState();
            breaks.placing(engine, Map.of(cold.south(), air, cold.south(2), Blocks.ORANGE_CARPET.defaultBlockState()),
                    () -> false);
            breaks.tick(engine, this);
            breaks.placing(engine, Map.of(cold.south(3), air), () -> true);
            require(warmed == 1 && pendingBreak(cold.south()), "parked placement warmed or lost");
            put(4, 20, 9, WATCH); // Save a newer marker while the old tag is still pending.
            require(pendingBreak(retained) && breaks.isDirty(), "break not marked for save");
            breaks.save(root.resolve("breaks.dat").toFile());
        }

        private void reopenBreaks(Path root, NativeBlockState carpet) throws Exception {
            enabled = false;
            liveCarrier = carpet;
            var file = root.resolve("breaks.dat").toFile();
            breaks = MarkerBreaks.load(NbtIo.readCompressed(file).getCompound("data"));
            var destroyed = new BlockPos(-36, -29, 32);
            var delayed = destroyed.south();
            var cold = new BlockPos(16384, -29, 16384);
            require(chunk.get(12, 35, 0, MatterMarker.class) == null && !pendingBreak(destroyed),
                    "successful break not saved");
            var retained = new BlockPos(-44, -44, 41);
            require(pendingBreak(delayed) && pendingBreak(cold) && pendingBreak(retained), "lost pending journal");
            require(pendingBreak(cold.south()) && pendingBreak(cold.south(2)) && !pendingBreak(cold.south(3)),
                    "lost parked placement or saved a veto");
            loading = true;
            breaks.tick(engine, this);
            loading = false;
            enabled = true;
            // The saved environment just became available between the two passes. Only the
            // canceled site can be claimed, even if the prior invalidation is still pending.
            for (int i = 0; i < 4; i++) visit();
            require(attempts.size() == 1 && attempts.get(0).marker().equals(delayed.south())
                    && CAPTAIN.equals(attempts.get(0).key()), "same-material replay or canceled site lost");
            require(chunk.get(12, 35, 1, Receipt.class) == null && pendingBreak(delayed),
                    "initial scan overtook pending break");
            // Supply the cold plate explicitly, as the background reader would.
            var recovered = engine.getMantle().getMantle().getChunk(1024, 1024);
            recovered.flag(MantleFlag.REAL, true);
            recovered.getOrCreate(2).<MatterMarker>slice(MatterMarker.class).set(0, 3, 0, new MatterMarker(CAPTAIN));
            for (int z = 1; z <= 3; z++) {
                recovered.getOrCreate(2).<MatterMarker>slice(MatterMarker.class).set(0, 3, z, new MatterMarker("pyramids/husk"));
            }
            breaks.tick(engine, this);
            require(!pendingBreak(cold) && recovered.get(0, 35, 0, MatterMarker.class) == null, "cold invalidation");
            require(!pendingBreak(cold.south()) && recovered.get(0, 35, 1, MatterMarker.class) == null
                    && recovered.get(0, 35, 2, MatterMarker.class) != null
                    && recovered.get(0, 35, 3, MatterMarker.class) != null, "cold replacement, revert or veto");
            require(!pendingBreak(delayed) && chunk.get(12, 35, 1, MatterMarker.class) == null, "pending invalidation");
            require(WATCH.equals(chunk.get(4, 20, 9, MatterMarker.class).getTag()), "removed newer marker");
            require(chunk.get(8, 51, 2, Receipt.class) == Receipt.ATTEMPTED
                    && chunk.get(8, 51, 2, MatterMarker.class) == null, "repeat break not saved");
            visit();
            require(attempts.size() == 1 && breaks.isDirty(), "replayed or unsaved break");
            breaks.save(file);
            var cleaned = MarkerBreaks.load(NbtIo.readCompressed(file).getCompound("data"));
            require(!cleaned.pending(delayed) && !cleaned.pending(cold) && !cleaned.pending(retained),
                    "completed breaks saved again");
        }

        private void reopen() {
            require(chunk.get(4, 24, 5, MatterMarker.class) != null
                    && chunk.get(4, 24, 5, Receipt.class) == Receipt.ATTEMPTED, "missing retained receipt");
            require(chunk.get(3, 75, 9, MatterMarker.class) == null
                    && chunk.get(3, 75, 9, Receipt.class) == Receipt.ATTEMPTED, "exhaustion not saved");
            for (int i = 0; i < 4; i++) visit();
            require(attempts.isEmpty() && lookups.isEmpty() && fluidChecks == 0, "replayed group on reload");
        }
    }

    private static void choices(BiomeEnvironment environment) {
        var a = new IrisMarker();
        var b = new IrisMarker();
        a.getSpawners().addAll(List.of(WATCH, CAPTAIN, WATCH));
        b.getSpawners().addAll(List.of(CAPTAIN, WATCH));
        for (int i = 0; i < 32; i++) {
            var rng = EntitySpawnSeed.marker(17, i, 31, -7);
            var other = EntitySpawnSeed.marker(17, i, 31, -7);
            require(InitialMarkerPass.choose(a, environment, rng).getLoadKey()
                    .equals(InitialMarkerPass.choose(b, environment, other).getLoadKey()), "unsorted or duplicate choice");
        }
    }

    private static void fluids() {
        var at = new BlockPos(-8, -3, 1);
        require(ForgeMarkerWorld.fluidArea(pos -> pos.equals(at) ? Blocks.WATER.defaultBlockState()
                : Blocks.STONE.defaultBlockState(), at, IrisSurface.WATER, 1, 0.5f), "exclusive upper face");
        require(!ForgeMarkerWorld.fluidArea(pos -> pos.equals(at) ? Blocks.WATER.defaultBlockState()
                : Blocks.AIR.defaultBlockState(), at, IrisSurface.WATER, 1.5f, 1), "partial fluid volume");
        require(!ForgeMarkerWorld.fluidArea(pos -> Blocks.WATER.defaultBlockState(),
                at, IrisSurface.LAVA, 1, 1), "wrong fluid");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
