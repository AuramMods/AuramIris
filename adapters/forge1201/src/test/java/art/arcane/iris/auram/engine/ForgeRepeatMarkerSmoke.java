package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.auram.engine.InitialMarkerMatter.Receipt;
import art.arcane.iris.auram.engine.RepeatMarkerPass.Population;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.runtime.BiomeEnvironment;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.runtime.MarkerSpot;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.value.IrisPosition;
import art.arcane.iris.world.IrisWeather;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import art.arcane.iris.world.entity.IrisEngineSpawnerCooldown;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.entity.IrisSpawner;
import art.arcane.iris.world.history.SavedBiomeUnavailableException;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterMarker;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Real pack, persisted mantle, settings and engine data. Only native queries and insertion are simulated. */
public final class ForgeRepeatMarkerSmoke {
    private static final String TOWER = "black-tower/guard";
    private static final String UNDEAD = "buildings/undead";
    private static final String JUNGLE = "jungle-pyramids/guard";
    private static final String HUSK = "pyramids/husk";
    private static final String WATER = "sunken-palace/guard";
    private static final String SKELETON = "buildings/skeleton";
    private static final String ZOMBIE = "buildings/zombie";

    // For equal rarities the expanded pool is [A,A,B,B]. Seeds 4098 and 1 retain the site.
    private static final long FIRST = 4098L;
    private static final long SECOND_PAIR = 1L;
    private static final long EXHAUST = 4096L;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = AuramEngineSmoke.vanillaRegistries();
        var root = Files.createTempDirectory("iris-repeat-");
        try {
            long saved = session(root, registries, 0);
            require(saved > 0, "no guardian cooldown to reopen");
            session(root, registries, saved);
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeRepeatMarkerSmoke");
    }

    private static long session(Path root, RegistryAccess registries, long saved) throws Exception {
        try (var platform = ForgePlatform.bind(root.resolve("iris"), registries, Thread.currentThread())) {
            InitialMarkerMatter.register();
            var pilot = PilotPack.install(platform.packsFolder().toPath(), -64, 384, 384);
            var live = new Weather();
            var target = IrisWorld.builder().platformIdentity(live.name()).name("minecraft_overworld")
                    .worldFolder(root.toFile()).minHeight(-64).maxHeight(320).seed(live.seed()).platformWorld(live).build();
            var data = IrisData.openRuntime(pilot.toFile());
            var dimension = data.getDimensionLoader().load("auram");
            var engine = new IrisEngine(new EngineTarget(target, dimension, data), IrisEngine.InitializationMode.RUNTIME);
            try {
                var pack = IrisData.openRuntime(OverworldPack.install(root.resolve("pack")).toFile());
                var settings = IrisSettings.get().getWorld();
                boolean ambient = settings.ambientEntitySpawningSystem;
                boolean updates = settings.postLoadBlockUpdates;
                double budget = settings.targetSpawnEntitiesPerChunk;
                try {
                    settings.ambientEntitySpawningSystem = false;
                    settings.postLoadBlockUpdates = false;
                    settings.targetSpawnEntitiesPerChunk = 0.64;
                    ForgeIrisLoot.install(pack);
                    var environment = new BiomeEnvironment(1L, data.getBiomeLoader().load("basin"),
                            data.getRegionLoader().load("tidewater"), dimension, pack);
                    var test = new Cases(engine, environment);
                    if (saved != 0) {
                        test.reopen(saved);
                        return saved;
                    }
                    test.row(-2, TOWER, FIRST, TOWER, 1, true, 15, 6);
                    test.row(-3, TOWER, SECOND_PAIR, "buildings/skeleton-guard", 2, true, 15, 6);
                    test.row(-4, UNDEAD, FIRST, SKELETON, 1, false, 7, 2);
                    test.row(-5, UNDEAD, SECOND_PAIR, ZOMBIE, 2, false, 7, 2);
                    test.row(-6, JUNGLE, FIRST, JUNGLE, 1, true, 9, 6);
                    test.row(-7, HUSK, FIRST, HUSK, 1, true, 9, 6);
                    test.gates(live);
                    test.results();
                    test.exhaustion();
                    test.breaks();
                    test.placements(platform.registries().block("minecraft:orange_carpet"));
                    test.indirectLoss(platform.registries().block("minecraft:orange_carpet"));
                    test.reservoir();
                    return test.initialAndRepeat();
                } finally {
                    settings.ambientEntitySpawningSystem = ambient;
                    settings.postLoadBlockUpdates = updates;
                    settings.targetSpawnEntitiesPerChunk = budget;
                    pack.close();
                }
            } finally {
                engine.close();
            }
        }
    }

