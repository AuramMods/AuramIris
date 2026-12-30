package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.hydrology.cave.HydrologyCaveAction;
import art.arcane.iris.generation.hydrology.cave.HydrologyCaveCell;
import art.arcane.iris.generation.mantle.TerrainMatterView;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.runtime.IrisEngineMantle;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.hunk.Hunk;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.mantle.runtime.MantleHooks;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import com.google.common.cache.Cache;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Standalone Forge 1.20.1 smoke. Only the reference step is allowed to generate. */
public final class NaturalColumnsSmoke {
    private static final int MIN = -64;
    // Sites from CaveColumnsSmoke. A selected v4 pack must leave the pilot river cut out.
    private static final Site SEA = new Site(-16375, -16387);
    private static final Site CHANNEL = new Site(762, 59);
    private static final Site EDGE = new Site(-1, -1);
    private static final Site CHAMBER = new Site(5, 0);

    private record Site(int x, int z) {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var access = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("auram-natural-columns-");
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(root.resolve("signed"), access, worker, 104729L, 384,
                    List.of(SEA, CHANNEL, EDGE, new Site(-7169, 512), new Site(-7168, 512)));
            check(root.resolve("tall"), access, worker, 8675309L, 1088, List.of(CHAMBER));
            checkPersistentWater(root.resolve("water"), access, worker);
            System.out.println("PASS authored natural columns, clipping, caves, water, eviction and non-publication");
        } finally {
            worker.shutdownNow();
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static void check(Path root, RegistryAccess access, ExecutorService worker, long seed, int height,
                              List<Site> sites) throws Exception {
        var input = PilotPack.install(root.resolve("source"), MIN, height, height);
        if (sites.contains(SEA)) {
            for (String key : List.of("shelf", "basin")) {
                Path file = input.resolve("biomes/" + key + ".json");
                var biome = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                biome.getAsJsonArray("layers").get(0).getAsJsonObject().getAsJsonArray("palette")
                        .get(0).getAsJsonObject().addProperty("block", "minecraft:deepslate[axis=x]");
                Files.writeString(file, biome.toString());
            }
        }
        if (sites.contains(CHAMBER)) {
            var file = input.resolve("caves/shapes/stone/high-passes.json");
            var shape = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            shape.addProperty("allowLava", true);
            shape.addProperty("lavaLevel", 0);
            Files.writeString(file, shape.toString());
        }
        var pack = new AuramEngine.Pack(input, "auram", seed, MIN, height, height, 62);
        var bounds = LevelHeightAccessor.create(MIN, height);
        var storage = root.resolve("world");
        try (var engine = AuramEngine.openPack(storage, pack, null, access, Thread.currentThread())) {
            var iris = (IrisEngine) field(engine, "engine");
            var before = files(storage);
            var cold = new ArrayList<NoiseColumn>();
            for (var site : sites) {
                NoiseColumn full = engine.baseColumn(site.x, site.z, bounds);
                cold.add(full);
                if (site.equals(EDGE)) checkCarvedWindows(engine, iris, full, bounds);
                checkRanges(engine, site, full, height);
                var mutable = engine.baseColumn(site.x, site.z, bounds);
                mutable.setBlock(MIN, Blocks.DIAMOND_BLOCK.defaultBlockState());
                require(engine.baseColumn(site.x, site.z, bounds).getBlock(MIN) == full.getBlock(MIN), "mutated cache");
            }
            if (sites.contains(SEA)) {
                var sea = cold.get(sites.indexOf(SEA));
                require(sea.getBlock(-28).is(Blocks.CAVE_AIR) && sea.getBlock(-29).is(Blocks.STONE), "sealed cave");
                var floor = sea.getBlock(50);
                require(floor.is(Blocks.DEEPSLATE) && floor.getValue(RotatedPillarBlock.AXIS) == Direction.Axis.X,
                        "authored seabed axis");
                require(sea.getBlock(62).is(Blocks.WATER) && sea.getBlock(63).isAir(), "sea level");
                require(engine.baseHeight(SEA.x, SEA.z, Heightmap.Types.OCEAN_FLOOR_WG, bounds) == 51, "ocean floor");
                require(engine.baseHeight(SEA.x, SEA.z, Heightmap.Types.WORLD_SURFACE_WG, bounds) == 63, "sea top");
            } else {
                var chamber = cold.get(0);
                require(chamber.getBlock(0).is(Blocks.LAVA) && chamber.getBlock(1).is(Blocks.CAVE_AIR),
                        "world-space lava cutoff");
            }
            unpublished(iris, sites);
            require(before.equals(files(storage)), "query changed world storage");
            for (int i = sites.size() - 1; i >= 0; i--) {
                var site = sites.get(i);
                var reference = worker.submit(() -> reference(iris, site, height)).get();
                compare(site, cold.get(i), reference, MIN, height);
                compare(site, engine.baseColumn(site.x, site.z, bounds), reference, MIN, height);
                evict(engine);
                var after = worker.submit(() -> engine.baseColumn(site.x, site.z, bounds)).get();
                compare(site, after, reference, MIN, height);
                checkRanges(engine, site, after, height);
            }
            require(iris.getGenerated() == sites.size(), "a base query generated extra terrain");
        }
    }

    private static void checkCarvedWindows(AuramEngine engine, IrisEngine iris, NoiseColumn cold,
                                           LevelHeightAccessor bounds) throws Exception {
        var sampler = field(engine, "naturalColumns");
        var raw = (Cache<?, ?>) field(sampler, "carved");
        var finished = (Cache<?, ?>) field(sampler, "caves");
        var key = new ColumnCaves.Key(iris.getGenerationSessions().currentSessionId(), EDGE.x >> 4, EDGE.z >> 4);
        var other = new ColumnCaves.Key(key.session() + 1, key.x(), key.z());
        var cached = raw.getIfPresent(key);
        require(cached != null && finished.getIfPresent(key) != null, "missing snapshots at negative edge");
        require(raw.getIfPresent(other) == null && finished.getIfPresent(other) == null, "cross-session cave hit");

        // Force a new loose-rock window to rebuild the same column from its pre-sweep snapshot.
        ((Cache<?, ?>) field(sampler, "columns")).invalidate(ChunkPos.asLong(EDGE.x, EDGE.z));
        finished.invalidate(key);
        var restored = engine.baseColumn(EDGE.x, EDGE.z, bounds);
        require(finished.getIfPresent(key) != null && raw.getIfPresent(key) == cached,
                "expected new final snapshot and unchanged raw snapshot");
        for (int y = bounds.getMinBuildHeight(); y < bounds.getMaxBuildHeight(); y++) {
            require(restored.getBlock(y) == cold.getBlock(y), "restored edge column at Y=" + y);
        }
        checkPrivateCopies(iris, key);
    }

    private static MantleChunk<Matter> blank(IrisEngine iris, ColumnCaves.Key key) {
        return new MantleChunk<>((iris.getHeight() + 15) >> 4, key.x(), key.z(),
                IrisEngineMantle.createRuntimeDataAdapter(iris.getData()), MantleHooks.NONE);
    }

    private static void checkPrivateCopies(IrisEngine iris, ColumnCaves.Key key) {
        var source = blank(iris, key);
        // Loose rock tests slice presence even if the last cavern was cleared.
        source.getOrCreate(2).slice(MatterCavern.class);
        var empty = ColumnCaves.Carved.capture(source, key.x(), key.z());
        source.deleteSlices(MatterCavern.class);
        var copy = blank(iris, key);
        empty.restore(copy);
        require(copy.exists(2) && copy.get(2).hasSlice(MatterCavern.class), "lost empty cavern slice");
        require(TerrainMatterView.get(copy, EDGE.x, 32, EDGE.z, MatterCavern.class) == null, "invented cavern");

        var lava = new MatterCavern(true, "hot", (byte) 2);
        var wet = new HydrologyCaveCell(HydrologyCaveAction.WET_SOURCE, HydrologyCaveCell.SEA_FLUID).in("wet");
        var dry = new HydrologyCaveCell(HydrologyCaveAction.DRY_AIR, HydrologyCaveCell.SEA_FLUID).in("dry");
        var guard = new HydrologyCaveCell(HydrologyCaveAction.SEAL_GUARD, HydrologyCaveCell.SEA_FLUID);
        int x0 = key.x() << 4, z0 = key.z() << 4;
        int top = iris.getHeight() - 1;
        var section = source.getOrCreate(top >> 4);
        section.slice(MatterCavern.class).set(15, top & 15, 15, lava);
        section.slice(HydrologyCaveCell.class).set(15, top & 15, 15, wet);
        source.getOrCreate(1).slice(HydrologyCaveCell.class).set(3, 4, 5, dry);
        source.getOrCreate(0).slice(HydrologyCaveCell.class).set(0, 0, 0, guard);
        var carved = ColumnCaves.Carved.capture(source, key.x(), key.z());
        require(carved.cells().covers(-1, -1), "wrong signed snapshot coordinates");
        section.slice(MatterCavern.class).set(15, top & 15, 15, null);
        section.slice(HydrologyCaveCell.class).set(15, top & 15, 15, dry);

        // Both the original mutable chunk and a previous sweep can change after capture.
        for (int pass = 1; pass <= 2; pass++) {
            var window = blank(iris, key);
            carved.restore(window);
            require(lava.equals(TerrainMatterView.get(window, EDGE.x, top, EDGE.z, MatterCavern.class)),
                    "lost raw lava on restore " + pass);
            require(wet.equals(TerrainMatterView.get(window, EDGE.x, top, EDGE.z, HydrologyCaveCell.class))
                    && wet.asCavern().equals(TerrainMatterView.getComposedCavern(window, EDGE.x, top, EDGE.z)),
                    "lost water precedence on restore " + pass);
            require(dry.equals(TerrainMatterView.get(window, x0 + 3, 20, z0 + 5, HydrologyCaveCell.class))
                    && guard.equals(TerrainMatterView.get(window, x0, 0, z0, HydrologyCaveCell.class)),
                    "lost dry or sealed cell on restore " + pass);
            window.get(top >> 4).slice(MatterCavern.class).set(15, top & 15, 15, null);
            window.deleteSlices(HydrologyCaveCell.class);
        }
    }

    private static BlockState[] reference(IrisEngine iris, Site site, int height) throws Exception {
        Hunk<NativeBlockState> blocks = Hunk.newArrayHunk(16, height, 16);
        Hunk<NativeBiome> biomes = Hunk.newArrayHunk(16, height, 16);
        var land = iris.generateLand(site.x & ~15, site.z & ~15, blocks, biomes, null);
        var states = new BlockState[height];
        for (int i = 0; i < height; i++) {
            var block = blocks.getRaw(site.x & 15, i, site.z & 15);
            states[i] = block == null ? Blocks.AIR.defaultBlockState() : (BlockState) block.nativeHandle();
        }
        iris.generateContent(land, blocks, biomes);
        return states;
    }

    private static void checkRanges(AuramEngine engine, Site site, NoiseColumn full, int height) {
        for (var level : List.of(LevelHeightAccessor.create(MIN, height), LevelHeightAccessor.create(MIN - 16, height + 32),
                LevelHeightAccessor.create(-42, 16), LevelHeightAccessor.create(-16, 24),
                LevelHeightAccessor.create(52, 10), LevelHeightAccessor.create(MIN - 32, 16),
                LevelHeightAccessor.create(MIN + height, 16))) {
            var clipped = engine.baseColumn(site.x, site.z, level);
            int min = level.getMinBuildHeight(), top = level.getMaxBuildHeight();
            for (int y = min; y < top; y++) {
                var expected = y < MIN || y >= MIN + height ? Blocks.AIR.defaultBlockState() : full.getBlock(y);
                require(expected == clipped.getBlock(y), "clip mismatch at " + site + " Y=" + y);
            }
            for (var type : Heightmap.Types.values()) {
                int expected = top;
                while (expected > min && !type.isOpaque().test(clipped.getBlock(expected - 1))) expected--;
                require(engine.baseHeight(site.x, site.z, type, level) == expected, "wrong " + type + " for " + site);
            }
        }
    }

    private static void checkPersistentWater(Path root, RegistryAccess access, ExecutorService worker) throws Exception {
        var input = PilotPack.install(root.resolve("source"), MIN, 384, 384);
        var file = input.resolve("dimensions/auram.json");
        var dimension = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        dimension.add("hydrology", JsonParser.parseString("""
                {"enabled":true,"persist":true,"prefetchRings":0,"density":0.5}
                """));
        Files.writeString(file, dimension.toString());
        var pack = new AuramEngine.Pack(input, "auram", 104729L, MIN, 384, 384, 62);
        var storage = root.resolve("world");
        var bounds = LevelHeightAccessor.create(MIN, 384);
        try (var engine = AuramEngine.openPack(storage, pack, null, access, Thread.currentThread())) {
            var iris = (IrisEngine) field(engine, "engine");
            require(iris.getComplex().getHydrologyRuntime().enabled(), "hydrology disabled");
            var before = files(storage);
            var owner = engine.baseColumn(SEA.x, SEA.z, bounds);
            evict(engine);
            var workerResult = worker.submit(() -> engine.baseColumn(SEA.x, SEA.z, bounds)).get();
            for (int y = MIN; y < 320; y++) require(owner.getBlock(y) == workerResult.getBlock(y), "water at " + y);
            unpublished(iris, List.of(SEA));
            require(before.equals(files(storage)), "query persisted water plans");
        }
    }

    private static void compare(Site site, NoiseColumn actual, BlockState[] expected, int min, int height) {
        for (int i = 0; i < height; i++) {
            var found = actual.getBlock(min + i);
            if (found != expected[i]) {
                throw new AssertionError(site + " Y=" + (min + i) + " expected=" + expected[i] + " actual=" + found);
            }
        }
    }

    private static void unpublished(IrisEngine iris, List<Site> sites) {
        var mantle = iris.getMantle().getMantle();
        require(iris.getGenerated() == 0 && iris.getEngineData().getStatistics().getChunksGenerated() == 0,
                "query generated terrain");
        require(IrisContext.get() == null && iris.getGenerationSessions().activeLeases() == 0, "leaked scope");
        require(mantle.getLoadedRegionCount() == 0, "query loaded a mantle region");
        for (var site : sites) {
            int cx = site.x >> 4, cz = site.z >> 4;
            require(!mantle.hasLoadedFlag(cx, cz, MantleFlag.REAL)
                    && !mantle.hasLoadedFlag(cx, cz, MantleFlag.PLANNED), "published " + site);
        }
    }

    private static List<String> files(Path root) throws Exception {
        try (var paths = Files.walk(root)) {
            var result = new ArrayList<String>();
            for (var file : paths.sorted().toList()) {
                result.add(root.relativize(file) + " " + Files.size(file) + " " + Files.getLastModifiedTime(file));
            }
            return result;
        }
    }

    private static void evict(AuramEngine engine) throws Exception {
        var sampler = field(engine, "naturalColumns");
        ((Cache<?, ?>) field(sampler, "carved")).invalidateAll();
        ((Cache<?, ?>) field(sampler, "columns")).invalidateAll();
        ((Cache<?, ?>) field(sampler, "caves")).invalidateAll();
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
