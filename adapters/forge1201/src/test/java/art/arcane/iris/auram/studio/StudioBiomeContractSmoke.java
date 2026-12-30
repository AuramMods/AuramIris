package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.OverworldPack;
import art.arcane.iris.auram.engine.StudioPlatformLease;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;

/** Standalone mapped smoke. Put production resources before vanilla and omit the tiny test roster. */
public final class StudioBiomeContractSmoke {
    private StudioBiomeContractSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path root = Files.createTempDirectory("iris-studio-biomes-");
        try (var lease = new StudioPlatformLease(root, AuramEngineSmoke.vanillaRegistries(), Thread.currentThread())) {
            Path source = OverworldPack.install(root.resolve("bundle"));
            Path project = StudioWorkspace.open(root.resolve("studio"), source);
            var pack = new AuramEngine.Pack(project, "overworld", 104729L, -64, 1088, 1088, 62);
            String baseline = fingerprint(pack);
            StudioBiomeContract.validate(pack);

            Path path = project.resolve("biomes/ocean/dark-depth-ocean.json");
            var dark = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            var link = dark.getAsJsonArray("generators").get(0).getAsJsonObject();
            link.addProperty("min", -48);
            link.addProperty("max", -38);
            Files.writeString(path, dark.toString());
            String edited = fingerprint(pack);
            if (baseline.equals(edited)) throw new AssertionError("Missing Dark depths edit");
            reject(pack, baseline, "changed");
            var worker = Executors.newSingleThreadExecutor();
            try {
                worker.submit(() -> {
                    StudioBiomeContract.validate(pack, edited);
                    return null;
                }).get();
            } finally {
                worker.shutdownNow();
            }

            // Different spelling and a redundant authored tag have the same effective registration.
            var custom = dark.getAsJsonArray("customDerivitives").get(0).getAsJsonObject();
            custom.addProperty("waterColor", "253961");
            custom.add("tags", new JsonArray());
            custom.getAsJsonArray("tags").add("minecraft:is_deep_ocean");
            Files.writeString(path, dark.toString());
            StudioBiomeContract.validate(pack);
            custom.getAsJsonArray("tags").add("minecraft:is_forest");
            incompatible(pack, path, dark, "changed biome tags");
            custom.remove("tags");
            dark.addProperty("vanillaDerivative", "minecraft:ocean");
            incompatible(pack, path, dark, "changed vanilla derivative");
            dark.addProperty("vanillaDerivative", "minecraft:deep_ocean");
            var extra = custom.deepCopy();
            extra.addProperty("id", "studio_added");
            dark.getAsJsonArray("customDerivitives").add(extra);
            incompatible(pack, path, dark, "new or changed definition");
            dark.getAsJsonArray("customDerivitives").remove(1);
            custom.addProperty("waterColor", "#003366");
            incompatible(pack, path, dark, "new or changed definition");
            dark.remove("customDerivitives");
            incompatible(pack, path, dark, "no longer supplies");
            dark.addProperty("derivative", "minecraft:river");
            incompatible(pack, path, dark, "unlisted biome holder");
            System.out.println("PASS Studio biome projection, Dark depths edit and incompatible registry changes");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static String fingerprint(AuramEngine.Pack pack) throws IOException {
        return GenerationPackFingerprint.compute(pack.directory(), GenerationPackFingerprint.CURRENT_VERSION);
    }

    private static void incompatible(AuramEngine.Pack pack, Path file, JsonObject input, String reason) throws IOException {
        String json = input.toString();
        Files.writeString(file, json);
        reject(pack, fingerprint(pack), reason);
        if (!Files.readString(file).equals(json)) throw new AssertionError("Validation modified " + file);
    }

    private static void reject(AuramEngine.Pack pack, String fingerprint, String reason) throws IOException {
        try {
            StudioBiomeContract.validate(pack, fingerprint);
            throw new AssertionError("Expected rejection: " + reason);
        } catch (IOException expected) {
            if (!expected.getMessage().contains(reason)) throw expected;
        }
    }
}
