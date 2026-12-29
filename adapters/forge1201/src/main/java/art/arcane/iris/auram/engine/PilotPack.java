package art.arcane.iris.auram.engine;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Install the bundled pack once. A saved world keeps its original terrain inputs across mod updates. */
final class PilotPack {
    private static final String ROOT = "/auram/pack/";

    private PilotPack() {}

    static Path install(Path packs, int minY, int height, int logicalHeight) {
        Path destination = packs.resolve("auram");
        if (Files.isDirectory(destination)) {
            return destination;
        }
        try {
            Files.createDirectories(packs);
            Path staging = Files.createTempDirectory(packs, ".install-");
            try {
                try (InputStream manifest = resource("files.txt")) {
                    for (String line : new String(manifest.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                        String name = line.strip();
                        if (name.isEmpty() || name.startsWith("#")) {
                            continue;
                        }
                        Path file = staging.resolve(name).normalize();
                        if (Path.of(name).isAbsolute() || !file.startsWith(staging)) {
                            throw new IOException("Invalid Iris pack path " + name);
                        }
                        Files.createDirectories(file.getParent());
                        try (InputStream input = resource(name)) {
                            Files.copy(input, file);
                        }
                    }
                }
                // Materialize bounds only in the unpublished copy. Never migrate a saved pack here.
                Path file = staging.resolve("dimensions/auram.json");
                var dimension = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                var bounds = dimension.getAsJsonObject("dimensionHeight");
                bounds.addProperty("min", minY);
                bounds.addProperty("max", minY + height);
                dimension.addProperty("logicalHeight", logicalHeight);
                Files.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(dimension) + "\n");
                return Files.move(staging, destination);
            } catch (IOException | RuntimeException failure) {
                try (var files = Files.walk(staging)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(file);
                    }
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot install Iris pack at " + destination, failure);
        }
    }

    private static InputStream resource(String path) throws IOException {
        InputStream stream = PilotPack.class.getResourceAsStream(ROOT + path);
        if (stream == null) {
            throw new IOException("Missing bundled Iris resource " + ROOT + path);
        }
        return stream;
    }
}
