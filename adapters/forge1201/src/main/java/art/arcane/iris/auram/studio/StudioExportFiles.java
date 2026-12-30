package art.arcane.iris.auram.studio;

import art.arcane.volmlib.util.editor.StrictJson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Disk format shared by discovery, export and the one-time handoff to a save. */
final class StudioExportFiles {
    private static final String MANIFEST = "manifest.json";

    private StudioExportFiles() {}

    static Path directory(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path part : absolute) {
            current = current.resolve(part);
            var attributes = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (attributes.isDirectory()) continue;
            // As in StudioWorkspace, macOS exposes the system temporary roots through /var and /tmp.
            if (attributes.isSymbolicLink() && !current.equals(absolute)
                    && (current.equals(Path.of("/var")) || current.equals(Path.of("/tmp")))
                    && current.toRealPath().equals(Path.of("/private").resolve(part))) continue;
            throw new IOException("Unsafe Studio storage directory: " + current);
        }
        return absolute.toRealPath();
    }

    private static void regular(Path file, BasicFileAttributes attributes) throws IOException {
        if (!attributes.isRegularFile() || file.getFileSystem().supportedFileAttributeViews().contains("unix")
                && (int) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) != 1) {
            throw new IOException("Studio snapshot contains a link or special file: " + file);
        }
    }

    static void checkPack(Path pack) throws IOException {
        // Fingerprint v2 intentionally skips some metadata. Reject links even in those paths.
        Files.walkFileTree(directory(pack), new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                regular(file, attributes);
                return FileVisitResult.CONTINUE;
            }
        });
        Path file = pack.resolve("dimensions/overworld.json");
        JsonObject dimension = StrictJson.object(Files.readString(file));
        JsonObject height = object(dimension, "dimensionHeight");
        if (!"OVERWORLD".equals(text(object(dimension, "mode"), "type"))
                || !"NORMAL".equals(text(dimension, "environment"))
                || number(dimension, "version") != 4024 || number(dimension, "fluidHeight") != 62
                || number(dimension, "logicalHeight") != 1088 || number(height, "min") != -64
                || number(height, "max") != 1024) {
            throw new IOException("Expected Auram Iris Overworld 4024, Y [-64,1024), logical height 1088, water Y 62");
        }
    }

    private static JsonObject object(JsonObject parent, String key) throws IOException {
        if (!parent.has(key) || !parent.get(key).isJsonObject()) throw new IOException("Invalid Studio " + key);
        return parent.getAsJsonObject(key);
    }

    private static String text(JsonObject parent, String key) throws IOException {
        var value = parent.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IOException("Invalid Studio " + key);
        }
        return value.getAsString();
    }

    private static int number(JsonObject parent, String key) throws IOException {
        var value = parent.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IOException("Invalid Studio " + key);
        }
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new IOException("Invalid Studio " + key, invalid);
        }
    }

    static void writeManifest(Path stage, UUID owner, StudioExports.Export value) throws IOException {
        Files.writeString(stage.resolve(MANIFEST), manifest(owner, value), CREATE_NEW);
    }

    static StudioExports.Export readManifest(Path slot, UUID owner, String fingerprint) throws IOException {
        Path file = slot.resolve(MANIFEST);
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        regular(file, attributes);
        if (attributes.size() > 2048) throw new IOException("Oversized Studio export manifest");
        String contents = Files.readString(file);
        JsonObject json = StrictJson.object(contents);
        String revision = text(json, "revision");
        StudioExports.checkDigest(revision, "revision");
        long seed;
        try {
            seed = Long.parseLong(text(json, "seed"));
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid Studio preview seed", invalid);
        }
        var value = new StudioExports.Export(revision, fingerprint, seed);
        // This private receipt has a single canonical encoding. Tie it to its actual owner and slot.
        if (!contents.equals(manifest(owner, value))) throw new IOException("Mismatched Studio manifest: " + file);
        return value;
    }

    private static String manifest(UUID owner, StudioExports.Export value) {
        JsonObject json = new JsonObject();
        json.addProperty("schema", 1);
        json.addProperty("owner", owner.toString());
        json.addProperty("dimension", StudioExports.KEY);
        json.addProperty("fingerprint_version", StudioExports.VERSION);
        json.addProperty("fingerprint", value.fingerprint());
        json.addProperty("revision", value.revision());
        json.addProperty("seed", Long.toString(value.seed()));
        // G covers only the tree. Detect accidental changes to display metadata such as the preview seed.
        try {
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            json.addProperty("checksum", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        return json + "\n";
    }
}
