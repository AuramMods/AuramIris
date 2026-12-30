package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.mode.ModeOverworld;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.StudioPreviewBindingSmoke;
import art.arcane.volmlib.util.math.RNG;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

/** Standalone Java 17 positive control for the vanilla-only 4024 first-chunk replay. */
public final class ForgeBiomeChunkSmoke {
    private static final long SEED = 104729L;
    private static final String ROSTER = "data/irisworldgen/auram/overworld-biomes.json";

    private ForgeBiomeChunkSmoke() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: ForgeBiomeChunkSmoke <extracted-pack> <exported-resource-root>");
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var pack = pack(Path.of(args[0]).toRealPath());
        var resources = Path.of(args[1]).toRealPath();
        Path world = Files.createTempDirectory("iris-4024-origin-");
        try {
            var access = generate(world, pack, resources, Optional.empty());
            if (pack.height() == 1088) StudioPreviewBindingSmoke.run(world, pack, access);
        } finally {
            AtomicDirectoryPublisher.deleteTree(world);
        }
        System.out.println("PASS ForgeBiomeChunkSmoke");
    }

    /** Exercise the save-local snapshot after the Studio owner directory has gone offline. */
    public static void published(Path world, AuramEngine.Pack pack, String fingerprint) throws IOException {
        var roster = ForgeBiomeChunkSmoke.class.getResource("/" + ROSTER);
        if (roster == null) throw new IOException("Missing packaged " + ROSTER);
        Path storage = world.resolve("iris/runtime").resolve(pack.dimensionKey());
        // Walk the same resource tree as the standalone exporter check, including unexpected files.
        try (var jar = roster.openConnection() instanceof JarURLConnection connection
                ? FileSystems.newFileSystem(Path.of(connection.getJarFileURL().toURI())) : null) {
            Path resources;
            if (jar != null) {
                resources = jar.getPath("/");
            } else {
                resources = Path.of(roster.toURI());
                for (String ignored : ROSTER.split("/")) resources = resources.getParent();
            }
            generate(storage, pack, resources, Optional.of(fingerprint));
        } catch (URISyntaxException e) {
            throw new IOException("Invalid packaged roster location", e);
        }
        System.out.println("PASS save-local edited fingerprint, seed, mode, generation, roster and shutdown");
    }

    private static RegistryAccess generate(Path storage, AuramEngine.Pack pack, Path resources, Optional<String> pin)
            throws IOException {
        var roster = read(resources.resolve(ROSTER));
        var rows = rows(roster);
        if (pin.isPresent()) {
            require(rows.size() == 435, "wrong production roster");
            require(!pin.get().equals(roster.get("generation_pack_fingerprint").getAsString()), "expected edited pack");
        }
        var access = registries(resources, rows);
        try (var adapter = AuramEngine.openPack(storage, pack, null, access, Thread.currentThread(), pin)) {
            require(adapter.modeType() == ModeOverworld.class && "overworld v4024".equals(adapter.dimensionLabel()),
                    "Expected Overworld 4024, got " + adapter.dimensionLabel());
            var platform = (ForgePlatform) IrisPlatforms.get();
            require(platform.isMainThread(), "Lost binding owner");
            var terrain = (ForgeTerrainRegistries) platform.registries();
            var bridge = terrain.generationRegistry();
            require(bridge.registry(Registries.BIOME) == access.registryOrThrow(Registries.BIOME),
                    "ForgePlatform bound a different biome registry");

            // Use the very snapshot loaded by openPack, as in CaveColumnsSmoke.bindOffline.
            var field = AuramEngine.class.getDeclaredField("engine");
            field.setAccessible(true);
            var engine = (IrisEngine) field.get(adapter);
            require(engine.getWorld().getRawWorldSeed() == SEED, "Wrong runtime seed");
            if (pin.isPresent()) {
                require(pin.get().equals(adapter.generationPackFingerprint()), "engine used a different pack");
            } else {
                verifyRoster(engine, terrain, roster, rows);
            }

            var worker = Executors.newSingleThreadExecutor();
            try {
                worker.submit(() -> {
                    require(!platform.isMainThread(), "Hydrology must run off the binding thread");
                    System.out.println("generator=" + Thread.currentThread().getName() + " seed=" + SEED
                            + " chunk=(0,0) minY=" + pack.minY() + " height=" + pack.height());
                    var chunk = adapter.generate(0, 0);
                    require(!engine.hasFailed(), "Iris failed during generation");
                    inspect(engine, pack, terrain, rows, chunk);
                }).get();
            } finally {
                worker.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while generating origin chunk", e);
        } catch (ReflectiveOperationException | ExecutionException e) {
            throw new IOException("Origin chunk generation failed", e);
        }
        require(!IrisPlatforms.isBound(), "Leaked ForgePlatform binding");
        return access;
    }

    private static AuramEngine.Pack pack(Path directory) throws IOException {
        var dimension = read(directory.resolve("dimensions/overworld.json"));
        var bounds = dimension.getAsJsonObject("dimensionHeight");
        int min = bounds.get("min").getAsInt();
        int height = bounds.get("max").getAsInt() - min;
        int logical = dimension.get("logicalHeight").getAsInt();
        int water = dimension.get("fluidHeight").getAsInt();
        require((min == -256 && height == 768 && logical == 512 && water == 50)
                        || (min == -64 && height == 1088 && logical == 1088 && water == 62),
                "Unknown 4024 layout " + bounds + " logical=" + logical + " water=" + water);
        return new AuramEngine.Pack(directory, "overworld", SEED, min, height, logical, water);
    }

    private static Map<String, JsonObject> rows(JsonObject roster) {
        require(roster.get("schema").getAsInt() == 1 && roster.get("dimension").getAsString().equals("overworld")
                        && roster.get("minecraft_version").getAsString().equals("1.20.1")
                        && roster.get("world_data_version").getAsInt() == 3465
                        && roster.get("pack_format").getAsInt() == 15, "Wrong biome roster version or dimension");
        require(roster.get("content_gate_ready").getAsBoolean(), "Resources came from an unbound export");
        var rows = new TreeMap<String, JsonObject>();
        for (var element : roster.getAsJsonArray("biomes")) {
            var row = element.getAsJsonObject();
            String key = row.get("physical_key").getAsString();
            require(key.matches("iris:biomes/[0-9a-f]{64}"), "Invalid physical key " + key);
            require(rows.isEmpty() || rows.lastKey().compareTo(key) < 0, "Duplicate or unordered key " + key);
            String previousTag = "";
            for (var tag : row.getAsJsonArray("tags")) {
                String name = tag.getAsString();
                var id = ResourceLocation.tryParse(name);
                require(id != null && name.equals(id.toString()) && previousTag.compareTo(name) < 0,
                        "Invalid or unordered tag " + name + " for " + key);
                previousTag = name;
            }
            rows.put(key, row);
        }
        require(!rows.isEmpty(), "Empty biome roster");
        return rows;
    }

    private static RegistryAccess registries(Path resources, Map<String, JsonObject> rows) throws IOException {
        var vanilla = VanillaRegistries.createLookup();
        var ops = RegistryOps.create(JsonOps.INSTANCE, vanilla);
        var biomes = copy(vanilla, Registries.BIOME);
        int original = biomes.size();
        var missing = new HashSet<>(rows.keySet());
        // Discover actual resources independently. A doubled biomes/ prefix must change the ID.
        Path root = resources.resolve("data/iris/worldgen/biome");
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                String path = root.relativize(file).toString().replace('\\', '/');
                var id = new ResourceLocation("iris", path.substring(0, path.length() - ".json".length()));
                require(missing.remove(id.toString()), "Unexpected biome " + id + " from " + file);
                String declared = rows.get(id.toString()).get("resource").getAsString();
                require(resources.relativize(file).toString().replace('\\', '/').equals(declared),
                        "Roster points to " + declared + " for " + file);
                Biome biome = Biome.DIRECT_CODEC.parse(ops, read(file)).getOrThrow(false, error -> {
                    throw new AssertionError("Biome codec rejected " + file + " — " + error);
                });
                biomes.register(ResourceKey.create(Registries.BIOME, id), biome, Lifecycle.stable());
            }
        }
        require(missing.isEmpty(), "Missing biome resources " + missing);
        require(biomes.size() == original + rows.size(), "Incorrect biome registry size");
        var entries = new ArrayList<Registry<?>>();
        BuiltInRegistries.REGISTRY.forEach(entries::add);
        entries.add(biomes);
        entries.add(copy(vanilla, Registries.STRUCTURE));
        entries.add(copy(vanilla, Registries.STRUCTURE_SET));
        entries.add(copy(vanilla, Registries.TEMPLATE_POOL));
        var access = new RegistryAccess.ImmutableRegistryAccess(entries).freeze();
        System.out.println("vanillaBiomes=" + original + " decodedIrisBiomes=" + rows.size());
        return access;
    }

    private static <T> MappedRegistry<T> copy(HolderLookup.Provider vanilla, ResourceKey<Registry<T>> key) {
        MappedRegistry<T> registry = new MappedRegistry<>(key, Lifecycle.stable());
        vanilla.lookupOrThrow(key).listElements()
                .forEach(holder -> registry.register(holder.key(), holder.value(), Lifecycle.stable()));
        return registry;
    }

    private static void verifyRoster(IrisEngine engine, ForgeTerrainRegistries terrain, JsonObject roster,
                                     Map<String, JsonObject> rows) {
        var data = engine.getData();
        var dimension = engine.getDimension();
        var bridge = terrain.generationRegistry();
        require(data.getContentGate().ready(), "Runtime content registry unavailable");
        String fingerprint = data.generationPackFingerprint();
        require(fingerprint.equals(roster.get("generation_pack_fingerprint").getAsString()),
                "Roster and runtime use different packs, runtime fingerprint=" + fingerprint);
        var unseen = new HashSet<>(rows.keySet());
        for (var profile : dimension.getReachableBiomes(engine)) {
            if (!profile.isCustom()) continue;
            for (var custom : profile.getCustomDerivitives()) {
                String key = data.customBiomeResourceKey(dimension, custom);
                String logical = dimension.getLoadKey() + ":" + custom.getId();
                require(unseen.remove(key), "Missing or repeated runtime derivative " + logical + " -> " + key);
                var row = rows.get(key);
                require(row.get("logical_key").getAsString().equals(logical)
                                && row.get("source_biome").getAsString().equals(profile.getLoadKey())
                                && row.get("custom_id").getAsString().equals(custom.getId())
                                && row.get("vanilla_derivative").getAsString()
                                .equals(Objects.toString(profile.getVanillaDerivativeKey(), "")),
                        "Incorrect source for " + logical + " -> " + key + " in " + row);

                var holder = bridge.requireCustomBiome(data, dimension, custom);
                require(holder.key().location().toString().equals(key), "Wrong holder for " + key);
                // A legal vanilla biome copied under a custom key can also pass the codec.
                var value = holder.value();
                require(value.getBaseTemperature() == (float) custom.getTemperature()
                                && value.getSkyColor() == rgb(custom.getSkyColor())
                                && value.getFogColor() == rgb(custom.getFogColor())
                                && value.getWaterColor() == rgb(custom.getWaterColor()),
                        "Decoded climate or colors differ from " + logical + " at " + key);
            }
        }
        require(unseen.isEmpty(), "Unreachable entries in biome roster " + unseen);
        System.out.println("verifiedRuntimeBiomes=" + rows.size() + " fingerprint=" + fingerprint);
    }

    private static int rgb(String color) {
        return Integer.parseInt(color.startsWith("#") ? color.substring(1) : color, 16);
    }

    private static void inspect(IrisEngine engine, AuramEngine.Pack pack, ForgeTerrainRegistries terrain,
                                Map<String, JsonObject> rows, AuramEngine.Terrain chunk) {
        var counts = new TreeMap<String, Integer>();
        var rng = new RNG(engine.getSeedManager().getBiome());
        var surface = engine.getComplex().getTrueBiomeStream();
        int cells = 0, solids = 0, nonVanilla = 0, columns = 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                // Match IrisBiomeActuator's selection at internal Y 0, before any floating overlays.
                var profile = surface.get(x, z);
                require(profile.isCustom(), "Non-custom 4024 surface " + profile.getLoadKey());
                var custom = profile.getCustomBiome(rng, engine, x, 0, z);
                String expected = engine.getData().customBiomeResourceKey(engine.getDimension(), custom);
                String bottom = chunk.biome(x, pack.minY(), z);
                require(expected.equals(bottom), "Column " + x + "," + z + " expected " + expected + " got " + bottom);
                if (x == 0 && z == 0) {
                    System.out.println("origin profile=" + profile.getLoadKey() + " id=" + custom.getId()
                            + " registered=" + terrain.generationRegistry().requireBiome(bottom).key().location());
                }
                columns++;
                for (int y = pack.minY(); y < pack.minY() + pack.height(); y++) {
                    String key = chunk.biome(x, y, z);
                    if (!rows.containsKey(key)) {
                        throw new AssertionError("Unlisted biome " + key + " at " + x + "," + y + "," + z);
                    }
                    counts.merge(key, 1, Integer::sum);
                    if (!key.startsWith("minecraft:")) nonVanilla++;
                    if (terrain.block(chunk.block(x, y, z)).isSolid()) solids++;
                    cells++;
                }
            }
        }
        // Only consult the SPI after generation so this test never primes the actuator's native cache.
        for (String key : counts.keySet()) {
            var nativeBiome = terrain.biome(key);
            var holder = terrain.generationRegistry().requireBiome(key);
            require(nativeBiome != null && key.equals(nativeBiome.key()) && nativeBiome.nativeHandle() == holder.value(),
                    "Physical lookup lost registered biome " + key);
        }
        System.out.println("columns=" + columns + " cells=" + cells + " solids=" + solids
                + " nonVanillaCells=" + nonVanilla + " distinctIrisKeys=" + counts.size() + " biomes=" + counts);
        require(columns == 256 && cells == 256 * pack.height() && nonVanilla == cells && solids > 0,
                "Incomplete 4024 origin chunk");
    }

    private static JsonObject read(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