    private record Attempt(String name, int ordinal, long seed, boolean keep) {}

    private record Cases(IrisEngine engine, BiomeEnvironment environment) {
        Fixture at(int cx, String name) {
            return new Fixture(engine, environment, new ChunkKey(cx, 2), name);
        }

        void row(int cx, String name, long seed, String entity, int count, boolean keep, int light, int minutes) {
            try (var f = at(cx, name)) {
                f.put(4, 24, true);
                f.random.first = seed;
                f.light = light;
                f.batch();
                require(f.attempts.size() == count, "row count " + f.attempts);
                for (int i = 0; i < count; i++) {
                    require(f.attempts.get(i).equals(new Attempt(entity, i, EntitySpawnSeed.entity(seed, i).getSeed(), keep)),
                            "row, ordinal, seed or persistence " + f.attempts);
                }
                require(f.present() && f.cooldown.getLastSpawn() > 0, "survival or cooldown " + name);
                require(f.spawner.getMaximumRatePerChunk().getInterval() == minutes * 60_000L, "rate " + name);
                require(f.lightReads == (light == 15 ? 0 : count), "constrained light only");
                f.batch();
                require(f.attempts.size() == count, "replayed cooldown");
            }
        }

        void gates(Weather live) {
            try (var f = at(-8, HUSK)) {
                f.put(4, 24, true);
                f.enabled = false;
                f.batch();
                f.enabled = true;
                var settings = IrisSettings.get().getWorld();
                boolean markers = settings.markerEntitySpawningSystem;
                try {
                    settings.markerEntitySpawningSystem = false;
                    f.batch();
                } finally {
                    settings.markerEntitySpawningSystem = markers;
                }
                f.players = false;
                f.batch();
                f.players = true;
                f.population = null;
                f.batch();
                f.population = new Population(2, 1);
                f.batch();
                require(f.samples == 0, "disabled, empty level, absent state or saturation");
                f.population = new Population(1, 1); // Exactly the target.
                f.missing = true;
                f.batch();
                f.missing = false;
                require(f.lookups == 0, "unloaded neighbor");
                f.loading = true;
                f.batch();
                f.loading = false;
                f.living = 4;
                f.random.first = EXHAUST;
                f.batch();
                require(f.present() && f.lightReads == 0 && f.attempts.isEmpty(), "cap consumed or inserted");
                f.living = 0;
                f.random.first = FIRST;
                var window = f.spawner.getTimeBlock();
                var weather = f.spawner.getWeather();
                double from = window.getStartHour();
                double to = window.getEndHour();
                try {
                    window.setStartHour(10);
                    window.setEndHour(12);
                    f.batch(); // 06:00
                    f.spawner.setWeather(IrisWeather.DOWNFALL);
                    live.dayTime = 5000;
                    f.batch(); // 11:00, clear
                    require(f.attempts.isEmpty() && f.cooldown.getLastSpawn() == 0, "time/weather gate");
                    live.rain = true;
                    f.batch();
                    require(f.attempts.size() == 1, "eligible rain and saturation equality");
                } finally {
                    live.dayTime = 0;
                    live.rain = false;
                    f.spawner.setWeather(weather);
                    window.setStartHour(from);
                    window.setEndHour(to);
                }
            }
        }

