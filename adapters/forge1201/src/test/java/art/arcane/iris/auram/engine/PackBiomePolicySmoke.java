package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.PackBiomePolicy.Host;
import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.hydrology.raster.WaterRole;
import art.arcane.iris.generation.runtime.EngineTarget;
import art.arcane.iris.generation.runtime.GenerationSessionException;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.terrain.InferredType;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.IrisWorld;
import art.arcane.iris.world.history.GenerationRegistryContractFactory;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/** Standalone, with the engineSmoke17 classpath. No chunk is generated. */
public final class PackBiomePolicySmoke {
    private static final long SEED = 104729L;
    private static final String MODDED = "example:plains";

    private PackBiomePolicySmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkQuarts();
        String physical = GenerationRegistryContractFactory.customBiomeResourceKey(
                "orchard", new IrisBiomeCustom().setId("mist"));
        var access = registries(physical);
        Path world = Files.createTempDirectory("iris-quart-policy-");
        try (var platform = ForgePlatform.bind(world.resolve("iris"), access, Thread.currentThread())) {
            var registry = ((ForgeTerrainRegistries) platform.registries()).generationRegistry();
            var root = platform.packsFolder().toPath().resolve("orchard");
            writePack(root);
            IrisEngine engine = open(root, world);
            var worker = Executors.newSingleThreadExecutor();
            try {
                worker.submit(() -> {
                    verify(engine, registry, physical);
                    return null;
                }).get();
            } finally {
                worker.shutdownNow();
                engine.close();
            }
            var modded = registry.requireBiome(MODDED);
            reject(() -> PackBiomePolicy.sample(engine, 0, 0, 0, modded, registry::requireBiome), "unavailable");
            reject(() -> PackBiomePolicy.authoredKey(engine, 0, 0, 0), "unavailable");
        } finally {
            AtomicDirectoryPublisher.deleteTree(world);
        }
        require(!IrisPlatforms.isBound(), "leaked test platform");
        System.out.println("PASS PackBiomePolicySmoke");
    }

    private static IrisEngine open(Path root, Path world) {
        IrisData data = IrisData.openRuntime(root.toFile());
        try {
            var dimension = data.getDimensionLoader().load("orchard");
            var target = IrisWorld.builder().platformIdentity("minecraft:overworld").name("minecraft_overworld")
                    .worldFolder(world.toFile()).seed(SEED).minHeight(-64).maxHeight(320).build();
            return new IrisEngine(new EngineTarget(target, dimension, data), IrisEngine.InitializationMode.RUNTIME);
        } catch (RuntimeException | Error failure) {
            data.close();
            throw failure;
        }
    }

    private static void checkQuarts() {
        require(PackBiomePolicy.resolutionSeed(SEED, -68, -8, 8) == 23996753744009L, "wrong signed seed");
        // Independent signed-grid counts from quartmix/proof/field.py.
        checkField(0, 31278);
        checkField(SEED, 30924);
        checkField(-7331, 28390);
        checkField(81985529216486895L, 30025);
    }

    private static void checkField(long seed, int expected) {
        int reserved = 0;
        for (int z = -2048; z < 2048; z += 12) for (int x = -2048; x < 2048; x += 12) {
            if (PackBiomePolicy.refuge(seed, x, z)) reserved++;
        }
        require(reserved == expected, "unexpected refuge count " + reserved + " for " + seed);

        // Adjacent quarts must correlate and changes must not concentrate on the old quadrant edges.
        int flips = 0, aligned = 0, turns = 0;
        boolean[] above = new boolean[384];
        for (int z = -192; z < 192; z++) {
            boolean left = false;
            for (int x = -192; x < 192; x++) {
                boolean keep = PackBiomePolicy.refuge(seed, x, z);
                boolean horizontal = x > -192 && keep != left;
                boolean vertical = z > -192 && keep != above[x + 192];
                if (horizontal) {
                    flips++;
                    if ((x & 15) == 0) aligned++;
                }
                if (vertical) {
                    flips++;
                    if ((z & 15) == 0) aligned++;
                }
                if (horizontal && vertical) turns++;
                left = keep;
                above[x + 192] = keep;
            }
        }
        require(flips < 0.03 * 294144 && aligned < 0.15 * flips && turns > 0, "fragmented or aligned field " + seed);
    }

    private static void checkRoles(ForgeGenerationRegistry registry, String physical) {
        var ocean = PackBiomePolicy.surface(physical, InferredType.SEA, WaterRole.MOUTH);
        var shore = PackBiomePolicy.surface(physical, InferredType.SHORE, WaterRole.SHORE);
        var grove = PackBiomePolicy.surface(physical, InferredType.LAND, WaterRole.NONE);
        for (String key : List.of("ocean", "deep_lukewarm_ocean", "frozen_ocean", "river", "frozen_river")) {
            Host host = PackBiomePolicy.host(registry.requireBiome("minecraft:" + key).key());
            require(host == Host.WATER && ocean.matches(host) && !grove.matches(host)
                    && !shore.matches(host), "water role mismatch " + key);
        }
        for (String key : List.of("beach", "snowy_beach", "stony_shore")) {
            Host host = PackBiomePolicy.host(registry.requireBiome("minecraft:" + key).key());
            require(host == Host.SHORE && shore.matches(host) && !grove.matches(host)
                    && !ocean.matches(host), "shore role mismatch " + key);
        }
        require(shore.matches(Host.LAND) && ocean.matches(Host.LAND), "Iris coast cannot cross a dry native host");
        require(!ocean.matches(Host.PROTECTED), "ocean overwrote protected winner");
        for (WaterRole water : WaterRole.values()) {
            require(PackBiomePolicy.surface(physical, InferredType.LAND, water).matches(Host.LAND) != water.wet(),
                    "wrong inland water routing " + water);
        }
        require(!PackBiomePolicy.surface("minecraft:plains", InferredType.SEA, WaterRole.NONE).matches(Host.WATER),
                "literal plains supplied for ocean");
        require(PackBiomePolicy.surface("minecraft:river", InferredType.LAND, WaterRole.CHANNEL).matches(Host.WATER),
                "literal river rejected");
    }

    private static void verify(IrisEngine engine, ForgeGenerationRegistry registry, String physical)
            throws GenerationSessionException {
        checkRoles(registry, physical);
        int x = -17, z = 2; // block (-68, 8), outside the refuge on this seed
        require(!PackBiomePolicy.refuge(SEED, x, z) && PackBiomePolicy.refuge(SEED, -1, -1), "fixture mask");
        var plains = registry.requireBiome("minecraft:plains");
        var mist = registry.requireBiome(physical);
        var cave = registry.requireBiome("minecraft:dripstone_caves");
        for (String key : List.of(MODDED, "minecraft:deep_dark", "minecraft:lush_caves",
                "minecraft:dripstone_caves", "minecraft:the_void", "minecraft:the_end", "minecraft:nether_wastes")) {
            var winner = registry.requireBiome(key);
            for (int y : new int[]{-16, 16}) {
                require(PackBiomePolicy.sample(engine, x, y, z, winner, PackBiomePolicySmoke::unexpected) == winner,
                        "native winner changed " + key);
            }
        }
        for (String key : List.of("plains", "badlands", "mushroom_fields", "cherry_grove", "swamp",
                "old_growth_pine_taiga", "jagged_peaks", "windswept_gravelly_hills")) {
            var winner = registry.requireBiome("minecraft:" + key);
            require(PackBiomePolicy.sample(engine, x, 16, z, winner, registry::requireBiome) == mist,
                    "eligible land excluded " + key);
            require(PackBiomePolicy.sample(engine, -1, 16, -1, winner, PackBiomePolicySmoke::unexpected) == winner,
                    "reserved host changed " + key);
        }
        for (String key : List.of("river", "deep_ocean", "beach")) {
            var winner = registry.requireBiome("minecraft:" + key);
            require(PackBiomePolicy.sample(engine, x, 16, z, winner, PackBiomePolicySmoke::unexpected) == winner,
                    "dry grove over native water or shore " + key);
        }
        require(PackBiomePolicy.sample(engine, x, 16, z, plains, registry::requireBiome) == mist,
                "expected registered custom surface");
        require(PackBiomePolicy.authoredKey(engine, -1, 16, -1).equals(physical), "reservation leaked into raw key");
        // With minimum -64, world -8 is the last eligible cave quart. World -4 is surface policy.
        require(PackBiomePolicy.sample(engine, x, -2, z, plains, registry::requireBiome) == cave,
                "expected underground ground scatter at world -8");
        require(PackBiomePolicy.sample(engine, x, -1, z, plains, registry::requireBiome) == mist,
                "expected surface above cave switch");
        require(PackBiomePolicy.sample(engine, x, -16, z, plains, registry::requireBiome) == cave,
                "wrong bottom quart");
        reject(() -> PackBiomePolicy.sample(engine, x, 16, z, plains, key -> null), physical);
        reject(() -> PackBiomePolicy.sample(engine, x, 16, z, plains, key -> plains), physical);
        try (var lease = engine.acquireGenerationLease("quart_smoke");
             var scope = IrisContext.open(engine, lease.sessionId(), null)) {
            IrisContext enclosing = IrisContext.require();
            ChunkBakeCache.enterSparse();
            try {
                require(PackBiomePolicy.authoredKey(engine, x, 16, z).equals(physical), "wrong nested answer");
                require(IrisContext.get() == enclosing && ChunkBakeCache.inSparseScope(), "lost caller context");
            } finally {
                ChunkBakeCache.exitSparse();
            }
        }
        require(IrisContext.get() == null && !ChunkBakeCache.inSparseScope(), "leaked sample context");
        require(!engine.hasFailed(), "sampling failed the engine");
    }

    private static Holder<Biome> unexpected(String key) {
        throw new AssertionError("protected host looked up " + key);
    }

    private static void reject(Runnable action, String expected) {
        try {
            action.run();
            throw new AssertionError("expected rejection containing " + expected);
        } catch (IllegalStateException error) {
            require(error.getMessage().contains(expected), error.toString());
        }
    }

    private static RegistryAccess registries(String physical) {
        var vanilla = AuramEngineSmoke.vanillaRegistries();
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        vanilla.registryOrThrow(Registries.BIOME).holders()
                .forEach(holder -> biomes.register(holder.key(), holder.value(), Lifecycle.stable()));
        for (String key : List.of(physical, MODDED)) {
            var json = JsonParser.parseString("""
                    {"has_precipitation":true,"temperature":0.8,"downfall":0.4,"carvers":{},"features":[],
                     "effects":{"fog_color":12638433,"sky_color":7973089,"water_color":4159204,"water_fog_color":329011},
                     "spawners":{},"spawn_costs":{}}
                    """);
            var biome = Biome.DIRECT_CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, vanilla), json)
                    .getOrThrow(false, error -> { throw new AssertionError(error); });
            biomes.register(ResourceKey.create(Registries.BIOME, ResourceLocation.tryParse(key)), biome, Lifecycle.stable());
        }
        var entries = new ArrayList<Registry<?>>();
        vanilla.registries().filter(entry -> !entry.key().equals(Registries.BIOME))
                .forEach(entry -> entries.add(entry.value()));
        entries.add(biomes);
        return new RegistryAccess.ImmutableRegistryAccess(entries).freeze();
    }

    private static void writePack(Path root) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve("dimensions")).resolve("orchard.json"), """
                {
                  "name":"Orchard","version":4,"mode":{"type":"OVERWORLD"},"environment":"NORMAL",
                  "dimensionHeight":{"min":-64,"max":320},"logicalHeight":320,"fluidHeight":50,
                  "regions":["valley"],"carvingEnabled":false,"decorate":false,"postProcessing":false,
                  "importedFeatures":{"enabled":false,"mods":false},
                  "rockPalette":{"palette":[{"block":"minecraft:stone"}]},
                  "fluidPalette":{"palette":[{"block":"minecraft:water"}]}
                }
                """);
        Files.writeString(Files.createDirectories(root.resolve("regions")).resolve("valley.json"), """
                {"name":"Valley","landBiomes":["grove"],"shoreBiomes":["grove"],
                 "seaBiomes":["grove"],"caveBiomes":["cavern"]}
                """);
        Files.writeString(Files.createDirectories(root.resolve("generators")).resolve("flat.json"), """
                {"seed":310,"interpolator":{"function":"NONE","horizontalScale":1},
                 "composite":[{"seed":310,"style":{"style":"FLAT"}}]}
                """);
        var biomes = Files.createDirectories(root.resolve("biomes"));
        Files.writeString(biomes.resolve("grove.json"), """
                {"name":"Grove","derivative":"minecraft:forest","vanillaDerivative":"minecraft:forest",
                 "customDerivitives":[{"id":"mist"}],
                 "layers":[{"minHeight":2,"maxHeight":2,"palette":[{"block":"minecraft:granite"}]}],
                 "generators":[{"generator":"flat","min":32,"max":32}]}
                """);
        Files.writeString(biomes.resolve("cavern.json"), """
                {"name":"Cavern","derivative":"minecraft:forest","biomeScatter":["minecraft:dripstone_caves"],
                 "biomeSkyScatter":["minecraft:taiga"],"caveMinDepthBelowSurface":0,
                 "layers":[{"minHeight":2,"maxHeight":2,"palette":[{"block":"minecraft:stone"}]}],
                 "generators":[{"generator":"flat","min":32,"max":32}]}
                """);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
