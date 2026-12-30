package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.generator.IrisBiomeSource;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.objects.Habitat;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraftforge.common.world.ModifiableStructureInfo.StructureInfo;
import net.minecraftforge.common.world.StructureModifier.Phase;

/** Exercise the actual ADD rule after vanilla bootstrap, before any ServerLevel or terrain binding. */
public final class HabitatStructureModifierSmoke {
    private HabitatStructureModifierSmoke() {}

    public static void run() throws Exception {
        var rule = readRule();
        var vanilla = VanillaRegistries.createLookup();
        var lookup = vanilla.lookupOrThrow(Registries.BIOME);
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var host = biomes.register(Biomes.PLAINS, lookup.getOrThrow(Biomes.PLAINS).value(), Lifecycle.stable());
        var other = biomes.register(Biomes.FOREST, lookup.getOrThrow(Biomes.FOREST).value(), Lifecycle.stable());
        var child = biomes.register(Habitat.TEMPERATE_PLAINS.biome(), lookup.getOrThrow(Biomes.DESERT).value(),
                Lifecycle.stable());
        IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup());
        var ops = RegistryOps.create(JsonOps.INSTANCE, HolderLookup.Provider.create(Stream.of(biomes.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS))));
        var type = vanilla.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD);
        var original = HolderSet.direct(host);
        var current = HolderSet.direct(other, host);
        var gateway = fixture(original, true);
        // Exercise a populated native selector. Named and compound sets must both stay dynamic.
        var selector = TagKey.create(Registries.BIOME, ResourceLocation.tryParse("example:plains_and_forest"));
        biomes.bindTags(Map.of(selector, List.of(other, host)));
        var named = biomes.getTag(selector).orElseThrow();
        require(named.contains(host) && !named.contains(child), "invalid dynamic selector fixture");
        var marker = new JsonObject();
        marker.addProperty("dimension", "auram");
        for (int version = 0; version <= 2; version++) {
            marker.addProperty("habitat_version", version);
            try (var preset = IrisChunkGenerator.IRIS_CODEC.parse(ops, marker).result().orElseThrow()) {
                var normal = new NoiseBasedChunkGenerator(new FixedBiomeSource(host), preset.generatorSettings());
                try (var baked = preset.apply(normal)) {
                    for (var generator : List.of(normal, preset, baked)) {
                        var stems = new MappedRegistry<LevelStem>(Registries.LEVEL_STEM, Lifecycle.stable());
                        stems.register(LevelStem.OVERWORLD, new LevelStem(type, generator), Lifecycle.stable());
                        stems.freeze();
                        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(stems, biomes));
                        var result = apply(rule, access, gateway, current, Phase.ADD);
                        if (generator != baked || version != 2) {
                            require(result == current, "changed Normal, preset, disabled or v1");
                            continue;
                        }
                        require(result.stream().toList().equals(List.of(other, host, child)), "wrong v2 append");
                        require(apply(rule, access, gateway, result, Phase.ADD) == result, "duplicate grant");
                        for (Phase phase : Phase.values()) {
                            if (phase != Phase.ADD) {
                                require(apply(rule, access, gateway, current, phase) == current, "grant during " + phase);
                            }
                        }
                        var removed = HolderSet.direct(other);
                        require(apply(rule, access, gateway, removed, Phase.ADD) == removed, "lost host removal");
                        require(apply(rule, access, fixture(original, false), current, Phase.ADD) == current,
                                "ignored tag opt-out");
                        require(apply(rule, access, fixture(removed, true), current, Phase.ADD) == current,
                                "ignored original host exclusion");
                        require(apply(rule, access, fixture(result, true), current, Phase.ADD) == current,
                                "restored a removed child");
                        require(apply(rule, access, gateway, named, Phase.ADD) == named, "flattened current selector");
                        require(apply(rule, access, fixture(named, true), current, Phase.ADD) == current,
                                "flattened original selector");
                        var foreign = fixture(original, true, "example:ambushed_gateway");
                        require(apply(rule, access, foreign, current, Phase.ADD) == current, "widened policy via tag");
                    }
                }
            }
        }
        System.out.println("PASS Iris fixed structure membership, bake versions, order, opt-outs and overrides");
    }

    private static HabitatStructureModifier readRule() throws Exception {
        String path = "/data/irisworldgen/forge/structure_modifier/inherit/temperate_plains.json";
        try (var input = HabitatStructureModifierSmoke.class.getResourceAsStream(path);
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            var json = JsonParser.parseReader(reader).getAsJsonObject();
            require("irisworldgen:habitat_structures".equals(json.get("type").getAsString()), "wrong serializer");
            var codec = HabitatStructureModifier.CODEC;
            var rule = codec.parse(JsonOps.INSTANCE, json).result().orElseThrow();
            json.addProperty("habitat", "irisworldgen:calcite_peaks");
            require(rule.codec() == codec && codec.parse(JsonOps.INSTANCE, json).error().isPresent(), "open rule");
            return rule;
        }
    }

    private static Holder<Structure> fixture(HolderSet<Biome> original, boolean enabled) {
        return fixture(original, enabled, "astral_dimension:ambushed_gateway");
    }

    private static Holder<Structure> fixture(HolderSet<Biome> original, boolean enabled, String id) {
        var registry = new MappedRegistry<Structure>(Registries.STRUCTURE, Lifecycle.stable());
        var key = ResourceKey.create(Registries.STRUCTURE, ResourceLocation.tryParse(id));
        // Only the settings and registry key participate. No external structure mod is needed.
        var structure = new IrisCamp(new Structure.StructureSettings(original, Map.of(),
                GenerationStep.Decoration.SURFACE_STRUCTURES, TerrainAdjustment.NONE));
        var holder = registry.register(key, structure, Lifecycle.stable());
        registry.freeze();
        var tag = TagKey.create(Registries.STRUCTURE, ResourceLocation.tryParse("irisworldgen:inherit/temperate_plains"));
        registry.bindTags(Map.of(tag, enabled ? List.of(holder) : List.of()));
        return holder;
    }

    private static HolderSet<Biome> apply(HabitatStructureModifier rule, RegistryAccess access, Holder<Structure> holder,
                                          HolderSet<Biome> current, Phase phase) {
        // Vanilla has no Forge settings redirect. This untouched fixture still holds the original selector.
        var value = holder.value();
        var original = new Structure.StructureSettings(value.biomes(), value.spawnOverrides(), value.step(),
                value.terrainAdaptation());
        var builder = StructureInfo.Builder.copyOf(new StructureInfo(original));
        builder.getStructureSettings().setBiomes(current);
        rule.modify(access, holder, phase, builder, Structure::biomes);
        return builder.build().structureSettings().biomes();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