        void results() {
            try (var f = at(-9, UNDEAD)) {
                f.put(4, 24, true);
                f.accept = false;
                f.random.second = SECOND_PAIR;
                f.batch();
                require(f.attempts.stream().map(Attempt::name).toList().equals(List.of(SKELETON, ZOMBIE, ZOMBIE)),
                        "fresh draws with replacement " + f.attempts);
                require(f.cooldown.getLastSpawn() == 0 && f.present(), "veto spent a cooldown");
                f.attempts.clear();
                f.random.first = SECOND_PAIR;
                f.accept = f.vetoSecond = f.reenter = true;
                f.batch();
                require(f.attempts.size() == 2 && f.cooldown.getLastSpawn() > 0, "partial success or reentry");
            }
            try (var f = at(-10, UNDEAD)) {
                f.put(4, 24, true);
                f.put(5, 24, true);
                f.random.first = SECOND_PAIR;
                f.living = 3;
                f.batch();
                require(f.attempts.size() == 1 && f.attempts.get(0).name.equals(ZOMBIE),
                        "shared chunk cooldown or remaining capacity");
            }
            try (var f = at(-11, WATER)) {
                f.put(4, 24, true);
                f.wet = false;
                f.batch();
                require(f.fluids == 2 && f.present() && f.attempts.isEmpty() && f.cooldown.getLastSpawn() == 0,
                        "dry guardian attempt");
                var tables = environment.data().getEntityLoader().load(WATER).getLoot().getTables();
                try {
                    f.wet = true;
                    tables.add("fixture/repeat-reward");
                    f.batch();
                    require(f.attempts.isEmpty() && f.cooldown.getLastSpawn() == 0, "repeat loot admitted");
                } finally {
                    tables.remove("fixture/repeat-reward");
                }
            }
        }

        void exhaustion() {
            for (int i = 0; i < 2; i++) {
                try (var f = at(-12 - i, i == 0 ? UNDEAD : HUSK)) {
                    f.put(4, 24, true);
                    f.light = i == 0 ? 8 : 10;
                    f.random.first = EXHAUST;
                    f.batch();
                    require(!f.present() && f.lightReads == 1 && f.attempts.isEmpty()
                            && f.cooldown.getLastSpawn() == 0 && f.receipt(), "exhaustion must precede light");
                }
            }
            try (var f = at(-14, HUSK)) {
                f.put(4, 24, true);
                f.blocked = true;
                f.batch();
                require(!f.present() && f.attempts.isEmpty() && f.receipt(), "blocked repeat site");
            }
        }

        void breaks() {
            try (var f = at(-15, WATER)) {
                f.put(4, 24, true);
                f.breakDuringCount = true;
                f.batch();
                require(f.pendingBreak(f.position) && f.present() && f.attempts.isEmpty(), "overtook pending break");
                f.breaks.tick(engine, f);
                f.batch();
                require(!f.present() && f.receipt() && f.cooldown.getLastSpawn() == 0, "break replay or lost receipt");
            }
            try (var f = at(-16, UNDEAD)) {
                f.put(4, 24, true);
                f.replaceDuringCount = true;
                f.random.first = EXHAUST;
                f.batch();
                require(f.present() && f.attempts.isEmpty()
                        && "raiders/watch".equals(f.chunk.get(4, 24, 4, MatterMarker.class).getTag()), "stale plan");
            }
        }

        void placements(NativeBlockState carpet) {
            for (int i = 0; i < 2; i++) {
                boolean veto = i == 1;
                try (var f = at(-20 - i, HUSK)) {
                    f.put(4, 24, true); // Initial group already attempted, marker survived exhaustion.
                    f.chunk.getOrCreate(1).<NativeBlockState>slice(NativeBlockState.class).set(4, 8, 4, carpet);
                    f.enabled = false;
                    f.breaks.removalResult(engine, f.position.below(), true);
                    f.batch();
                    require(!f.pendingBreak(f.position) && f.present(), "support break removed carpet marker");
                    f.breaks.placing(engine, Map.of(f.position, Blocks.AIR.defaultBlockState()), () -> veto);
                    f.loading = true;
                    f.breaks.tick(engine, f);
                    f.loading = false;
                    f.enabled = true;
                    if (!veto) {
                        f.batch();
                        require(f.pendingBreak(f.position) && f.present() && f.attempts.isEmpty()
                                && f.cooldown.getLastSpawn() == 0, "repeat overtook pending placement");
                        f.breaks.tick(engine, f);
                    }
                    f.batch();
                    require(!f.pendingBreak(f.position) && f.receipt() && f.present() == veto, "repeat placement state");
                    require(f.attempts.size() == (veto ? 1 : 0) && (f.cooldown.getLastSpawn() > 0) == veto,
                            "repeat after repair, lost veto control or wrong cooldown");
                }
            }
        }

