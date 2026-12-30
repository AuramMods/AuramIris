package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.world.history.GenerationPackFingerprint;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Standalone Java 17 smoke. Put the generated resources tree ahead of the baseline JAR. */
public final class OverworldPackSmoke {
    private static final String RESOURCE = "/META-INF/auramiris/overworld-4024";
    private static final String DIMENSION = "dimensions/overworld.json";
    private static final String FILE = "biomes/sample.json";

    private OverworldPackSmoke() {}

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("overworld-install-");
        try {
            retry(tmp.resolve("retry"));
            preserve(tmp.resolve("data"));
            concurrent(tmp.resolve("concurrent"));
            winner(tmp.resolve("winner"));
            bundled(tmp.resolve("real"));
            System.out.println("OverworldPackSmoke passed");
        } finally {
            AtomicDirectoryPublisher.deleteTree(tmp);
        }
    }

    private static void bundled(Path root) throws Exception {
        AuramEngine.Pack pack = OverworldPack.pack(root, 104729L);
        Path installed = pack.directory();
        require(pack.seed() == 104729L && pack.dimensionKey().equals("overworld"), "wrong seed or key");
        require(pack.minY() == -64 && pack.height() == 1088 && pack.logicalHeight() == 1088
                && pack.waterTop() == 62, "wrong vertical contract");
        require(installed.getFileName().toString().equals("overworld"), "unstable Studio key");

        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var input = resource(".zip")) {
            input.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), hash));
        }
        String digest = HexFormat.of().formatHex(hash.digest());
        try (var input = resource(".sha256")) {
            require(Arrays.equals(input.readAllBytes(), (digest + "\n").getBytes(StandardCharsets.US_ASCII)),
                    "sidecar does not match bundled bytes");
        }
        require(installed.getParent().getFileName().toString().equals(digest), "wrong digest directory");
        int count = 0;
        try (var zip = new ZipInputStream(resource(".zip"))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                Path target = installed.resolve(entry.getName());
                require(Arrays.equals(zip.readAllBytes(), Files.readAllBytes(target)), "changed " + target);
                count++;
            }
        }
        try (var files = Files.walk(installed)) {
            require(count == 6885 && files.filter(Files::isRegularFile).count() == count, "incomplete tree");
        }
        require(Files.isRegularFile(installed.resolve("README.md"))
                && Files.isRegularFile(installed.resolve("IrisDimensions-license.md")), "credits missing");
        Path dimension = installed.resolve(DIMENSION);
        Files.setLastModifiedTime(dimension, FileTime.fromMillis(1_000_000_000_000L));
        FileTime stamp = Files.getLastModifiedTime(dimension);
        require(OverworldPack.install(root).equals(installed), "valid install not reused");
        require(Files.getLastModifiedTime(dimension).equals(stamp), "valid file rewritten");
        String fingerprint = GenerationPackFingerprint.compute(installed, GenerationPackFingerprint.CURRENT_VERSION);
        System.out.println("Bundled files " + count + ", ZIP SHA-256 " + digest + ", pack fingerprint " + fingerprint);
    }

    private static InputStream resource(String extension) throws IOException {
        var input = OverworldPackSmoke.class.getResourceAsStream(RESOURCE + extension);
        if (input == null) throw new IOException("Missing test resource " + RESOURCE + extension);
        return input;
    }

    private static void retry(Path root) throws Exception {
        Fixture valid = fixture(FILE, "first");
        reject(root, name -> null);
        reject(root, name -> new ByteArrayInputStream("../invalid\n".getBytes(StandardCharsets.US_ASCII)));
        reject(root, name -> name.endsWith(".zip") ? null : valid.open(name));

        // Alter only the final bytes, past the last local entry. Hashing just
        // the unpacked files or stopping at the central directory misses this.
        byte[] corrupt = valid.zip().clone();
        corrupt[corrupt.length - 1] ^= 1;
        reject(root, new Fixture(corrupt, valid.digest()));
        reject(root, new Fixture(Arrays.copyOf(valid.zip(), valid.zip().length / 2), valid.digest()));
        reject(root, fixture("../../outside.json", "escape"));
        require(!Files.exists(root.resolve("overworld-4024/outside.json")), "escaped staging area");
        try (var files = Files.list(root.resolve("overworld-4024"))) {
            require(files.findAny().isEmpty(), "failed extraction published or left a stage");
        }
        Path retried = OverworldPack.install(root, valid);
        require(Files.readString(retried.resolve(FILE)).equals("first"), "retry failed");
        reject(root, new Fixture(corrupt, valid.digest()));
        require(Files.readString(retried.resolve(FILE)).equals("first"), "failed reuse changed a valid install");
    }

    private static void preserve(Path root) throws Exception {
        Fixture source = fixture(FILE, "first");
        Path draft = Files.createDirectories(root.resolve("studio/packs/overworld")).resolve("draft.json");
        Path save = Files.createDirectories(root.resolve("world")).resolve("level.dat");
        Files.writeString(draft, "draft");
        Files.writeString(save, "save");
        Path cache = root.resolve("overworld-4024");
        Path orphan = Files.createDirectories(cache.resolve(".install-abandoned")).resolve("partial");
        Files.writeString(orphan, "stale");
        Path partial = Files.createDirectories(cache.resolve(source.digest()).resolve("overworld/dimensions"));
        Files.writeString(partial.resolve("overworld.json"), "{}");

        Path first = OverworldPack.install(root, source);
        require(!first.equals(partial.getParent()) && !Files.exists(partial.getParent().resolve(FILE)),
                "completed a partial install in place");
        Files.writeString(first.resolve(FILE), "draft"); // Same length as "first".
        Path repaired = OverworldPack.install(root, source);
        require(!repaired.equals(first) && Files.readString(first.resolve(FILE)).equals("draft"), "overwrote edits");
        require(Files.readString(repaired.resolve(FILE)).equals("first"), "returned edited data");
        Files.writeString(repaired.resolve("extra.json"), "unexpected");
        Path clean = OverworldPack.install(root, source);
        require(!clean.equals(repaired) && !Files.exists(clean.resolve("extra.json")), "reused extra data");
        require(OverworldPack.install(root, source).equals(clean), "did not reuse clean recovery slot");

        if (root.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            Files.delete(clean.resolve(FILE));
            Files.createSymbolicLink(clean.resolve(FILE), draft);
            Path unlinked = OverworldPack.install(root, source);
            require(!unlinked.equals(clean) && Files.isSymbolicLink(clean.resolve(FILE)), "followed or removed a link");
        }
        Path updated = OverworldPack.install(root, fixture(FILE, "second"));
        require(Files.readString(updated.resolve(FILE)).equals("second") && Files.exists(first), "version collision");
        require(Files.readString(draft).equals("draft") && Files.readString(save).equals("save")
                && Files.readString(orphan).equals("stale"), "touched unrelated data");
    }

    private static void concurrent(Path root) throws Exception {
        Fixture source = fixture(FILE, "first");
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        try {
            java.util.concurrent.Callable<Path> open = () -> {
                ready.countDown();
                require(ready.await(10, TimeUnit.SECONDS), "concurrent open did not start");
                return OverworldPack.install(root, source);
            };
            var a = pool.submit(open);
            var b = pool.submit(open);
            require(a.get(30, TimeUnit.SECONDS).equals(b.get(30, TimeUnit.SECONDS)), "divergent installs");
            try (var entries = Files.list(root.resolve("overworld-4024"))) {
                require(entries.count() == 1, "left duplicate installs");
            }
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "installer workers did not terminate");
        }
    }

    /** Simulate another process publishing between slot selection and our rename. */
    private static void winner(Path root) throws Exception {
        Fixture source = fixture(FILE, "first");
        Path cache = root.resolve("overworld-4024");
        Path winner = cache.resolve(source.digest()).resolve("overworld");
        Path marker = winner.getParent().resolve("owner");
        Path result = OverworldPack.install(root, name -> {
            if (name.endsWith(".zip")) {
                Files.createDirectories(winner.resolve("dimensions"));
                Files.createDirectories(winner.resolve("biomes"));
                Files.writeString(winner.resolve(DIMENSION), "{}");
                Files.writeString(winner.resolve(FILE), "first");
                Files.writeString(marker, "other process");
            }
            return source.open(name);
        });
        require(result.equals(winner) && Files.exists(marker), "concurrent winner was replaced");
        try (var entries = Files.list(cache)) {
            require(entries.count() == 1, "losing stage not removed");
        }
    }

    private static void reject(Path root, OverworldPack.Resources source) {
        try {
            OverworldPack.install(root, source);
            throw new AssertionError("Accepted invalid resources");
        } catch (IOException expected) {
            // A failed attempt must leave the next open free to retry.
        }
    }

    private record Fixture(byte[] zip, String digest) implements OverworldPack.Resources {
        @Override
        public InputStream open(String name) throws IOException {
            if (name.equals(RESOURCE + ".zip")) return new ByteArrayInputStream(zip);
            if (name.equals(RESOURCE + ".sha256")) {
                return new ByteArrayInputStream((digest + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            throw new IOException("Unexpected resource " + name);
        }
    }

    private static Fixture fixture(String name, String body) throws Exception {
        var data = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(data)) {
            zip.putNextEntry(new ZipEntry(DIMENSION));
            zip.write("{}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(name));
            zip.write(body.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] bytes = data.toByteArray();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return new Fixture(bytes, digest);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
