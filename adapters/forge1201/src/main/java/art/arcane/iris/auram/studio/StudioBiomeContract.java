package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.BiomeProjection;
import art.arcane.iris.generation.terrain.IrisDimensionModeType;
import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.IrisEnvironment;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Verify a Studio input against the resources installed before Forge froze the worldgen registries. */
public final class StudioBiomeContract {
    private StudioBiomeContract() {}

    /** Caller holds the Studio or startup platform lease throughout validation. */
    public static void validate(AuramEngine.Pack pack) throws IOException {
        validate(pack, GenerationPackFingerprint.compute(pack.directory(), GenerationPackFingerprint.CURRENT_VERSION));
    }

    /** The expected generation fingerprint pins the copy, never substitutes for checking its projection. */
    public static void validate(AuramEngine.Pack pack, String expectedFingerprint) throws IOException {
        try {
            IrisData data = IrisData.openStudioCopy(pack.directory(), expectedFingerprint);
            try {
                var dimension = data.getDimensionLoader().load("overworld");
                if (dimension == null) throw new IOException("Cannot load dimensions/overworld.json");
                if (!pack.dimensionKey().equals("overworld") || pack.minY() != -64 || pack.height() != 1088
                        || pack.logicalHeight() != 1088 || pack.waterTop() != 62
                        || dimension.getMinHeight() != pack.minY() || dimension.getMaxHeight() != pack.minY() + pack.height()
                        || dimension.getLogicalHeight() != pack.logicalHeight()
                        || dimension.getFluidHeight() + dimension.getMinHeight() != pack.waterTop()
                        || dimension.getEnvironment() != IrisEnvironment.NORMAL || dimension.getMode() == null
                        || dimension.getMode().getType() != IrisDimensionModeType.OVERWORLD) {
                    throw new IOException("dimensions/overworld.json requires Auram Overworld mode, Y [-64,1024), "
                            + "logical height 1088 and water Y 62");
                }
                compare(BiomeProjection.project(data, dimension));
            } finally {
                data.close();
            }
        } catch (RuntimeException failure) {
            throw new IOException("Cannot validate Studio Overworld biomes: " + failure.getMessage(), failure);
        }
    }

    private static void compare(BiomeProjection candidate) throws IOException {
        var roster = resource(BiomeProjection.ROSTER_PATH);
        var version = DataVersion.V1_20_1;
        if (roster.get("schema").getAsInt() != 1 || !roster.get("dimension").getAsString().equals("overworld")
                || !roster.get("minecraft_version").getAsString().equals(version.getVersion())
                || roster.get("world_data_version").getAsInt() != version.getWorldDataVersion()
                || roster.get("pack_format").getAsInt() != version.getPackFormat()
                || !roster.get("content_gate_ready").getAsBoolean()
                || !roster.get("generation_pack_fingerprint").getAsString().matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid packaged biome roster metadata in " + BiomeProjection.ROSTER_PATH);
        }

        Map<String, JsonObject> remaining = new LinkedHashMap<>();
        String previous = "";
        for (var element : roster.getAsJsonArray("biomes")) {
            var row = element.getAsJsonObject();
            String key = row.get("physical_key").getAsString();
            if (previous.compareTo(key) >= 0) throw new IOException("Duplicate or unsorted packaged biome " + key);
            remaining.put(key, row);
            previous = key;
        }
        for (var entry : candidate.entries()) {
            String source = "biomes/" + entry.sourceBiomeKey() + ".json (" + entry.logicalKey() + ")";
            var row = remaining.remove(entry.physicalKey());
            if (row == null) throw mismatch(source, "new or changed definition needs " + entry.physicalKey());
            if (!entry.logicalKey().equals(row.get("logical_key").getAsString())
                    || !entry.customId().equals(row.get("custom_id").getAsString())
                    || !entry.sourceBiomeKey().equals(row.get("source_biome").getAsString())
                    || !entry.resourcePath().equals(row.get("resource").getAsString())) {
                throw mismatch(source, "changed source or logical mapping for " + entry.physicalKey());
            }
            if (!entry.vanillaDerivative().equals(row.get("vanilla_derivative").getAsString())) {
                throw mismatch(source, "changed vanilla derivative to " + entry.vanillaDerivative());
            }
            var expected = row.getAsJsonArray("tags");
            if (expected.size() != entry.tags().size()) throw mismatch(source, "changed biome tags");
            for (int i = 0; i < expected.size(); i++) {
                if (!expected.get(i).getAsString().equals(entry.tags().get(i))) throw mismatch(source, "changed biome tags");
            }
            var generated = JsonParser.parseString(candidate.definitions().get(entry.resourcePath()));
            if (!generated.equals(resource(entry.resourcePath()))) {
                throw mismatch(source, "definition differs from " + entry.resourcePath());
            }
        }
        if (!remaining.isEmpty()) {
            var row = remaining.values().iterator().next();
            throw mismatch("biomes/" + row.get("source_biome").getAsString() + ".json",
                    "no longer supplies " + row.get("logical_key").getAsString());
        }
        for (var tag : candidate.tags().entrySet()) checkTag(tag.getKey(), tag.getValue());
    }

    private static void checkTag(String name, Set<String> members) throws IOException {
        var id = BiomeProjection.tagId(name);
        String path = "data/" + id.getNamespace() + "/tags/worldgen/biome/" + id.getPath() + ".json";
        var file = resource(path);
        Set<String> actual = new HashSet<>();
        for (var value : file.getAsJsonArray("values")) {
            String key = value.isJsonObject() ? value.getAsJsonObject().get("id").getAsString() : value.getAsString();
            if (key.startsWith("iris:biomes/") && !actual.add(key)) throw mismatch(path, "duplicate member " + key);
        }
        if (file.get("replace").getAsBoolean() || !actual.equals(members)) {
            throw mismatch(path, "packaged tag membership differs from the biome roster");
        }
    }

    private static JsonObject resource(String path) throws IOException {
        // Scope overlapping minecraft tag paths to this mod's module, not a merged server resource manager.
        try (var stream = StudioBiomeContract.class.getResourceAsStream("/" + path)) {
            if (stream == null) throw new IOException("Missing packaged biome resource " + path);
            try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } catch (RuntimeException failure) {
            throw new IOException("Invalid packaged biome resource " + path, failure);
        }
    }

    private static IOException mismatch(String source, String reason) {
        return new IOException(source + ": " + reason + ". Rebuild Auram Iris biome resources before using this revision.");
    }
}