        void indirectLoss(NativeBlockState carpet) {
            for (int i = 0; i < 2; i++) {
                boolean dropped = i == 0;
                try (var f = at(-22 - i, HUSK)) {
                    f.put(4, 24, true);
                    f.chunk.getOrCreate(1).<NativeBlockState>slice(NativeBlockState.class).set(4, 8, 4, carpet);
                    f.enabled = false;
                    var orange = Blocks.ORANGE_CARPET.defaultBlockState();
                    BlockState[] live = {orange};
                    var check = ForgeDeferredWrites.supportedCarpet(f.position.below(), p -> live[0],
                            lost -> f.breaks.removalResult(engine, lost, true));
                    require(check != null, "repeat carpet missed");
                    if (dropped) live[0] = Blocks.AIR.defaultBlockState();
                    check.complete(true);
                    f.breaks.removalResult(engine, f.position.below(), true);
                    live[0] = orange; // A direct write, without Forge placement or an intervening scan.
                    require(f.pendingBreak(f.position) == dropped, "repeat observed the wrong carrier");
                    f.breaks.tick(engine, f);
                    f.enabled = true;
                    f.batch();
                    require(f.receipt() && f.present() != dropped && f.attempts.size() == (dropped ? 0 : 1)
                            && (f.cooldown.getLastSpawn() == 0) == dropped, "refill spent repeat or suppressed survivor");
                }
            }
        }

        void reservoir() {
            try (var f = at(-17, HUSK)) {
                f.put(4, 24, true);
                var cold = new ChunkPos(1024, 1024);
                f.visible = List.of(cold);
                f.batch();
                require(!engine.getMantle().getMantle().isChunkLoaded(1024, 1024), "repeat created cold plate");
                f.visible = new ArrayList<>(Collections.nCopies(1100, cold));
                f.visible.add(null);
                f.visible.add(new ChunkPos(f.key.x(), f.key.z()));
                f.now += 700;
                f.pass.tick(f.now);
                require(f.attempts.isEmpty() && f.samples == 2, "unbounded holder walk");
                f.drain();
                require(f.attempts.size() == 1 && f.random.replacements == 1101 - 64, "incomplete reservoir");
                f.pass.tick(f.now + 699);
                require(f.samples == 2, "early interval");
                f.pass.tick(f.now + 700);
                require(f.samples == 3, "missed interval");
                f.pass.close();
                f.batch();
                require(f.samples == 3 && f.random.replacements < 2 * (1101 - 64), "retired cursor advanced");
            }
            try (var f = at(-18, WATER)) {
                for (int i = 1; i <= 9; i++) f.put(4, i * 16 + 8, i != 9);
                f.batch();
                require(f.attempts.isEmpty() && f.lookups == 0, "unclaimed late section bypassed");
                f.put(4, 152, true);
                f.batch();
                require(f.attempts.size() == 1, "lost section continuation or duplicate cooldown");
            }
        }

        long initialAndRepeat() {
            try (var f = at(-19, WATER)) {
                f.put(4, 24, false);
                f.batch();
                require(f.attempts.isEmpty() && !f.receipt(), "no initial receipt");
                f.initial.offer(f.key);
                f.initial.tick();
                require(f.receipt() && f.present() && f.initials >= 1 && f.initials <= 2
                        && f.cooldown.getLastSpawn() == 0, "initial spent repeat capacity");
                f.initial.offer(f.key);
                f.batch();
                require(f.attempts.isEmpty(), "initial queue overtaken");
                int initialCount = f.initials;
                f.initial.tick();
                f.batch();
                require(f.initials == initialCount && f.attempts.size() == 1 && f.present()
                        && f.attempts.get(0).equals(new Attempt(WATER, 0, EntitySpawnSeed.entity(FIRST, 0).getSeed(), false))
                        && f.spawner.getMaximumRatePerChunk().getInterval() == 180_000L, "renewable palace guardian");
                return f.cooldown.getLastSpawn();
            }
        }

