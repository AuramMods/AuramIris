package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.volmlib.util.mantle.flag.MantleFlag;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/** Compare structure queries made before NOISE with the actual filled protochunk, before SURFACE. */
final class CaveColumnsSmoke {
    private record Site(int x, int z, int bed, boolean channel) {
        Site(int x, int z, int bed) { this(x, z, bed, false); }
        ChunkPos chunk() { return new ChunkPos(x >> 4, z >> 4); }
    }

    private static final Site PASS = new Site(5, 0, 70);
    private static final Site CAVE = new Site(-16375, -16387, 50);
    private static final LevelHeightAccessor CLIPPED = LevelHeightAccessor.create(-42, 16);

    static void run(IrisChunkGenerator preset, NoiseBasedChunkGenerator tall,
                    HolderGetter<NormalNoise.NoiseParameters> noise) throws Exception {
        RegistryAccess access = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("auram-cave-columns-");
        try {
            for (var base : List.of(preset, tall)) {
                check(root, access, preset.apply(base), noise, 104729L, List.of(CAVE,
                        new Site(-1, -1, 28), new Site(0, -1, 28),
                        new Site(-7169, 512, 20), new Site(-7168, 512, 20),
                        new Site(539, -7, 54), new Site(751, 59, 62),
                        new Site(762, 59, 58, true), new Site(969, 80, 41)));
                // These two chunks include openings made by Iris's loose rock sweep.
                check(root, access, preset.apply(base), noise, -123456789L, List.of(new Site(531, -10, 62)));
                check(root, access, preset.apply(base), noise, 8675309L, List.of(new Site(16, -3, 71), PASS));
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static void check(Path root, RegistryAccess access, IrisChunkGenerator generator,
                              HolderGetter<NormalNoise.NoiseParameters> noise, long seed, List<Site> sites) throws Exception {
        int height = generator.getGenDepth();
        var bounds = LevelHeightAccessor.create(-64, height);
        var random = RandomState.create(generator.generatorSettings().value(), noise, seed);
        Path world = root.resolve(seed + "-" + height);
        try (var engine = AuramEngineSmoke.open(world, access, seed, height); generator) {
            IrisEngine iris = bindOffline(generator, engine, access);
            generator.accept((state, pos) -> {
                var mask = engine.caveMask(pos.x, pos.z);
                return point -> {
                    int x = point.blockX(), y = point.blockY(), z = point.blockZ();
                    require(!mask.contains(x & 15, y, z & 15) && y <= generator.applyAsInt(x, z),
                            "vein filler called on air or water");
                    return Blocks.RAW_IRON_BLOCK.defaultBlockState();
                };
            });

            if (seed == 104729L) checkClipped(generator, random);
            if (seed == 8675309L) {
                // High Passes spans Y -6 through 12 here, above the original tunnel profile.
                var clip = LevelHeightAccessor.create(-16, 24);
                for (var type : Heightmap.Types.values()) {
                    require(generator.getBaseHeight(PASS.x, PASS.z, type, clip, random) == -6,
                            "clipped height missed the upper chamber for " + type);
                }
                var column = generator.getBaseColumn(PASS.x, PASS.z, bounds, random);
                for (int y = -6; y <= 12; y++) {
                    require(column.getBlock(y).is(Blocks.CAVE_AIR), "interrupted v4 chamber at " + y);
                }
                require(column.getBlock(13).is(Blocks.RAW_IRON_BLOCK),
                        "veins crossed the chamber roof");
            }
            var before = new ArrayList<NoiseColumn>();
            for (Site site : sites) {
                require(generator.applyAsInt(site.x, site.z) == site.bed, "wrong bed at " + site);
                require(generator.applyAsLong(site.x, site.z) == TerrainColumn.pack(site.bed, site.channel),
                        "wrong packed channel role at " + site);
                before.add(generator.getBaseColumn(site.x, site.z, bounds, random));
            }
            NoiseColumn first = before.get(0);
            if (seed == 104729L) {
                require(first.getBlock(-28).is(Blocks.CAVE_AIR) && first.getBlock(-29).is(Blocks.RAW_IRON_BLOCK)
                        && first.getBlock(-22).is(Blocks.RAW_IRON_BLOCK), "lost sealed cave or vein supports");
                if (height == 384) checkEviction(generator, random);
            } else {
                int y = seed == -123456789L ? -37 : -20;
                require(first.getBlock(y).is(Blocks.CAVE_AIR), "missed loose rock opening for " + seed);
            }
            checkUnpublished(iris, sites);

            // Fill in reverse order, then read again from each new snapshot.
            for (int i = sites.size() - 1; i >= 0; i--) {
                Site site = sites.get(i);
                var chunk = new ProtoChunk(site.chunk(), UpgradeData.EMPTY, bounds, access.registryOrThrow(Registries.BIOME), null);
                generator.fillFromNoise(Runnable::run, null, random, null, chunk).join();
                compare(generator, random, chunk, site, bounds, before.get(i));
                compare(generator, random, chunk, site, bounds, generator.getBaseColumn(site.x, site.z, bounds, random));
                for (var clip : List.of(CLIPPED, LevelHeightAccessor.create(-28, 6),
                        LevelHeightAccessor.create(-80, 24), LevelHeightAccessor.create(height - 64, 16))) {
                    compare(generator, random, chunk, site, clip, generator.getBaseColumn(site.x, site.z, clip, random));
                }
                require(chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, site.x & 15, site.z & 15) == site.bed
                        && chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, site.x & 15, site.z & 15) == Math.max(62, site.bed),
                        "wrong NOISE heightmaps at " + site);
            }
            require(iris.getGenerated() == sites.size(), "query generated an extra chunk");
        }
        require(generator.dimensionLabel() == null, "generator retained a closed world");
        System.out.println("PASS Iris cave columns seed=" + seed + " height=" + height + " sites=" + sites.size());
    }

    private static void checkClipped(IrisChunkGenerator generator, RandomState random) {
        for (var type : Heightmap.Types.values()) {
            require(generator.getBaseHeight(CAVE.x, CAVE.z, type, CLIPPED, random) == -28,
                    "clipped height counted air for " + type);
        }
        require(generator.getBaseColumn(CAVE.x, CAVE.z, CLIPPED, random).getBlock(-28).is(Blocks.CAVE_AIR),
                "clipped query lost opening");
        require(IrisContext.get() == null && !ChunkBakeCache.inSparseScope(), "leaked query context");
    }

    private static void checkEviction(IrisChunkGenerator generator, RandomState random) throws Exception {
        // Pass the 32-entry mask cache limit without filling a chunk. Race two reads of the evicted site.
        for (int i = 1; i <= 33; i++) generator.getBaseColumn(CAVE.x + 16 * i, CAVE.z, CLIPPED, random);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> checkClipped(generator, random));
            var second = pool.submit(() -> checkClipped(generator, random));
            first.get();
            second.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void compare(IrisChunkGenerator generator, RandomState random, ProtoChunk chunk, Site site,
                                LevelHeightAccessor level, NoiseColumn query) {
        int min = level.getMinBuildHeight();
        int top = level.getMaxBuildHeight();
        for (int y = min; y < top; y++) {
            BlockState actual = chunk.isOutsideBuildHeight(y) ? Blocks.AIR.defaultBlockState()
                    : chunk.getSection(chunk.getSectionIndex(y)).getBlockState(site.x & 15, y & 15, site.z & 15);
            if (query.getBlock(y) != actual) {
                throw new AssertionError(site + " Y=" + y + " query=" + query.getBlock(y) + " NOISE=" + actual);
            }
        }
        for (var type : Heightmap.Types.values()) {
            int expected = top;
            while (expected > min && !type.isOpaque().test(query.getBlock(expected - 1))) expected--;
            require(generator.getBaseHeight(site.x, site.z, type, level, random) == expected,
                    "height mismatch for " + type + " at " + site + " range " + min + ".." + top);
        }
    }

    private static void checkUnpublished(IrisEngine iris, List<Site> sites) {
        var mantle = iris.getMantle().getMantle();
        require(iris.getGenerated() == 0 && iris.getEngineData().getStatistics().getChunksGenerated() == 0
                && mantle.getLoadedRegionCount() == 0 && iris.getGenerationSessions().activeLeases() == 0,
                "sparse query generated terrain or leaked a lease");
        for (Site site : sites) {
            var pos = site.chunk();
            require(!mantle.hasLoadedFlag(pos.x, pos.z, MantleFlag.REAL)
                    && !mantle.hasLoadedFlag(pos.x, pos.z, MantleFlag.PLANNED), "published " + pos);
        }
    }

    // The production bind takes a ServerLevel. Populate its per-save fields without starting a server.
    private static IrisEngine bindOffline(IrisChunkGenerator generator, AuramEngine engine, RegistryAccess access)
            throws ReflectiveOperationException {
        var terrain = (IrisTerrain) field(generator, "terrain").get(generator);
        field(terrain, "registry").set(terrain, access.lookupOrThrow(Registries.BLOCK));
        field(terrain, "minY").setInt(terrain, generator.getMinY());
        field(terrain, "height").setInt(terrain, generator.getGenDepth());
        field(terrain, "capacity").setInt(terrain, 1);
        field(terrain, "engine").set(terrain, engine);
        field(terrain, "columns").set(terrain, new IrisTerrain.ColumnCache(engine::column));
        return (IrisEngine) field(engine, "engine").get(engine);
    }

    private static Field field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
