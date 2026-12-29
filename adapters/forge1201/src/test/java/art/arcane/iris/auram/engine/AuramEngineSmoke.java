package art.arcane.iris.auram.engine;

import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.history.PackFlushSmoke;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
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
            long first = generate(world, registries, height, cacheSize, false);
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
            long second = generate(world, registries, height, cacheSize, true);
            require(first == second, "Chunk changed on restart");
            require(original.equals(Files.readString(dimension)) && installedAt.equals(Files.getLastModifiedTime(dimension)),
                    "Reopened world replaced its pack");
            System.out.println("PASS height=" + height + " 3x3 repeat, incompatible pack rejected and preserved");
        } finally {
            try (var files = Files.walk(world)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static RegistryAccess vanillaRegistries() {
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

    private static long generate(Path world, RegistryAccess access, int height, int cacheSize, boolean worker) throws Exception {
        long hash = 1;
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
            for (int cx = -1; cx <= 1; cx++) {
                for (int cz = -1; cz <= 1; cz++) {
                    int x = cx;
                    int z = cz;
                    long chunk = worker ? pool.submit(() -> checkChunk(engine, x, z, height)).get()
                            : checkChunk(engine, x, z, height);
                    hash = 31 * hash + chunk;
                }
            }
        }
        require(!IrisPlatforms.isBound(), "Iris platform leaked after close");
        return hash;
    }

    private static long checkChunk(AuramEngine engine, int cx, int cz, int height) {
        var registry = IrisPlatforms.get().registries();
        long hash = 1;
        int low = Integer.MAX_VALUE;
        int high = Integer.MIN_VALUE;
        AuramEngine.Terrain terrain = engine.generate(cx, cz);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                require(terrain.block(x, -64, z).equals("minecraft:bedrock"), "Missing bedrock");
                require(terrain.block(x, height - 65, z).equals("minecraft:air"), "Missing sky");
                int ground = -64;
                for (int y = -64; y < height - 64; y++) {
                    var state = registry.decodeBlockState(terrain.block(x, y, z));
                    if (state.isSolid()) {
                        ground = y;
                    }
                    require(terrain.biome(x, y, z).equals("minecraft:plains"), "Unexpected biome");
                    hash = 31 * hash + state.key().hashCode();
                }
                if (ground < 62) {
                    require(terrain.block(x, 62, z).equals("minecraft:water[level=0]"), "Missing sea surface");
                    require(terrain.block(x, 63, z).equals("minecraft:air"), "Water extends above the sea");
                }
                low = Math.min(low, ground);
                high = Math.max(high, ground);
            }
        }
        require(low > -64 && high > low, "Missing land or relief");
        System.out.println("chunk=" + cx + "," + cz + " ground=" + low + ".." + high + " hash=" + hash);
        return hash;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