        void reopen(long saved) {
            try (var f = at(-19, WATER)) {
                require(f.cooldown.getLastSpawn() == saved && f.receipt() && f.present(), "missing saved repeat state");
                f.initial.offer(f.key);
                f.initial.tick();
                f.batch();
                require(f.initials == 0 && f.attempts.isEmpty(), "repeat cooldown or initial replay on reload");
                f.cooldown.setLastSpawn(System.currentTimeMillis() - f.spawner.getMaximumRatePerChunk().getInterval() - 1);
                f.batch();
                require(f.initials == 0 && f.attempts.size() == 1 && f.cooldown.getLastSpawn() >= saved, "expired rate");
            }
            try (var f = at(-12, UNDEAD)) {
                require(f.receipt() && !f.present() && f.cooldown.getLastSpawn() == 0, "lost saved exhaustion");
            }
        }
    }

    // Exactly two draws from the reservoir. Force slot zero on each replacement.
    private static final class Draws extends RNG {
        long first = FIRST;
        Long second;
        int seeds;
        int replacements;

        @Override public int i(int from, int to) {
            require(from == 2 && to == 12, "sample count bounds");
            return 2;
        }

        @Override public int nextInt(int bound) {
            if (bound > 64) replacements++;
            return 0;
        }

        @Override public long nextLong() { return seeds++ == 0 || second == null ? first : second; }
    }

    private static final class Fixture implements RepeatMarkerPass.World, AutoCloseable {
        final IrisEngine engine;
        final BiomeEnvironment environment;
        final ChunkKey key;
        final BlockPos position;
        final MantleChunk<Matter> chunk;
        final IrisSpawner spawner;
        final IrisEngineSpawnerCooldown cooldown;
        final InitialMarkerPass initial;
        final Draws random = new Draws();
        final RepeatMarkerPass pass;
        final MarkerBreaks breaks = new MarkerBreaks();
        final List<Attempt> attempts = new ArrayList<>();
        List<ChunkPos> visible;
        Population population = new Population(1, 1);
        int living, light, samples, lookups, lightReads, fluids, initials;
        boolean enabled = true, players = true, wet = true, accept = true;
        boolean missing, loading, blocked, reenter, vetoSecond, breakDuringCount, replaceDuringCount;
        long now = 10_000;

        Fixture(IrisEngine engine, BiomeEnvironment environment, ChunkKey key, String name) {
            this.engine = engine;
            this.environment = environment;
            this.key = key;
            position = new BlockPos((key.x() << 4) + 4, -40, (key.z() << 4) + 4);
            chunk = engine.getMantle().getMantle().getChunk(key.x(), key.z());
            visible = List.of(new ChunkPos(key.x(), key.z()));
            spawner = environment.data().getSpawnerLoader().load(name);
            cooldown = engine.getEngineData().getChunk(key.x(), key.z()).getCooldown(spawner);
            initial = new InitialMarkerPass(engine, this);
            pass = new RepeatMarkerPass(engine, this, initial, random);
        }

        void put(int x, int y, boolean claimed) {
            chunk.flag(MantleFlag.REAL, true);
            var section = chunk.getOrCreate(y >> 4);
            section.<MatterMarker>slice(MatterMarker.class).set(x, y & 15, 4, new MatterMarker(spawner.getLoadKey()));
            if (claimed) section.<Receipt>slice(Receipt.class).set(x, y & 15, 4, Receipt.ATTEMPTED);
        }

        boolean present() { return chunk.get(4, 24, 4, MatterMarker.class) != null; }
        boolean receipt() { return chunk.get(4, 24, 4, Receipt.class) == Receipt.ATTEMPTED; }

        void batch() {
            now += 700;
            drain();
        }

        void drain() {
            for (int i = 0; i < 36; i++) {
                pass.tick(now);
                require(!chunk.inUse(), "pin survived tick");
            }
        }

        @Override public void close() {
            pass.close();
            initial.close();
            require(engine.getData() != environment.data(), "biome scope leaked");
        }

