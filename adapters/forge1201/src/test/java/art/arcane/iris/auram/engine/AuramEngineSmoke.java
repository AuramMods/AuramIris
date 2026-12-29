package art.arcane.iris.auram.engine;

import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.history.PackFlushSmoke;
import com.google.gson.JsonParser;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;

/** Standalone Java 17 smoke test. Run with the official-name vanilla Minecraft 1.20.1 jar first. */
public final class AuramEngineSmoke {
    public static void main(String[] args) throws Exception {
        PackFlushSmoke.run();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        RegistryAccess registries = vanillaRegistries();
        checkWorld(registries, 384, 1088, 512);
        checkWorld(registries, 1088, 384, 1536);
    }

    private static void checkWorld(RegistryAccess registries, int height, int incompatible, int cacheSize) throws Exception {
        Path world = Files.createTempDirectory("auram-engine-");
        try {
            // Integrated servers can switch saves without restarting the JVM.
            Path iris = Files.createDirectories(world.resolve("iris"));
            Files.writeString(iris.resolve("iris.json"), """
                    {"performance":{"resourceLoaderCacheSize":%d}}
                    """.formatted(cacheSize));
            long[] first = generate(world, registries, height, cacheSize, false);
            Path dimension = world.resolve("iris/packs/auram/dimensions/auram.json");
            String original = Files.readString(dimension);
            var installedAt = Files.getLastModifiedTime(dimension);
            try (var rejected = AuramEngine.open(world, 123456789L, -64, incompatible, incompatible,
                    registries, Thread.currentThread())) {
                throw new AssertionError("Accepted incompatible height " + rejected);
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("Live Overworld")
                        && expected.getMessage().contains("[-64, " + (height - 64) + ")")
                        && expected.getMessage().contains("[-64, " + (incompatible - 64) + ")"),
                        "Wrong height failure: " + expected);
            }
            require(!IrisPlatforms.isBound(), "Failed open leaked platform");
            long[] second = generate(world, registries, height, cacheSize, true);
            require(Arrays.equals(first, second), "Chunk changed on restart");
            require(original.equals(Files.readString(dimension)) && installedAt.equals(Files.getLastModifiedTime(dimension)),
                    "Reopened world replaced its pack");
            checkNegativeGround(world.resolve("submerged"), registries, height);
            checkSavedV2(world.resolve("legacy"), registries, height);
            System.out.println("PASS height=" + height + " origin and terrain profiles repeated, incompatible pack rejected and preserved");
        } finally {
            try (var files = Files.walk(world)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static void checkNegativeGround(Path world, RegistryAccess access, int height) throws Exception {
        // Lower every contributor to the blended height, only in this disposable world.
        Path pack = PilotPack.install(world.resolve("iris/packs"), -64, height, height);
        try (var profiles = Files.newDirectoryStream(pack.resolve("biomes"), "*.json")) {
            for (Path file : profiles) {
                var biome = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                for (var link : biome.getAsJsonArray("generators")) {
                    var bounds = link.getAsJsonObject();
                    bounds.addProperty("min", -110);
                    bounds.addProperty("max", -90);
                }
                Files.writeString(file, biome.toString());
            }
        }
        try (var engine = AuramEngine.open(world, -123456789L, -64, height, height, access, Thread.currentThread())) {
            checkChunk(engine, -6, -3, height, true);
            require(engine.groundY(-96, -48) < 0, "Expected submerged ground below Y 0");
        }
        require(!IrisPlatforms.isBound(), "Submerged world leaked platform");
    }

    private static void checkSavedV2(Path world, RegistryAccess access, int height) throws Exception {
        // Recreate the pre-cave pack in a disposable save, before the bundled v3 opens it.
        Path pack = PilotPack.install(world.resolve("iris/packs"), -64, height, height);
        Path file = pack.resolve("dimensions/auram.json");
        var dimension = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        dimension.addProperty("version", 2);
        dimension.addProperty("carvingEnabled", false);
        dimension.remove("caves");
        dimension.remove("caveLavaHeight");
        Files.delete(pack.resolve("caves/noise/shared/shallow/sealed-tunnels.json"));
        String saved = dimension.toString();
        Files.writeString(file, saved);
        var installedAt = Files.getLastModifiedTime(file);
        try (var engine = open(world, access, 123456789L, height)) {
            require("auram v2".equals(engine.dimensionLabel()), "upgraded saved dimension");
            // AuramIris 5.2.1 engineSmoke17, same seed and chunk on both spans.
            long expected = height == 384 ? 1132110883093994838L : -602616718904312490L;
            require(checkChunk(engine, -1, -1, height, true) == expected, "v2 raw terrain changed");
        }
        require(Files.readString(file).equals(saved) && installedAt.equals(Files.getLastModifiedTime(file)),
                "replaced the saved v2 pack");
    }

    public static AuramEngine open(Path world, RegistryAccess access, long seed, int height) {
        return AuramEngine.open(world, seed, -64, height, height, access, Thread.currentThread());
    }

    public static RegistryAccess vanillaRegistries() {
        var lookup = VanillaRegistries.createLookup();
        var registries = new ArrayList<Registry<?>>();
        BuiltInRegistries.REGISTRY.forEach(registries::add);
        registries.add(copyRegistry(lookup, Registries.BIOME));
        registries.add(copyRegistry(lookup, Registries.STRUCTURE));
        registries.add(copyRegistry(lookup, Registries.STRUCTURE_SET));
        registries.add(copyRegistry(lookup, Registries.TEMPLATE_POOL));
        return new RegistryAccess.ImmutableRegistryAccess(registries).freeze();
    }

    private static <T> Registry<T> copyRegistry(HolderLookup.Provider lookup, ResourceKey<Registry<T>> key) {
        MappedRegistry<T> entries = new MappedRegistry<>(key, Lifecycle.stable());
        lookup.lookupOrThrow(key).listElements()
                .forEach(holder -> entries.register(holder.key(), holder.value(), Lifecycle.stable()));
        return entries.freeze();
    }

    private static List<ChunkPos> sampleChunks() {
        var chunks = new ArrayList<ChunkPos>();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                chunks.add(new ChunkPos(x, z));
            }
        }
        // The origin window on seed 123456789 is entirely submerged.
        chunks.add(new ChunkPos(152, -88));   // Basin
        chunks.add(new ChunkPos(208, 248));   // Shelf
        chunks.add(new ChunkPos(-249, -257)); // Strand
        chunks.add(new ChunkPos(248, 248));   // Downs
        chunks.add(new ChunkPos(184, 248));   // Foothills
        chunks.add(new ChunkPos(208, 104));   // Summits
        return chunks;
    }

