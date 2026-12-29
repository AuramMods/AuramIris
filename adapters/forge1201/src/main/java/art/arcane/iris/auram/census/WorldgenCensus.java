package art.arcane.iris.auram.census;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.PackResources;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** One read-only snapshot per server start, after Forge applies worldgen modifiers. */
public final class WorldgenCensus {
    private final JsonObject errors = new JsonObject();

    private WorldgenCensus() {}

    public static void register() {
        if (Boolean.getBoolean("auramiris.census")) {
            MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, WorldgenCensus::started);
        }
    }

    private static void started(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        try {
            Path file = server.getWorldPath(LevelResource.ROOT).resolve("auramiris/diagnostics/worldgen-census.json");
            JsonObject report = new WorldgenCensus().snapshot(server);
            write(file, report);
            var counts = report.getAsJsonObject("counts");
            LogUtils.getLogger().info("AuramIris worldgen census written to {} ({} dimensions, {} mods, {} errors)",
                    file, counts.get("dimensions"), counts.get("mods"), counts.get("errors"));
        } catch (IOException | RuntimeException e) {
            LogUtils.getLogger().error("AuramIris worldgen census failed; any previous snapshot is stale", e);
        }
    }

    private static void write(Path file, JsonObject report) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "worldgen-census-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                new Gson().toJson(report, writer);
                writer.newLine();
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private JsonObject snapshot(MinecraftServer server) {
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        JsonObject counts = new JsonObject();
        root.add("counts", counts);

        JsonObject mods = new JsonObject();
        ModList.get().getMods().stream().sorted(Comparator.comparing(mod -> mod.getModId()))
                .forEach(mod -> mods.addProperty(mod.getModId(), mod.getVersion().toString()));
        root.add("mods", mods);
        counts.addProperty("mods", mods.size());
        root.add("selectedPacks", strings(server.getPackRepository().getSelectedIds().stream()));
        JsonArray packs = strings(server.getResourceManager().listPacks().map(PackResources::packId));
        root.add("packs", packs);
        counts.addProperty("packs", packs.size());

        RegistryAccess access = server.registryAccess();
        JsonObject registryCounts = new JsonObject();
        counts.add("registries", registryCounts);
        root.add("registries", registries(access, registryCounts));

        var biomes = access.registryOrThrow(Registries.BIOME);
        JsonObject tags = new JsonObject();
        biomes.getTags().sorted(Comparator.comparing(pair -> pair.getFirst().location().toString()))
                .forEach(pair -> tags.add(pair.getFirst().location().toString(),
                        strings(pair.getSecond().stream().map(WorldgenCensus::id).sorted())));
        root.add("biomeTags", tags);
        counts.addProperty("biomeTags", tags.size());
        root.add("biomes", entries(biomes, WorldgenCensus::biome));
        root.add("placedFeatures", entries(access.registryOrThrow(Registries.PLACED_FEATURE), WorldgenCensus::placed));
        root.add("structures", entries(access.registryOrThrow(Registries.STRUCTURE), WorldgenCensus::structure));
        root.add("structureSets", entries(access.registryOrThrow(Registries.STRUCTURE_SET), WorldgenCensus::structureSet));
        root.add("templatePools", entries(access.registryOrThrow(Registries.TEMPLATE_POOL), WorldgenCensus::pool));

        JsonObject dimensions = new JsonObject();
        var levels = new TreeMap<String, ServerLevel>();
        server.getAllLevels().forEach(level -> levels.put(level.dimension().location().toString(), level));
        levels.forEach((key, level) -> dimensions.add(key, describe("dimension/" + key, () -> dimension(level))));
        root.add("dimensions", dimensions);
        counts.addProperty("dimensions", dimensions.size());
        root.add("errors", errors);
        counts.addProperty("errors", errors.size());
        return root;
    }

    private static JsonObject registries(RegistryAccess access, JsonObject counts) {
        JsonObject result = new JsonObject();
        access.registries().sorted(Comparator.comparing(entry -> entry.key().location().toString())).forEach(entry -> {
            ResourceLocation key = entry.key().location();
            boolean modifier = entry.key().equals(ForgeRegistries.Keys.BIOME_MODIFIERS)
                    || entry.key().equals(ForgeRegistries.Keys.STRUCTURE_MODIFIERS);
            if (modifier || key.getPath().startsWith("worldgen/") || key.getPath().equals("worldgen_modifier")
                    || entry.key().equals(Registries.DIMENSION_TYPE) || entry.key().equals(Registries.LEVEL_STEM)) {
                // Forge applies modifiers in holder order. Other registry inventories are sets of keys.
                JsonArray ids = modifier ? strings(entry.value().holders().map(WorldgenCensus::id))
                        : strings(entry.value().keySet().stream().map(ResourceLocation::toString).sorted());
                result.add(key.toString(), ids);
                counts.addProperty(key.toString(), ids.size());
            }
        });
        return result;
    }

    private <T> JsonObject entries(Registry<T> registry, Function<T, JsonObject> describeEntry) {
        JsonObject result = new JsonObject();
        registry.holders().sorted(Comparator.comparing(WorldgenCensus::id))
                .forEach(holder -> {
                    String name = id(holder);
                    result.add(name, describe(registry.key().location() + "/" + name,
                            () -> describeEntry.apply(holder.value())));
                });
        return result;
    }

    // Keep the other entries if a third-party implementation cannot expose its metadata.
    private JsonObject describe(String name, Supplier<JsonObject> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            if (errors.size() == 0) LogUtils.getLogger().warn("AuramIris incomplete census, first failure at {}", name, e);
            errors.addProperty(name, e.getClass().getName());
            return null;
        }
    }

    private static JsonObject dimension(ServerLevel level) {
        var chunks = level.getChunkSource();
        var generator = chunks.getGenerator();
        var source = generator.getBiomeSource();
        JsonObject result = new JsonObject();
        result.addProperty("dimensionType", level.dimensionTypeId().location().toString());
        result.addProperty("seed", level.getSeed());
        result.addProperty("minY", level.getMinBuildHeight());
        result.addProperty("maxYExclusive", level.getMaxBuildHeight());
        result.addProperty("height", level.getHeight());
        result.addProperty("logicalHeight", level.dimensionType().logicalHeight());
        result.addProperty("generatorClass", generator.getClass().getName());
        result.addProperty("generator", generator.getTypeNameForDataFixer()
                .map(key -> key.location().toString()).orElse("@unregistered"));
        result.addProperty("generatorMinY", generator.getMinY());
        result.addProperty("generatorDepth", generator.getGenDepth());
        result.addProperty("seaLevel", generator.getSeaLevel());
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            result.addProperty("noiseSettings", id(noise.generatorSettings()));
        }
        result.addProperty("biomeSourceClass", source.getClass().getName());
        var possible = source.possibleBiomes();
        result.add("possibleBiomes", strings(possible.stream().map(WorldgenCensus::id).sorted()));
        result.addProperty("possibleBiomeCount", possible.size());

        // Use the existing candidate list. Querying placements or ring positions can start generation work.
        var sets = chunks.getGeneratorState().possibleStructureSets();
        result.addProperty("generateStructures", level.structureManager().shouldGenerateStructures());
        result.add("possibleStructureSets", strings(sets.stream().map(WorldgenCensus::id)));
        result.addProperty("possibleStructureSetCount", sets.size());
        var eligible = new TreeSet<String>();
        for (var set : sets) {
            for (var entry : set.value().structures()) {
                if (entry.structure().value().biomes().stream().anyMatch(possible::contains)) {
                    eligible.add(id(entry.structure()));
                }
            }
        }
        result.add("biomeEligibleStructures", strings(eligible.stream()));
        result.addProperty("biomeEligibleStructureCount", eligible.size());
        return result;
    }

    private static JsonObject biome(Biome biome) {
        // The Forge getter reflects modifiers. Generator-specific getters can mutate flat layers.
        var settings = biome.getGenerationSettings();
        JsonObject features = new JsonObject();
        var steps = GenerationStep.Decoration.values();
        int featureCount = 0;
        for (int i = 0; i < settings.features().size(); i++) {
            var step = settings.features().get(i);
            features.add(i < steps.length ? steps[i].getSerializedName() : "step_" + i,
                    strings(step.stream().map(WorldgenCensus::id)));
            featureCount += step.size();
        }
        JsonObject carvers = new JsonObject();
        int carverCount = 0;
        for (var step : GenerationStep.Carving.values()) {
            JsonArray ids = new JsonArray();
            settings.getCarvers(step).forEach(holder -> ids.add(id(holder)));
            carvers.add(step.getSerializedName(), ids);
            carverCount += ids.size();
        }
        JsonObject result = new JsonObject();
        result.addProperty("featureCount", featureCount);
        result.addProperty("carverCount", carverCount);
        result.add("features", features);
        result.add("carvers", carvers);
        return result;
    }

    private static JsonObject placed(PlacedFeature feature) {
        JsonObject result = new JsonObject();
        result.addProperty("configured", id(feature.feature()));
        result.addProperty("type", key(ForgeRegistries.FEATURES.getKey(feature.feature().value().feature())));
        result.add("modifiers", strings(feature.placement().stream()
                .map(modifier -> key(BuiltInRegistries.PLACEMENT_MODIFIER_TYPE.getKey(modifier.type())))));
        return result;
    }

    private static JsonObject structure(Structure structure) {
        JsonObject result = new JsonObject();
        result.addProperty("type", key(BuiltInRegistries.STRUCTURE_TYPE.getKey(structure.type())));
        result.addProperty("step", structure.step().getSerializedName());
        result.addProperty("terrainAdaptation", structure.terrainAdaptation().getSerializedName());
        var biomes = structure.biomes();
        biomes.unwrapKey().ifPresent(tag -> result.addProperty("biomeTag", tag.location().toString()));
        result.add("biomes", strings(biomes.stream().map(WorldgenCensus::id).sorted()));
        return result;
    }

    private static JsonObject structureSet(StructureSet set) {
        JsonObject result = new JsonObject();
        var placement = set.placement();
        result.addProperty("placement", key(BuiltInRegistries.STRUCTURE_PLACEMENT.getKey(placement.type())));
        if (placement instanceof RandomSpreadStructurePlacement random) {
            result.addProperty("spacing", random.spacing());
            result.addProperty("separation", random.separation());
            result.addProperty("spreadType", random.spreadType().getSerializedName());
        } else if (placement instanceof ConcentricRingsStructurePlacement rings) {
            result.addProperty("distance", rings.distance());
            result.addProperty("spread", rings.spread());
            result.addProperty("count", rings.count());
        }
        JsonArray members = new JsonArray();
        for (var entry : set.structures()) {
            JsonObject member = new JsonObject();
            member.addProperty("structure", id(entry.structure()));
            member.addProperty("weight", entry.weight());
            members.add(member);
        }
        result.add("structures", members);
        return result;
    }

    private static JsonObject pool(StructureTemplatePool pool) {
        JsonObject result = new JsonObject();
        result.addProperty("fallback", id(pool.getFallback()));
        result.addProperty("weightedSize", pool.size());
        return result;
    }

    private static String key(ResourceLocation key) {
        return key == null ? "@unregistered" : key.toString();
    }

    private static String id(Holder<?> holder) {
        return holder.unwrapKey().map(key -> key.location().toString()).orElseGet(() -> {
            var value = holder.value();
            if (value instanceof PlacedFeature feature) {
                return "@inline/" + id(feature.feature());
            }
            if (value instanceof ConfiguredFeature<?, ?> feature) {
                return "@inline/" + key(ForgeRegistries.FEATURES.getKey(feature.feature()));
            }
            if (value instanceof ConfiguredWorldCarver<?> carver) {
                return "@inline/" + key(ForgeRegistries.WORLD_CARVERS.getKey(carver.worldCarver()));
            }
            return "@inline";
        });
    }

    private static JsonArray strings(Stream<String> values) {
        JsonArray result = new JsonArray();
        values.forEachOrdered(result::add);
        return result;
    }
}
