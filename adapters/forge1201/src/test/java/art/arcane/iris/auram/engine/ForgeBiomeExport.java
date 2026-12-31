package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.BiomeProjection.Entry;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.iris.pack.loading.IrisData;
import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Build-only producer. The input registry supplies native content, never generated biome holders. */
public final class ForgeBiomeExport {
    public static final String DIMENSION_KEY = "overworld";
    public static final String ROSTER_PATH = BiomeProjection.ROSTER_PATH;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create();

    private ForgeBiomeExport() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: ForgeBiomeExport <extracted-pack-dir> <output-resource-dir>");
        }
        Path pack = Path.of(args[0]).toRealPath();
        Path resources = Path.of(args[1]).toAbsolutePath().normalize();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path settings = Files.createTempDirectory("iris-biome-export-");
        try (var platform = ForgePlatform.bind(settings, AuramEngineSmoke.vanillaRegistries(), Thread.currentThread())) {
            var result = export(pack, resources);
            ForgeBiomeExportTest.assertRoster(resources, pack);
            System.out.println("PASS " + platform.minecraftVersion() + " exported and decoded "
                    + result.entries().size() + " reachable custom biomes at " + result.roster());
        } finally {
            AtomicDirectoryPublisher.deleteTree(settings);
        }
    }

    public record Options(String dimensionKey, boolean requireReadyContentGate) {
        public Options {
            if (!DIMENSION_KEY.equals(dimensionKey) || !requireReadyContentGate) {
                throw new IllegalArgumentException("Overworld export requires the bound content gate");
            }
        }

        public static Options overworld() { return new Options(DIMENSION_KEY, true); }
    }

    public record Result(Path outputRoot, Path roster, List<Entry> entries, boolean contentGateReady) {}

    public static Result export(Path extractedPack, Path outputRoot) throws IOException {
        return export(extractedPack, outputRoot, Options.overworld());
    }

    /** For an existing mapped ForgePlatform binding. Output is a fresh staging tree, optionally seeded with tags. */
    public static Result export(Path extractedPack, Path outputRoot, Options options) throws IOException {
        Path pack = extractedPack.toRealPath();
        Path root = outputRoot.toAbsolutePath().normalize();
        if (root.startsWith(pack)) throw new IOException("Resource output inside source pack: " + root);
        var version = DataVersion.V1_20_1;
        IrisData data = IrisData.openRuntime(pack.toFile());
        try {
            var gate = data.getContentGate();
            var dimension = data.getDimensionLoader().load(options.dimensionKey());
            if (dimension == null) throw new IOException("Cannot load dimensions/overworld.json in " + pack);
            var projection = BiomeProjection.project(data, dimension);
            for (var definition : projection.definitions().entrySet()) {
                write(root.resolve(definition.getKey()), definition.getValue());
            }
            for (var tag : projection.tags().entrySet()) {
                writeTag(root, BiomeProjection.tagId(tag.getKey()), tag.getValue());
            }
            var rows = projection.entries();
            var names = new JsonObject();
            for (var row : rows) {
                var biome = data.getBiomeLoader().load(row.sourceBiomeKey());
                // FTB Chunks keeps path separators in its translation keys.
                names.addProperty("biome." + row.physicalKey().replace(':', '.'), biome.getName());
            }
            write(root.resolve("assets/iris/lang/en_us.json"), JSON.toJson(names));

            var roster = new JsonObject();
            roster.addProperty("schema", 1);
            roster.addProperty("minecraft_version", version.getVersion());
            roster.addProperty("world_data_version", version.getWorldDataVersion());
            roster.addProperty("pack_format", version.getPackFormat());
            roster.addProperty("dimension", dimension.getLoadKey());
            roster.addProperty("generation_pack_fingerprint", data.generationPackFingerprint());
            roster.addProperty("content_gate_ready", gate.ready());
            roster.add("biomes", JSON.toJsonTree(rows));
            Path file = root.resolve(ROSTER_PATH);
            write(file, JSON.toJson(roster));
            System.out.println("Iris " + dimension.getLoadKey() + " v" + dimension.getVersion() + " reachable="
                    + projection.reachable() + " custom=" + rows.size() + " tags=" + projection.tags().size() + " findings="
                    + data.getCompatReport().size() + " fingerprint=" + data.generationPackFingerprint());
            return new Result(root, file, rows, gate.ready());
        } finally {
            data.close();
        }
    }

    private static void writeTag(Path root, ResourceLocation id, Set<String> keys) throws IOException {
        Path file = root.resolve("data/" + id.getNamespace() + "/tags/worldgen/biome/" + id.getPath() + ".json");
        JsonObject tag = Files.isRegularFile(file)
                ? JsonParser.parseString(Files.readString(file)).getAsJsonObject() : new JsonObject();
        if (tag.has("replace") && tag.get("replace").getAsBoolean()) {
            throw new IOException("Cannot append to a replacing tag in staging: " + file);
        }
        tag.addProperty("replace", false);
        JsonArray values = tag.has("values") ? tag.getAsJsonArray("values") : new JsonArray();
        Set<String> existing = new TreeSet<>();
        for (var value : values) {
            existing.add(value.isJsonObject() ? value.getAsJsonObject().get("id").getAsString() : value.getAsString());
        }
        keys.stream().filter(key -> !existing.contains(key)).forEach(values::add);
        tag.add("values", values);
        write(file, JSON.toJson(tag));
    }

    private static void write(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json + "\n", StandardCharsets.UTF_8);
    }
}
