package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** The immutable input shared by the gameplay engine and Studio's first copy. */
public final class OverworldPack {
    private static final String RESOURCE = "/META-INF/auramiris/overworld-4024";
    private static final String KEY = "overworld";

    private OverworldPack() {}

    public static AuramEngine.Pack pack(Path root, long seed) {
        return new AuramEngine.Pack(install(root), KEY, seed, -64, 1088, 1088, 62);
    }

    /** Root is the caller's Iris data directory. Keep mutable engine storage and drafts separate. */
    public static Path install(Path root) {
        try {
            return install(root, OverworldPack.class::getResourceAsStream);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot install bundled Iris Overworld under " + root, failure);
        }
    }

    @FunctionalInterface
    interface Resources {
        InputStream open(String name) throws IOException;
    }

    // Serialize callers in this JVM. Other processes can race to publish a complete nonempty
    // directory, but never merge files into a published pack or replace an author's edits.
    static synchronized Path install(Path root, Resources resources) throws IOException {
        String digest;
        try (InputStream in = resource(resources, ".sha256")) {
            String line = new String(in.readNBytes(66), StandardCharsets.US_ASCII);
            if (!line.matches("[0-9a-f]{64}\n")) {
                throw new IOException("Invalid SHA-256 sidecar for " + RESOURCE);
            }
            digest = line.substring(0, 64);
        }

        Path home = Files.createDirectories(root.toAbsolutePath().normalize());
        if (!Files.isDirectory(home, NOFOLLOW_LINKS)) throw new IOException("Unsafe Iris root " + home);
        Path cache = Files.createDirectories(home.resolve("overworld-4024"));
        if (!Files.isDirectory(cache, NOFOLLOW_LINKS)) throw new IOException("Unsafe Iris cache " + cache);

        Map<String, byte[]> expected = null;
        Path stage = null;
        try {
            int index = 0;
            while (true) {
                Path slot = cache.resolve(index == 0 ? digest : digest + "-" + index);
                Path pack = slot.resolve(KEY);
                if (Files.exists(slot, NOFOLLOW_LINKS)) {
                    if (expected == null) expected = readArchive(resources, digest, null);
                    if (Files.isDirectory(slot, NOFOLLOW_LINKS) && matches(pack, expected)) return pack;
                    // Preserve incomplete or edited copies, including any symlinks. A repaired
                    // source still ends in "overworld" so Studio keeps its project identity.
                    index++;
                    continue;
                }

                if (stage == null) {
                    stage = Files.createTempDirectory(cache, ".install-");
                    expected = readArchive(resources, digest, Files.createDirectory(stage.resolve(KEY)));
                }
                try (var publication = AtomicDirectoryPublisher.publishAbsent(stage, slot)) {
                    publication.commit();
                    stage = null;
                    return pack;
                } catch (IOException race) {
                    // A competing installer may have won the rename. Check its actual bytes.
                    if (!Files.exists(slot, NOFOLLOW_LINKS)) throw race;
                }
            }
        } finally {
            if (stage != null) AtomicDirectoryPublisher.deleteTree(stage);
        }
    }

    private static InputStream resource(Resources resources, String extension) throws IOException {
        String path = RESOURCE + extension;
        InputStream in = resources.open(path);
        if (in == null) throw new IOException("Missing bundled Iris resource " + path);
        return in;
    }

    /** Stream once, verifying the ZIP itself and recording each file's identity for reuse. */
    private static Map<String, byte[]> readArchive(Resources resources, String digest, Path destination)
            throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        MessageDigest archive = sha256();
        MessageDigest file = sha256();
        byte[] buffer = new byte[64 * 1024];
        try (var raw = new DigestInputStream(new BufferedInputStream(resource(resources, ".zip")), archive);
             var zip = new ZipInputStream(raw)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName();
                if (name.contains("\\") || name.contains(":") || files.containsKey(name)) {
                    throw new IOException("Invalid or duplicate Iris entry " + name);
                }
                for (String part : name.split("/", -1)) {
                    if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                        throw new IOException("Invalid Iris path " + name);
                    }
                }
                Path path = destination == null ? null : destination.resolve(name);
                if (path != null) Files.createDirectories(path.getParent());
                try (OutputStream out = path == null ? OutputStream.nullOutputStream()
                        : Files.newOutputStream(path, CREATE_NEW)) {
                    for (int n; (n = zip.read(buffer)) != -1;) {
                        file.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                }
                files.put(name, file.digest());
            }
            // ZipInputStream stops at the central directory. Include its remaining bytes too.
            raw.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(archive.digest()).equals(digest)) {
            throw new IOException("SHA-256 mismatch for " + RESOURCE + ".zip");
        }
        if (!files.containsKey("dimensions/overworld.json")) {
            throw new IOException("Missing dimensions/overworld.json in " + RESOURCE + ".zip");
        }
        return files;
    }

    private static boolean matches(Path pack, Map<String, byte[]> expected) throws IOException {
        if (!Files.isDirectory(pack, NOFOLLOW_LINKS)) return false;
        boolean unix = pack.getFileSystem().supportedFileAttributeViews().contains("unix");
        MessageDigest file = sha256();
        int count = 0;
        try (var paths = Files.walk(pack)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attrs.isDirectory()) continue;
                if (!attrs.isRegularFile() || (unix && (int) Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) != 1)) {
                    return false;
                }
                String name = pack.relativize(path).toString().replace(File.separatorChar, '/');
                byte[] hash = expected.get(name);
                if (hash == null) return false;
                try (var in = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), file)) {
                    in.transferTo(OutputStream.nullOutputStream());
                }
                if (!Arrays.equals(hash, file.digest())) return false;
                count++;
            }
        }
        return count == expected.size();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
