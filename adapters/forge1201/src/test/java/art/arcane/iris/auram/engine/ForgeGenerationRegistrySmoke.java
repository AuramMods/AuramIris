package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.history.GenerationRegistryContractFactory;
import art.arcane.volmlib.nativelib.terrain.NativeGenerationRegistry.Definition;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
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
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.structures.DesertPyramidStructure;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static art.arcane.iris.world.history.GenerationRegistryContractFactory.BIOME_REGISTRY;
import static art.arcane.iris.world.history.GenerationRegistryContractFactory.DIMENSION_TYPE_REGISTRY;

/** Real frozen 1.20.1 registries with a synthetic mod key and a core-addressed custom biome. */
public final class ForgeGenerationRegistrySmoke {
    private static final String CUSTOM_JSON = """
            {"has_precipitation":true,"temperature":0.5,"downfall":0.4,
             "effects":{"fog_color":12638433,"sky_color":7973089,"water_color":4159204,"water_fog_color":329011},
             "carvers":{},"features":[],"spawners":{},"spawn_costs":{}}
            """;

    private ForgeGenerationRegistrySmoke() {}

    public static void main(String[] args) throws IOException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        run();
    }

    public static void run() throws IOException {
        var pack = Files.createTempDirectory("iris-registry-");
        try {
            var data = IrisData.openDatapackCompiler(pack.toFile());
            try {
                verify(data);
            } finally {
                data.close();
            }
        } finally {
            try (var files = Files.walk(pack)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void verify(IrisData data) {
        var dimension = new IrisDimension();
        dimension.setLoadKey("overworld");
        var custom = new IrisBiomeCustom().setId("mist").setTemperature(0.5);
        String physical = GenerationRegistryContractFactory.customBiomeResourceKey("overworld", custom, data.getContentGate());
        require(physical.matches("iris:biomes/[a-f0-9]{64}"), "unexpected core biome ID");

        var vanilla = VanillaRegistries.createLookup();
        var source = vanilla.lookupOrThrow(Registries.BIOME);
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var plains = biomes.register(Biomes.PLAINS, source.getOrThrow(Biomes.PLAINS).value(), Lifecycle.stable());
        var modded = biomes.register(ResourceKey.create(Registries.BIOME, ResourceLocation.tryParse("example:plains")),
                source.getOrThrow(Biomes.FOREST).value(), Lifecycle.stable());
        var nether = biomes.register(Biomes.NETHER_WASTES, source.getOrThrow(Biomes.NETHER_WASTES).value(), Lifecycle.stable());
        var mist = biomes.register(ResourceKey.create(Registries.BIOME, ResourceLocation.tryParse(physical)),
                Biome.DIRECT_CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, vanilla), JsonParser.parseString(CUSTOM_JSON))
                        .getOrThrow(false, error -> { throw new AssertionError(error); }), Lifecycle.stable());
        biomes.freeze();

        var selector = TagKey.create(Registries.BIOME, ResourceLocation.tryParse("example:has_pyramid"));
        biomes.bindTags(Map.of(selector, List.of(modded)));
        var structures = new MappedRegistry<Structure>(Registries.STRUCTURE, Lifecycle.stable());
        var pyramid = structures.register(ResourceKey.create(Registries.STRUCTURE, ResourceLocation.tryParse("example:pyramid")),
                new DesertPyramidStructure(new Structure.StructureSettings(biomes.getTag(selector).orElseThrow(),
                        Map.of(), GenerationStep.Decoration.SURFACE_STRUCTURES, TerrainAdjustment.NONE)), Lifecycle.stable());
        var dimensions = new MappedRegistry<DimensionType>(Registries.DIMENSION_TYPE, Lifecycle.stable());
        var overworld = vanilla.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD);
        dimensions.register(overworld.key(), overworld.value(), Lifecycle.stable());
        var entries = new ArrayList<Registry<?>>();
        BuiltInRegistries.REGISTRY.forEach(entries::add);
        entries.add(biomes);
        entries.add(structures.freeze());
        entries.add(dimensions.freeze());
        entries.add(new MappedRegistry<>(Registries.PLACED_FEATURE, Lifecycle.stable()).freeze());
        entries.add(new MappedRegistry<>(Registries.CONFIGURED_CARVER, Lifecycle.stable()).freeze());
        var access = new RegistryAccess.ImmutableRegistryAccess(entries).freeze();
        var terrain = new ForgeTerrainRegistries(access);
        var registry = terrain.generationRegistry();
        require(registry.requireBiome("minecraft:plains") == plains, "vanilla holder replaced");
        require(registry.requireBiome("example:plains") == modded, "mod holder replaced");
        require(registry.requireCustomBiome(data, dimension, custom) == mist, "custom holder replaced");
        require(terrain.biome("minecraft:plains").nativeHandle() == plains.value(), "wrong vanilla value");
        require(terrain.biome("example:plains").nativeHandle() == modded.value(), "wrong mod value");
        require(terrain.biome(physical).nativeHandle() == mist.value(), "wrong custom value");
        require(terrain.biomeIdFor(physical) == biomes.getId(mist.value()), "wrong session ID");
        require(terrain.biome("iris:overworld/mist") == null, "logical name used as physical ID");
        var changed = new IrisBiomeCustom().setId("mist").setTemperature(0.6);
        String missing = data.customBiomeResourceKey(dimension, changed);
        require(!missing.equals(physical) && terrain.biome(missing) == null, "stale or substituted edited biome");
        expect(IllegalStateException.class, () -> registry.requireCustomBiome(data, dimension, changed));
        expect(IllegalArgumentException.class, () -> terrain.biomeIdFor(missing));
        expect(IllegalArgumentException.class, () -> registry.requireBiome("invalid key"));
        checkDefinitions(registry, physical, missing);
        require(biomes.size() == 4, "lookup modified registry");

        Set<Holder<Biome>> possible = Set.of(plains, modded, mist);
        require(ForgeTerrainRegistries.possibleKeys(possible).equals(List.of("example:plains", physical, "minecraft:plains")),
                "possible biomes leaked a different dimension");
        var set = Holder.direct(new StructureSet(pyramid, new RandomSpreadStructurePlacement(32, 8, RandomSpreadType.LINEAR, 123)));
        require(ForgeTerrainRegistries.reachableKeys(possible, List.of(set, set)).equals(List.of("example:pyramid")),
                "expected one reachable mod structure");
        require(ForgeTerrainRegistries.reachableKeys(possible, List.of()).isEmpty(), "ignored candidate set filter");
        require(terrain.structureBiomeKeys("example:pyramid").equals(List.of("example:plains")), "wrong structure selector");
        biomes.bindTags(Map.of(selector, List.of(nether)));
        require(ForgeTerrainRegistries.reachableKeys(possible, List.of(set)).isEmpty(), "stale structure selector");
        require(terrain.possibleBiomeKeys(null).isEmpty() && terrain.reachableStructureKeys(null).isEmpty(),
                "invented candidates for detached engine");
        terrain.clear();
        expect(IllegalStateException.class, () -> terrain.biome(physical));
        expect(IllegalStateException.class, () -> registry.requireBiome("example:plains"));
    }

    private static void checkDefinitions(ForgeGenerationRegistry registry, String physical, String missing) {
        require(Definition.resourceIdentity(BIOME_REGISTRY, "example:plains")
                .equals(registry.definition(BIOME_REGISTRY, "example:plains")), "native definition lost mod namespace");
        require(registry.definition(BIOME_REGISTRY, missing) == null, "invented missing biome identity");
        require(registry.definition("minecraft:block", "example:missing") == null, "default air used for missing block");
        var actual = registry.generatedDefinition(BIOME_REGISTRY, physical);
        require(actual.equals(registry.canonicalDefinition(BIOME_REGISTRY, physical, CUSTOM_JSON)), "biome codec mismatch");
        expect(IllegalStateException.class, () -> registry.generatedDefinition(BIOME_REGISTRY, missing));
        expect(IllegalArgumentException.class, () -> registry.canonicalDefinition(BIOME_REGISTRY, physical, "{}"));
        require(registry.supportsBorrowedDimensionTypes(), "borrowed types unavailable");
        require(registry.dimensionTypeResourceKey("a", "b", "minecraft:overworld")
                .equals("irisworldgen:packs/61/dimensions/62/dimension_type"), "incorrect dimension ID");
        var type = registry.generatedDefinition(DIMENSION_TYPE_REGISTRY, "minecraft:overworld");
        require(type.equals(registry.canonicalDefinition(DIMENSION_TYPE_REGISTRY, "minecraft:overworld", type.value())),
                "dimension codec mismatch");
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            if (expected.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
