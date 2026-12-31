package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.iris.pack.loading.IrisData;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.JsonOps;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Executed by ForgeBiomeExport.main while the native platform is still bound. */
public final class ForgeBiomeExportTest {
    private static final Pattern PHYSICAL = Pattern.compile("iris:biomes/[0-9a-f]{64}");

    private ForgeBiomeExportTest() {}

    public static void assertRoster(Path root, Path pack) throws IOException {
        var roster = read(root.resolve("data/irisworldgen/auram/overworld-biomes.json"));
        require(roster.get("schema").getAsInt() == 1 && roster.get("dimension").getAsString().equals("overworld")
                && roster.get("minecraft_version").getAsString().equals("1.20.1")
                && roster.get("world_data_version").getAsInt() == 3465 && roster.get("pack_format").getAsInt() == 15
                && roster.get("content_gate_ready").getAsBoolean(), "Wrong Overworld roster metadata");

        var rows = roster.getAsJsonArray("biomes");
        require(rows.size() > 0, "Empty Overworld roster");
        Map<String, JsonObject> loaded = new HashMap<>();
        Map<String, Set<String>> tags = new HashMap<>();
        String previous = "";
        for (var element : rows) {
            var row = element.getAsJsonObject();
            String key = row.get("physical_key").getAsString();
            require(PHYSICAL.matcher(key).matches() && previous.compareTo(key) < 0, "Invalid or unsorted key " + key);
            previous = key;
            loaded.put(key, row);
            String resource = row.get("resource").getAsString();
            String prefix = "data/iris/worldgen/biome/";
            require(resource.startsWith(prefix) && resource.endsWith(".json"), "Wrong resource " + resource);
            var fromPath = new ResourceLocation("iris", resource.substring(prefix.length(), resource.length() - 5));
            require(key.equals(fromPath.toString()), "Resource " + resource + " resolves to " + fromPath + " instead of " + key);
            for (var tag : row.getAsJsonArray("tags")) {
                tags.computeIfAbsent(tag.getAsString(), ignored -> new TreeSet<>()).add(key);
            }
        }
        checkTags(root, tags);
        checkSource(root, pack, roster.get("generation_pack_fingerprint").getAsString(), loaded);
    }

    // Independently re-open the pack and use the actuator's key function. Missing and surplus roster rows both fail.
    private static void checkSource(Path root, Path pack, String fingerprint, Map<String, JsonObject> loaded)
            throws IOException {
        var names = read(root.resolve("assets/iris/lang/en_us.json"));
        require(names.size() == loaded.size(), "Biome translation count differs from roster");
        var ops = RegistryOps.create(JsonOps.INSTANCE, VanillaRegistries.createLookup());
        var data = IrisData.openRuntime(pack.toRealPath().toFile());
        try {
            require(fingerprint.equals(data.generationPackFingerprint()), "Roster pack fingerprint mismatch");
            var dimension = data.getDimensionLoader().load("overworld");
            require(dimension != null, "No source Overworld");
            for (var biome : dimension.getReachableBiomes(() -> data)) {
                if (!biome.isCustom()) continue;
                for (var custom : biome.getCustomDerivitives()) {
                    String key = data.customBiomeResourceKey(dimension, custom);
                    var row = loaded.remove(key);
                    require(row != null, "Missing runtime key " + key + " for " + biome.getLoadKey());
                    require(row.get("source_biome").getAsString().equals(biome.getLoadKey())
                            && row.get("vanilla_derivative").getAsString().equals(Objects.toString(biome.getVanillaDerivativeKey(), ""))
                            && row.get("custom_id").getAsString().equals(custom.getId())
                            && row.get("logical_key").getAsString().equals("overworld:" + custom.getId()),
                            "Wrong source binding for " + key);
                    var id = ResourceLocation.tryParse(key);
                    String translation = "biome." + id.getNamespace() + "." + id.getPath();
                    require(new JsonPrimitive(biome.getName()).equals(names.get(translation)),
                            "Missing or incorrect biome name for " + translation + ", expected " + biome.getName());
                    var json = read(root.resolve(row.get("resource").getAsString()));
                    var expected = JsonParser.parseString(custom.generateJson(DataVersion.V1_20_1.get(), data.getContentGate()));
                    require(json.equals(expected), "Definition differs from loaded pack for " + key);
                    require(json.get("carvers").isJsonObject() && json.get("features").isJsonArray()
                            && json.has("has_precipitation") && !json.has("precipitation") && !json.has("starts")
                            && !json.has("depth") && !json.has("scale") && !json.has("surface_builder"),
                            "Wrong biome fields for " + key);
                    if (custom.getSpawnRarity() > 0) {
                        require(json.get("creature_spawn_probability").getAsDouble()
                                == Math.min(custom.getSpawnRarity() / 20d, 0.9999999), "Spawn rarity changed for " + key);
                    } else {
                        require(!json.has("creature_spawn_probability"), "Unexpected spawn probability for " + key);
                    }
                    Biome.DIRECT_CODEC.parse(ops, json).getOrThrow(false, error -> {
                        throw new AssertionError("1.20.1 biome codec rejected " + key + ": " + error);
                    });
                }
            }
            require(loaded.isEmpty(), "Unreachable biome keys " + loaded.keySet());
        } finally {
            data.close();
        }
    }

    private static void checkTags(Path root, Map<String, Set<String>> tags) throws IOException {
        require(tags.containsKey("minecraft:is_overworld"), "No inherited Overworld membership");
        for (var tag : tags.entrySet()) {
            var id = new ResourceLocation(tag.getKey());
            var json = read(root.resolve("data/" + id.getNamespace() + "/tags/worldgen/biome/" + id.getPath() + ".json"));
            require(!json.get("replace").getAsBoolean(), "Replacing biome tag " + id);
            Set<String> actual = new HashSet<>();
            for (var value : json.getAsJsonArray("values")) {
                String key = value.isJsonObject() ? value.getAsJsonObject().get("id").getAsString() : value.getAsString();
                if (PHYSICAL.matcher(key).matches()) require(actual.add(key), "Duplicate generated member of " + id);
            }
            require(tag.getValue().equals(actual), "Generated tag membership mismatch for " + id);
        }
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