        @Override public boolean enabled() { return enabled && IrisSettings.get().getWorld().isMarkerEntitySpawningSystem(); }
        @Override public boolean hasPlayers() { return players; }
        @Override public Population population() { return population; }
        @Override public Iterator<ChunkPos> visibleChunks() { samples++; return visible.iterator(); }
        @Override public boolean loaded(int x, int z) { return !missing || x != key.x() - 1 || z != key.z(); }
        @Override public void prefetch(ChunkKey key) { throw new AssertionError("repeat prefetched " + key); }
        @Override public void warm(ChunkKey key) { throw new AssertionError("repeat warmed " + key); }
        @Override public BlockState getBlockState(BlockPos pos) {
            require(pos.equals(position), "wrong placement position");
            return Blocks.ORANGE_CARPET.defaultBlockState();
        }
        @Override public boolean pendingBreak(BlockPos marker) { return breaks.pending(marker); }
        @Override public boolean matches(BlockPos marker, NativeBlockState carrier) { return true; }
        @Override public MarkerSpot.Room at(IrisPosition p) { return blocked ? MarkerSpot.Room.BLOCKED : MarkerSpot.Room.DRY; }
        @Override public int light(BlockPos feet) { lightReads++; return light; }
        @Override public boolean fluid(BlockPos feet, IrisEntity entity) { fluids++; return wet; }

        @Override public BiomeEnvironment environment(int x, int relativeY, int z) {
            require(!Thread.holdsLock(chunk) && relativeY >= 24 && z == position.getZ(), "relative Y or lock");
            lookups++;
            if (loading) throw new SavedBiomeUnavailableException("fixture", true);
            return environment;
        }

        @Override public int living(ChunkKey at, String category, int limit) {
            require(at.equals(key) && category.equals("monster") && limit == spawner.getMaxEntitiesPerChunk(),
                    "category or local cap");
            if (breakDuringCount) {
                breakDuringCount = false;
                breaks.removalResult(engine, position, true);
            }
            if (replaceDuringCount) {
                replaceDuringCount = false;
                chunk.get(1).getSlice(MatterMarker.class).set(4, 8, 4, new MatterMarker("raiders/watch"));
            }
            return living;
        }

        @Override public void spawn(BlockPos marked, BlockPos feet, IrisEntity entity, RNG rng, int ordinal) {
            require(WATER.equals(entity.getLoadKey()) && receipt(), "unexpected initial attempt");
            initials++;
        }

        @Override public boolean trySpawnRepeat(BlockPos marked, BlockPos feet, IrisEntity entity, RNG rng, int ordinal) {
            require(!Thread.holdsLock(chunk) && chunk.inUse() && engine.getData() == environment.data(), "scope or lock");
            require(feet.equals(marked.above()) && marked.getY() == -40 && !pendingBreak(marked), "feet or break");
            require(cooldown.getLastSpawn() == 0 || cooldown.canSpawn(spawner.getMaximumRatePerChunk()), "premature rate");
            attempts.add(new Attempt(entity.getLoadKey(), ordinal, rng.getSeed(), entity.isKeepEntity()));
            if (reenter) {
                reenter = false;
                pass.tick(now);
                require(attempts.size() == 1, "recursive repeat");
            }
            return accept && (!vetoSecond || ordinal != 1);
        }
    }

    private static final class Weather implements NativeWorld {
        long dayTime;
        boolean rain;
        @Override public String name() { return "minecraft:overworld"; }
        @Override public long seed() { return 104729L; }
        @Override public int minHeight() { return -64; }
        @Override public int maxHeight() { return 320; }
        @Override public Object nativeHandle() { return this; }
        @Override public long getTime() { return dayTime; }
        @Override public boolean isStorming() { return rain; }
        @Override public boolean isThundering() { return false; }
        @Override public boolean isChunkLoaded(int x, int z) { return true; }
        @Override public NativeBlockState getBlock(int x, int y, int z) { throw new AssertionError(); }
        @Override public NativeBiome getBiome(int x, int y, int z) { throw new AssertionError(); }
        @Override public void setBlock(int x, int y, int z, NativeBlockState block, int flags) { throw new AssertionError(); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
