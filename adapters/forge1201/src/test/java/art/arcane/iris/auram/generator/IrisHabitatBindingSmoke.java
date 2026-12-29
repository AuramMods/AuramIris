package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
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
        try (var disabled = old.apply(base)) {
            require(!disabled.irisHabitatsEnabled() && disabled.apply(1L) == base.getBiomeSource(), "legacy opt-in");
            require(codec.encodeStart(nativeOps, disabled).result().orElseThrow().equals(legacy), "changed legacy save");
            require(disabled.planCamp(0, 0, 0, (x, y, z) -> true).isEmpty(), "legacy camp");
        }

        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var expected = IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup());
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS)));
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var preset = codec.parse(RegistryOps.create(JsonOps.INSTANCE, registries), presetMarker()).result().orElseThrow();
        require(!preset.irisHabitatsEnabled() && preset.apply(1L) == preset.getBiomeSource(), "activated decoded preset");
        var marker = legacy.copy();
        marker.putInt("habitat_version", 1);
        require(codec.encodeStart(ops, preset).result().orElseThrow().equals(marker), "lost preset selection");

        var live = preset.apply(base);
        require(live.irisHabitatsEnabled() && live.getBiomeSource() == base.getBiomeSource()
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
        require(!expected.plains().isBound() && List.copyOf(source.possibleBiomes()).equals(
                List.of(plains, expected.plains(), expected.osaka(), expected.calcite())), "lost registry references");
        var saved = codec.encodeStart(ops, live).result().orElseThrow();
        require(saved.equals(marker), "serialized live source");
        try (var reopened = codec.parse(ops, saved).result().orElseThrow().apply(base)) {
            require(reopened.irisHabitatsEnabled() && reopened.apply(104729L) != source, "reused a save's wrapper");
        }
        marker.putInt("habitat_version", 2);
        require(codec.parse(ops, marker).error().isPresent(), "accepted unknown habitat version");

        var climate = Climate.empty();
        // A signed foothills witness at block (584, 70, -8040) for seed 104729.
        require(source.getNoiseBiome(146, 17, -2010, climate) == plains
                && live.planCamp(216, 1048, 0, (x, y, z) -> true).isEmpty(), "sampled unbound terrain");
        var world = Files.createTempDirectory("auram-habitat-bind-");
        try (var engine = AuramEngineSmoke.open(world, AuramEngineSmoke.vanillaRegistries(), 104729L, 384); live) {
            var terrain = bindTerrain(live, engine);
            require(source.getNoiseBiome(146, 17, -2010, climate) == expected.plains()
                    && source.getNoiseBiome(146, 14, -2010, climate) == plains, "surface or depth mismatch");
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
        require(!live.irisHabitatsEnabled() && live.apply(104729L) == source
                && source.getNoiseBiome(146, 17, -2010, climate) == plains
                && live.planCamp(216, 1048, 0, (x, y, z) -> true).isEmpty(), "retained closed habitat state");
        System.out.println("PASS Iris preset marker, native bake, late binding, signed habitat, camp and shutdown");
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
