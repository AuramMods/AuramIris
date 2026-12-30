package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.validation.ContentGate;
import art.arcane.iris.spi.PlatformGenerationRegistry;
import art.arcane.iris.world.history.GenerationRegistryContractFactory;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import net.minecraft.server.packs.resources.IoSupplier;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The same registration inputs for the build and Studio. No holder lookup or registration. */
public record BiomeProjection(int reachable, List<Entry> entries, Map<String, String> definitions,
                              Map<String, Set<String>> tags) {
    public static final String ROSTER_PATH = "data/irisworldgen/auram/overworld-biomes.json";

    public record Entry(String logicalKey, String physicalKey, @SerializedName("source_biome") String sourceBiomeKey,
                        String customId, String vanillaDerivative, List<String> tags,
                        @SerializedName("resource") String resourcePath) {}

    // Match IrisData's unpinned key without also registering a global client name for a draft.
    static String customKey(IrisDimension dimension, IrisBiomeCustom custom, ContentGate gate) {
        String effective = GenerationRegistryContractFactory.fingerprintCustomBiomeEffectiveDefinition(custom, gate);
        String identity = GenerationRegistryContractFactory.fingerprintCustomBiomeIdentity(
                effective, dimension.getLoadKey(), custom.getId());
        return PlatformGenerationRegistry.contentAddressedCustomBiomeResourceKey(identity);
    }

    public static BiomeProjection project(IrisData data, IrisDimension dimension) throws IOException {
        var gate = data.getContentGate();
        if (!gate.ready()) throw new IOException("Forge content registries unavailable for Iris biome projection");
        var inherited = vanillaTags();
        var fixer = DataVersion.V1_20_1.get();
        var reachable = dimension.getReachableBiomes(() -> data);
        Map<String, Entry> entries = new TreeMap<>();
        Map<String, String> definitions = new TreeMap<>();
        Map<String, Set<String>> tags = new TreeMap<>();
        Set<String> derivatives = new HashSet<>();
        for (var biome : reachable) {
            if (!biome.isCustom()) continue;
            String source = biome.getLoadKey();
            String derivative = biome.getVanillaDerivativeKey();
            if (derivative != null) derivatives.add(derivative);
            try {
                for (var custom : biome.getCustomDerivitives()) {
                    String key = customKey(dimension, custom, gate);
                    var id = ResourceLocation.tryParse(key);
                    String resource = "data/" + id.getNamespace() + "/worldgen/biome/" + id.getPath() + ".json";
                    Set<String> membership = new TreeSet<>();
                    if (derivative != null) membership.addAll(inherited.getOrDefault(derivative, Set.of()));
                    if (custom.getTags() != null) {
                        for (String tag : custom.getTags()) membership.add(tagId(tag).toString());
                    }
                    var entry = new Entry(dimension.getLoadKey() + ":" + custom.getId(), key, source,
                            custom.getId(), derivative == null ? "" : derivative, List.copyOf(membership), resource);
                    var prior = entries.putIfAbsent(key, entry);
                    if (prior != null && !prior.equals(entry)) {
                        throw new IOException("Ambiguous " + key + " in biomes/" + prior.sourceBiomeKey()
                                + ".json and biomes/" + source + ".json");
                    }
                    definitions.put(resource, custom.generateJson(fixer, gate));
                    for (String tag : membership) tags.computeIfAbsent(tag, ignored -> new TreeSet<>()).add(key);
                }
            } catch (RuntimeException failure) {
                throw new IOException("Cannot project biomes/" + source + ".json: " + failure.getMessage(), failure);
            }
        }
        if (entries.isEmpty()) throw new IOException("No reachable custom Overworld biomes");
        // PackBiomes resolves native targets only from the custom rows' vanilla derivatives.
        for (var biome : reachable) {
            if (biome.isCustom()) continue;
            String derivative = biome.getVanillaDerivativeKey();
            if (derivative != null && !derivatives.contains(derivative)) {
                throw new IOException("biomes/" + biome.getLoadKey() + ".json needs unlisted derivative " + derivative);
            }
            for (String target : biome.getVisibleBiomeKeys(null)) {
                if (!derivatives.contains(target)) {
                    throw new IOException("biomes/" + biome.getLoadKey() + ".json needs unlisted biome holder " + target);
                }
            }
        }
        return new BiomeProjection(reachable.size(), List.copyOf(entries.values()), definitions, tags);
    }

    // IrisVanillaBiomeTags describes a newer release. Read only vanilla's direct memberships, never
    // already-merged Forge tags (which include this very export) or world-specific data packs.
    private static Map<String, Set<String>> vanillaTags() throws IOException {
        String prefix = "tags/worldgen/biome/";
        Map<String, Set<String>> tags = new HashMap<>();
        try (var vanilla = new VanillaPackResourcesBuilder().pushJarResources().build()) {
            Map<ResourceLocation, IoSupplier<InputStream>> files = new HashMap<>();
            vanilla.listResources(PackType.SERVER_DATA, "minecraft", "tags/worldgen/biome", files::put);
            for (var file : files.entrySet()) {
                String name = file.getKey().getPath();
                if (!name.startsWith(prefix) || !name.endsWith(".json")) continue;
                String path = name.substring(prefix.length(), name.length() - ".json".length());
                if (path.startsWith("has_structure/") || path.equals("stronghold_biased_to")) continue;
                try (var reader = new InputStreamReader(file.getValue().get(), StandardCharsets.UTF_8)) {
                    for (var value : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("values")) {
                        String id = value.getAsString();
                        if (!id.startsWith("#")) tags.computeIfAbsent(id, ignored -> new TreeSet<>()).add("minecraft:" + path);
                    }
                }
            }
        }
        if (tags.isEmpty()) throw new IOException("No vanilla 1.20.1 biome tag definitions");
        return tags;
    }

    public static ResourceLocation tagId(String raw) {
        var id = ResourceLocation.tryParse(raw.strip().toLowerCase(Locale.ROOT));
        if (id == null || id.getNamespace().equals(".") || id.getNamespace().equals("..")
                || id.getPath().isEmpty() || id.getPath().startsWith("/") || id.getPath().contains("..")) {
            throw new IllegalArgumentException("Invalid custom biome tag " + raw);
        }
        return id;
    }
}