    private static long[] generate(Path world, RegistryAccess access, int height, int cacheSize, boolean worker) throws Exception {
        var chunks = sampleChunks();
        long[] hashes = new long[chunks.size()];
        AuramEngine engine = AuramEngine.open(world, 123456789L, -64, height, height, access, Thread.currentThread());
        var pool = Executors.newSingleThreadExecutor();
        try (engine; AutoCloseable workerShutdown = pool::shutdownNow) {
            int actual = IrisSettings.get().getPerformance().getResourceLoaderCacheSize();
            require(actual == cacheSize, "Expected resourceLoaderCacheSize=" + cacheSize + ", got " + actual);
            System.out.println("height=" + height + " resourceLoaderCacheSize=" + actual);
            var registry = IrisPlatforms.get().registries();
            require(registry.block("AIR") == registry.air(), "Air is not interned");
            require(registry.blockOrNull("minecraft:no_such_block") == null, "Unknown block became air");
            var log = registry.block("minecraft:oak_log[axis=x]");
            require(log.key().equals("minecraft:oak_log[axis=x]"), "Lost non-default axis");
            require(log.withProperty("axis", "z").key().equals("minecraft:oak_log[axis=z]"), "Property change failed");
            require(engine.groundY(2432, -1408) < 50, "Missing deep ocean floor");
            require(engine.groundY(3328, 1664) >= 150, "Missing mountain relief");
            // Inspect only on the first pass. Reopening must produce the same blocks without inspection.
            if (!worker) {
                checkInspection(engine, 3328, 1664, "highlands", "summits");
                checkInspection(engine, 3968, 3968, "tidewater", "downs");
                checkInspection(engine, 2432, -1408, null, "basin");
                checkInspection(engine, -2688, -4096, "highlands", "summits");
                System.out.println("PASS locked Iris inspection at height=" + height);
            }
            // Reopen in reverse order, keeping each hash indexed by the original chunk coordinates.
            for (int i = 0; i < hashes.length; i++) {
                int index = worker ? hashes.length - 1 - i : i;
                ChunkPos chunk = chunks.get(index);
                int cx = chunk.x;
                int cz = chunk.z;
                hashes[index] = worker ? pool.submit(() -> checkChunk(engine, cx, cz, height, false)).get()
                        : checkChunk(engine, cx, cz, height, true);
            }
        }
        try {
            engine.groundY(0, 0);
            throw new AssertionError("groundY accepted a closed engine");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("closed"), "Wrong closed-engine failure: " + expected);
        }
        try {
            engine.caveMask(0, 0);
            throw new AssertionError("caveMask accepted a closed engine");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("closed"), "Wrong closed-engine failure: " + expected);
        }
        require(engine.inspect(0, 0) == null && engine.dimensionLabel() == null, "inspected closed engine");
        require(!IrisPlatforms.isBound(), "Iris platform leaked after close");
        return hashes;
    }

    private static void checkInspection(AuramEngine engine, int x, int z, String region, String profile) {
        require("auram v3".equals(engine.dimensionLabel()), "wrong loaded dimension");
        long before = engine.column(x, z);
        var sample = engine.inspect(x, z);
        require(sample != null && profile.equals(sample.profile()), "wrong surface profile: " + sample);
        require(region == null || region.equals(sample.region()), "wrong region: " + sample);
        require(sample.column() == before && engine.column(x, z) == before, "changed raw column");
        require(sample.equals(engine.inspect(x, z)), "inspection changed on repeat");
        require(!ChunkBakeCache.inSparseScope(), "inspection leaked sparse scope");
    }

    private static long checkChunk(AuramEngine engine, int cx, int cz, int height, boolean queryFirst) {
        var registry = IrisPlatforms.get().registries();
        long hash = 1;
        int low = Integer.MAX_VALUE;
        int high = Integer.MIN_VALUE;
        int[] before = sampleGrounds(engine, cx, cz);
        // Reverse-order restarts fill first, so a speculative mask cannot hide an order dependency.
        var mask = queryFirst ? engine.caveMask(cx, cz) : null;
        AuramEngine.Terrain terrain = engine.generate(cx, cz);
        if (!queryFirst) mask = engine.caveMask(cx, cz);
        require(IrisContext.get() == null && !ChunkBakeCache.inSparseScope(), "cave query leaked context");
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int index = x * 16 + z;
                require(terrain.block(x, -64, z).equals("minecraft:stone"), "Missing raw stone floor");
                require(terrain.block(x, height - 65, z).equals("minecraft:air"), "Missing sky");
                int ground = -64;
                int highestOpening = -65;
                for (int y = -64; y < height - 64; y++) {
                    var state = registry.decodeBlockState(terrain.block(x, y, z));
                    boolean opening = mask.contains(x, y, z);
                    if (opening) {
                        require(y >= -52 && y <= -16 && y < before[index], "unsealed or out-of-band cave");
                        highestOpening = y;
                    }
                    String expected = opening ? "minecraft:cave_air" : y <= before[index] ? "minecraft:stone"
                            : y <= 62 ? "minecraft:water[level=0]" : "minecraft:air";
                    if (!state.key().equals(expected)) {
                        throw new AssertionError("Raw column mismatch in chunk " + cx + "," + cz
                                + " at " + x + "," + y + "," + z + " expected " + expected + " got " + state.key());
                    }
                    if (state.isSolid()) {
                        ground = y;
                    }
                    require(terrain.biome(x, y, z).equals("minecraft:plains"), "Unexpected biome");
                    hash = 31 * hash + state.key().hashCode();
                }
                int blockX = (cx << 4) + x;
                int blockZ = (cz << 4) + z;
                if (highestOpening > -65) {
                    // Include neighbors across signed chunk edges. Their water starts one above the bed.
                    require(highestOpening <= engine.groundY(blockX - 1, blockZ)
                            && highestOpening <= engine.groundY(blockX + 1, blockZ)
                            && highestOpening <= engine.groundY(blockX, blockZ - 1)
                            && highestOpening <= engine.groundY(blockX, blockZ + 1), "cave exposed to water");
                }
                int after = engine.groundY(blockX, blockZ);
                require(before[index] == ground && after == ground, "groundY mismatch at " + blockX + "," + blockZ
                        + " height=" + height + " before=" + before[index] + " after=" + after + " occupied=" + ground);
                if (ground < 62) {
                    require(terrain.block(x, 62, z).equals("minecraft:water[level=0]"), "Missing sea surface");
                    require(terrain.block(x, 63, z).equals("minecraft:air"), "Water extends above the sea");
                }
                low = Math.min(low, ground);
                high = Math.max(high, ground);
            }
        }
        require(!ChunkBakeCache.inSparseScope(), "groundY leaked sparse scope after generation");
        require(low > -64, "Terrain reached the build floor");
        System.out.println("chunk=" + cx + "," + cz + " ground=" + low + ".." + high + " hash=" + hash
                + " scalar=parity");
        return hash;
    }

    private static int[] sampleGrounds(AuramEngine engine, int cx, int cz) {
        int[] values = new int[16 * 16];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                values[x * 16 + z] = engine.groundY((cx << 4) + x, (cz << 4) + z);
            }
        }
        require(!ChunkBakeCache.inSparseScope(), "groundY leaked sparse scope before generation");
        return values;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
