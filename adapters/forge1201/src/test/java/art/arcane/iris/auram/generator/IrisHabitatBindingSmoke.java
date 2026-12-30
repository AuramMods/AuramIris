package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.objects.Habitat;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongFunction;
import java.util.stream.Stream;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;

/** Exercise the generator side of the bake and createState handoffs after registry bootstrap. */
public final class IrisHabitatBindingSmoke {
    private IrisHabitatBindingSmoke() {}

    public static void run() throws Exception {
        var vanilla = VanillaRegistries.createLookup();
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var legacy = new CompoundTag();
        legacy.putString("dimension", "auram");
        var nativeOps = RegistryOps.create(NbtOps.INSTANCE, vanilla);
        var old = codec.parse(nativeOps, legacy).result().orElseThrow();
        var plains = vanilla.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        var base = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains), old.generatorSettings());
        // Neither form of disabled selection may need any Iris biome registry entries.
        var zero = legacy.copy();
        zero.putInt("habitat_version", 0);
        try (old; var explicit = codec.parse(nativeOps, zero).result().orElseThrow();
             var absent = old.apply(base); var off = explicit.apply(base)) {
            for (var disabled : List.of(absent, off)) {
                require(disabled.irisHabitatVersion() == 0 && !disabled.irisHabitatsEnabled()
                        && disabled.apply(1L) == base.getBiomeSource(), "legacy opt-in");
                require(codec.encodeStart(nativeOps, disabled).result().orElseThrow().equals(legacy),
                        "changed disabled save");
                require(disabled.planCamp(0, 0, 0, (x, y, z) -> true).isEmpty(), "legacy camp");
                checkNoRelics(disabled);
            }
        }

        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var original = IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup(), 1);
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS)));
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var marker = legacy.copy();
        for (int invalid : new int[] {-1, 3, Integer.MAX_VALUE}) {
            marker.putInt("habitat_version", invalid);
            require(codec.parse(ops, marker).error().isPresent(), "accepted habitat version " + invalid);
        }

        // Reopen an original save before the six additions are even present in the registry.
        marker.putInt("habitat_version", 1);
        try (var selected = codec.parse(ops, marker).result().orElseThrow();
             var v1 = selected.apply(base)) {
            require(selected.irisHabitatVersion() == 0 && selected.apply(1L) == selected.getBiomeSource(),
                    "activated decoded v1");
            require(v1.irisHabitatVersion() == 1 && v1.irisHabitatsEnabled(), "lost v1 selection");
            var first = v1.apply(104729L);
            require(first instanceof IrisBiomeSource && List.copyOf(first.possibleBiomes()).equals(
                    List.of(plains, original.plains(), original.osaka(), original.calcite())), "changed v1 roster");
            var saved = codec.encodeStart(ops, v1).result().orElseThrow();
            require(saved.equals(marker), "upgraded v1 save");
            try (var decoded = codec.parse(ops, saved).result().orElseThrow(); var reopened = decoded.apply(base)) {
                require(reopened.irisHabitatVersion() == 1 && reopened.apply(104729L) != first,
                        "lost v1 marker or reused runtime source");
            }
            checkNoRelics(v1);
        }

        var expected = IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup(), 2);
        var preset = codec.parse(RegistryOps.create(JsonOps.INSTANCE, registries), presetMarker()).result().orElseThrow();
        require(preset.irisHabitatVersion() == 0 && !preset.irisHabitatsEnabled()
                && preset.apply(1L) == preset.getBiomeSource(), "activated decoded preset");
        marker.putInt("habitat_version", 2);
        require(codec.encodeStart(ops, preset).result().orElseThrow().equals(marker), "lost preset selection");

        var live = preset.apply(base);
        preset.close();
        require(live.irisHabitatVersion() == 2 && live.irisHabitatsEnabled()
                && live.getBiomeSource() == base.getBiomeSource()
                && live.generatorSettings() == base.generatorSettings(), "changed native bake inputs");
        // Simulate startup replacing the source after bake, followed by Terrain installing the returned view.
        var field = ChunkGenerator.class.getDeclaredField("biomeSource");
        field.setAccessible(true);
        var replacement = new FixedBiomeSource(plains);
        field.set(live, replacement);
        LongFunction<BiomeSource> factory = live;
        var source = (IrisBiomeSource) factory.apply(104729L);
        require(source.delegate() == replacement && source == factory.apply(104729L), "lost final provider");
        field.set(live, source);
        require(factory.apply(104729L) == live.getBiomeSource(), "stacked runtime sources");
        var possible = Stream.concat(replacement.possibleBiomes().stream(), expected.ordered().stream()).toList();
        require(expected.ordered().size() == 9 && expected.ordered().stream().noneMatch(holder -> holder.isBound())
                && List.copyOf(source.possibleBiomes()).equals(possible), "lost v2 registry references");
        var saved = codec.encodeStart(ops, live).result().orElseThrow();
        require(saved.equals(marker), "serialized live source");
        try (var decoded = codec.parse(ops, saved).result().orElseThrow(); var reopened = decoded.apply(base)) {
            var next = reopened.apply(104729L);
            require(reopened.irisHabitatVersion() == 2 && next != source
                    && List.copyOf(next.possibleBiomes()).equals(possible), "changed or reused a save's wrapper");
        }
        checkNoRelics(live);

        var climate = Climate.empty();
        // A signed foothills witness at block (584, 70, -8040) for seed 104729.
        require(source.getNoiseBiome(146, 17, -2010, climate) == plains
                && live.planCamp(216, 1048, 0, (x, y, z) -> true).isEmpty(), "sampled unbound terrain");
        var world = Files.createTempDirectory("auram-habitat-bind-");
        try (var engine = AuramEngineSmoke.open(world, AuramEngineSmoke.vanillaRegistries(), 104729L, 384); live) {
            var terrain = bindTerrain(live, engine);
            require(source.getNoiseBiome(146, 17, -2010, climate) == expected.plains()
                    && source.getNoiseBiome(146, 14, -2010, climate) == plains, "surface or depth mismatch");
            checkWitnesses(vanilla, terrain, original, expected);
            var random = new WorldgenRandom(new LegacyRandomSource(0));
            random.setLargeFeatureSeed(104729L, 13, 65);
            long seed = random.nextLong() ^ 7301L;
            require(live.planCamp(216, 1048, seed, (x, y, z) -> false).isEmpty(), "ignored habitat rejection");
            var plan = live.planCamp(216, 1048, seed, (x, y, z) -> y == live.applyAsInt(x, z)).orElseThrow();
            require(!plan.ground().isEmpty() && !plan.pieces().isEmpty(), "missing terrain-aware camp");
            checkDrain(live, terrain, engine);
        } finally {
            try (var files = Files.walk(world)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        require(live.irisHabitatVersion() == 0 && !live.irisHabitatsEnabled() && live.apply(104729L) == source
                && source.getNoiseBiome(146, 17, -2010, climate) == plains
                && live.planCamp(216, 1048, 0, (x, y, z) -> true).isEmpty(), "retained closed habitat state");
        checkNoRelics(live);
        require(codec.encodeStart(ops, live).result().orElseThrow().equals(marker), "lost selection on close");
        System.out.println("PASS Iris markers 0/1/2, native bake, late binding, nine signed witnesses, camp and shutdown");
    }

    private static void checkNoRelics(IrisChunkGenerator generator) {
        for (var kind : RelicPlanner.Kind.values()) {
            require(generator.planRelic(kind, 0, 0, 0, (x, y, z) -> {
                throw new AssertionError("sampled disabled or unbound relic habitat");
            }).isEmpty(), "unexpected relic " + kind);
        }
    }

    private record Witness(Habitat habitat, int x, int y, int z) {}

    // Seed 104729, measured at signed quart origins. Fix only the native host and use the bound LAND sampler.
    private static void checkWitnesses(HolderLookup.Provider vanilla, IrisTerrain terrain,
                                       IrisBiomeSource.Habitats original, IrisBiomeSource.Habitats current) {
        var biomes = vanilla.lookupOrThrow(Registries.BIOME);
        var climate = Climate.empty();
        for (var point : List.of(
                new Witness(Habitat.TEMPERATE_PLAINS, 584, 70, -8040),
                new Witness(Habitat.OSAKA_VIOLET_FOREST, -2760, 78, -152),
                new Witness(Habitat.CALCITE_PEAKS, -1448, 161, 3944),
                new Witness(Habitat.UMBRELLA_SAVANNA, 10472, 79, -2408),
                new Witness(Habitat.SKYREACH_PINES, 584, 121, 1096),
                new Witness(Habitat.CAMBIAN_DRIFT, 824, 84, 1208),
                new Witness(Habitat.TROPICAL_PLAINS, -1112, 72, 2392),
                new Witness(Habitat.MESA_HOODOOS, -4984, 105, 488),
                new Witness(Habitat.AUTUMN_TUNDRA, -3400, 77, -2040))) {
            var host = biomes.getOrThrow(point.habitat().host());
            var target = current.holder(point.habitat());
            var nativeSource = new FixedBiomeSource(host);
            int x = point.x() >> 2;
            int y = point.y() >> 2;
            int z = point.z() >> 2;
            try (var first = new IrisBiomeSource(nativeSource, original, terrain::habitat);
                 var latest = new IrisBiomeSource(nativeSource, current, terrain::habitat)) {
                require(first.getNoiseBiome(x, y, z, climate) == (original.ordered().contains(target) ? target : host),
                        "changed v1 witness " + point);
                require(latest.getNoiseBiome(x, y, z, climate) == target
                        && latest.getNoiseBiome(x, y - 2, z, climate) == target
                        && latest.getNoiseBiome(x, y - 3, z, climate) == host, "changed v2 witness or depth " + point);
            }
        }
    }

    private static JsonObject presetMarker() throws Exception {
        String path = "/data/irisworldgen/worldgen/world_preset/auram.json";
        try (var input = IrisHabitatBindingSmoke.class.getResourceAsStream(path);
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            var dimensions = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonObject("dimensions");
            var generator = dimensions.getAsJsonObject("minecraft:overworld").getAsJsonObject("generator");
            require(generator.get("type").getAsString().equals("irisworldgen:iris"), "wrong preset generator");
            return generator;
        }
    }

    // Supply only the scalar fields normally bound from ServerLevel. No server or chunk is required.
    private static IrisTerrain bindTerrain(IrisChunkGenerator generator, AuramEngine engine) throws Exception {
        var terrainField = IrisChunkGenerator.class.getDeclaredField("terrain");
        terrainField.setAccessible(true);
        var terrain = (IrisTerrain) terrainField.get(generator);
        setColumns(terrain, engine::column);
        var active = IrisTerrain.class.getDeclaredField("engine");
        active.setAccessible(true);
        active.set(terrain, engine);
        return terrain;
    }

    private static void setColumns(IrisTerrain terrain, IrisTerrain.ColumnCache.Sampler sampler) throws Exception {
        var columns = IrisTerrain.class.getDeclaredField("columns");
        columns.setAccessible(true);
        columns.set(terrain, new IrisTerrain.ColumnCache(sampler));
    }

    private static void checkDrain(IrisChunkGenerator live, IrisTerrain terrain, AuramEngine engine) throws Exception {
        int x = -16375, z = -16387;
        long packed = engine.column(x, z);
        var full = LevelHeightAccessor.create(-64, 384);
        var clipped = LevelHeightAccessor.create(-42, 16);
        var type = Heightmap.Types.WORLD_SURFACE_WG;
        var field = IrisChunkGenerator.class.getDeclaredField("queries");
        field.setAccessible(true);
        var queries = (ReentrantReadWriteLock) field.get(live);
        var closingThread = Thread.currentThread();
        var entered = new CountDownLatch(4);
        var closed = new CountDownLatch(1);

        // Pause every miss between capturing the cache and using the engine. Only the actual queued
        // writer or a completed close releases it. A missed read lock lets close retire the engine first.
        setColumns(terrain, (bx, bz) -> {
            entered.countDown();
            try {
                while (!queries.hasQueuedThread(closingThread)) {
                    if (closed.await(1, TimeUnit.MILLISECONDS)) break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return engine.column(bx, bz);
        });

        var workers = Executors.newFixedThreadPool(4);
        try {
            var ground = workers.submit(() -> live.applyAsInt(x, z));
            var column = workers.submit(() -> live.applyAsLong(x, z));
            var surface = workers.submit(() -> live.getBaseHeight(x, z, type, full, null));
            var cave = workers.submit(() -> live.getBaseHeight(x, z, type, clipped, null));
            require(entered.await(10, TimeUnit.SECONDS), "scalar queries did not reach the sampler");
            int readers = queries.getReadLockCount();
            live.close();
            closed.countDown();
            require(ground.get() == 50 && column.get() == packed && surface.get() == 63 && cave.get() == -28,
                    "shutdown changed an in-flight scalar or cave height");
            require(readers == 4 && queries.getReadLockCount() == 0, "missing or leaked scalar read lock");
        } finally {
            closed.countDown();
            workers.shutdownNow();
        }
        expectClosed(() -> live.applyAsInt(x, z));
        expectClosed(() -> live.applyAsLong(x, z));
        expectClosed(() -> live.getBaseHeight(x, z, type, full, null));
        expectClosed(() -> live.getBaseHeight(x, z, type, clipped, null));
        require(live.dimensionLabel() == null && live.inspect(x, z) == null, "closed inspection");
        System.out.println("PASS Iris shutdown drained ground, packed column, full and clipped heights");
    }

    private static void expectClosed(Runnable query) {
        try {
            query.run();
            throw new AssertionError("accepted a query after close");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Overworld lifetime"), "unexpected post-close error");
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
