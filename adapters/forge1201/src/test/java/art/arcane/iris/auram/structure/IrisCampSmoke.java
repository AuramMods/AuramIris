package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.AuramIris;
import art.arcane.iris.auram.generator.AuramGenerators;
import art.arcane.iris.auram.generator.IrisBiomeSource;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.objects.IrisObjects;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraftforge.eventbus.api.IEventBus;

/** Exercise the shipped camp definition and the start guards after vanilla bootstrap. */
public final class IrisCampSmoke {
    private IrisCampSmoke() {}

    public static void run() throws Exception {
        // Standalone Forge lacks the ModLauncher event transformations. Link the actual
        // entry points and initialize the deferred objects without posting registry events.
        var lookup = MethodHandles.publicLookup();
        lookup.ensureInitialized(AuramIris.class);
        for (var owner : List.of(AuramGenerators.class, IrisBiomeSource.class, IrisObjects.class, IrisCamp.class)) {
            lookup.ensureInitialized(owner);
            lookup.findStatic(owner, "register", MethodType.methodType(void.class, IEventBus.class));
        }
        var id = ResourceLocation.tryParse("irisworldgen:plains_camp");
        require(IrisCamp.TYPE.getId().equals(id) && IrisCamp.TYPE.getKey().isFor(Registries.STRUCTURE_TYPE),
                "wrong camp structure type");
        require(IrisCamp.PIECE.getId().equals(id) && IrisCamp.PIECE.getKey().isFor(Registries.STRUCTURE_PIECE),
                "wrong camp piece type");

        var vanilla = VanillaRegistries.createLookup();
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup());
        var tag = biomes.getOrCreateTag(TagKey.create(Registries.BIOME,
                ResourceLocation.tryParse("irisworldgen:has_structure/plains_camp")));
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS)));
        var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        var data = campDefinition();
        require(data.get("type").getAsString().equals(IrisCamp.TYPE.getId().toString()), "unmatched camp type");
        var camp = IrisCamp.CODEC.parse(ops, data).getOrThrow(false, System.err::println);
        require(camp.biomes() == tag && camp.step() == GenerationStep.Decoration.SURFACE_STRUCTURES
                && camp.spawnOverrides().isEmpty() && camp.terrainAdaptation() == TerrainAdjustment.NONE,
                "unexpected camp structure settings");

        var marker = new JsonObject();
        marker.addProperty("dimension", "auram");
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var plains = vanilla.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        try (var legacy = codec.parse(ops, marker).getOrThrow(false, System.err::println)) {
            var normal = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains), legacy.generatorSettings());
            var random = RandomState.create(normal.generatorSettings().value(),
                    vanilla.lookupOrThrow(Registries.NOISE), 104729L);
            marker.addProperty("habitat_version", 1);
            try (var disabled = legacy.apply(normal);
                 var preset = codec.parse(ops, marker).getOrThrow(false, System.err::println);
                 var unbound = preset.apply(normal)) {
                require(!disabled.irisHabitatsEnabled() && unbound.irisHabitatsEnabled()
                        && unbound.dimensionLabel() == null, "wrong camp guard fixtures");
                for (var generator : List.of(normal, disabled, unbound)) {
                    // Let every biome pass. No template manager is needed for Iris assets.
                    var context = new Structure.GenerationContext(RegistryAccess.EMPTY, generator,
                            generator.getBiomeSource(), random, null, 104729L, new ChunkPos(13, 65),
                            LevelHeightAccessor.create(-64, 384), biome -> true);
                    require(camp.findGenerationPoint(context).isEmpty(), "unexpected start for " + generator);
                }
            }
        }
        System.out.println("PASS Iris camp deferred keys, settings codec, Normal, legacy and unbound start guards");
    }

    private static JsonObject campDefinition() throws Exception {
        try (var input = IrisCampSmoke.class.getResourceAsStream(
                "/data/irisworldgen/worldgen/structure/plains_camp.json");
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
