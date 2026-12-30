package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import art.arcane.iris.world.history.GenerationPackRepository;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** Applied Studio inputs live under the owner. Generated worlds depend only on their local epoch. */
public final class StudioExports {
    static final String KEY = "overworld";
    static final int VERSION = 2;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    private StudioExports() {}

    /** The seed describes the preview. A new world's seed is chosen independently. */
    public record Export(String revision, String fingerprint, long seed) {}

    /** Synchronous disk verification. Call off the render thread. No files are created by discovery. */
    public static List<Export> list(Path irisRoot, UUID owner) throws IOException {
        Path exports;
        try {
            exports = StudioExportFiles.directory(home(irisRoot, owner).resolve("exports"));
        } catch (NoSuchFileException absent) {
            return List.of();
        }
        List<Export> available = new ArrayList<>();
        IOException unavailable = null;
        try (var entries = Files.newDirectoryStream(exports)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!DIGEST.matcher(name).matches()) continue;
                try {
                    available.add(read(entry, owner, name));
                } catch (IOException invalid) {
                    // One damaged export must not hide independent, verified choices.
                    unavailable = invalid;
                }
            }
        } catch (DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        if (available.isEmpty() && unavailable != null) throw unavailable;
        available.sort(Comparator.comparing(Export::fingerprint));
        return List.copyOf(available);
    }

    /**
     * The caller supplies both identities from the same successful, authorized preview and
     * checks the biome projection. A stale workspace or an incomplete copy cannot replace it.
     */
    public static Export create(Path irisRoot, UUID owner, Path project, String revision,
                                String fingerprint, long seed) throws IOException {
        return create(irisRoot, owner, project, revision, fingerprint, seed, () -> true);
    }

    /** The editor session rechecks its live owner and preview after capture, right before publication. */
    public static Export create(Path irisRoot, UUID owner, Path project, String revision,
                                String fingerprint, long seed, BooleanSupplier authorized) throws IOException {
        checkDigest(revision, "revision");
        checkDigest(fingerprint, "fingerprint");
        Path studio = home(irisRoot, owner);
        Path expected = StudioExportFiles.directory(studio.resolve("packs").resolve(KEY));
        if (!expected.equals(StudioExportFiles.directory(project))) {
            throw new IOException("Expected the owner's Studio Overworld project");
        }
        Export selected = new Export(revision, fingerprint, seed);
        verify(expected, selected);

        Path exports = studio.resolve("exports");
        try {
            Files.createDirectory(exports);
        } catch (FileAlreadyExistsException exists) {
            // A concurrent export can create this parent. Validate the actual directory below.
        }
        exports = StudioExportFiles.directory(exports);
        Path target = exports.resolve(fingerprint);
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            Export prior = reuse(target, owner, selected);
            if (!authorized.getAsBoolean()) throw new IOException("Studio export cancelled.");
            return prior;
        }

        Path stage = Files.createTempDirectory(exports, ".export-");
        try {
            // The same authoring filter excludes credentials, hidden caches and non-pack files.
            // Verify G as well as R so that losing any generation input aborts publication.
            Path copied = StudioWorkspace.open(stage, expected);
            Path pack = Files.move(copied, stage.resolve(KEY));
            Files.delete(stage.resolve("packs"));
            verify(pack, selected);
            StudioExportFiles.writeManifest(stage, owner, selected);
            verify(expected, selected);
            if (!authorized.getAsBoolean()) throw new IOException("Studio export cancelled.");
            // Same-parent atomic rename is required. Never merge into an existing slot.
            if (Files.exists(target, NOFOLLOW_LINKS)) return reuse(target, owner, selected);
            try {
                Files.move(stage, target, ATOMIC_MOVE);
            } catch (IOException race) {
                if (!Files.exists(target, NOFOLLOW_LINKS)) throw race;
                return reuse(target, owner, selected);
            }
            stage = null;
            return selected;
        } finally {
            if (stage != null) AtomicDirectoryPublisher.deleteTree(stage);
        }
    }

    /** Only for a new world with an explicit, matching transient owner selection. */
    public static AuramEngine.Pack publish(Path worldRoot, Path irisRoot, UUID owner,
                                           String fingerprint, long seed) throws IOException {
        checkDigest(fingerprint, "fingerprint");
        Path world = StudioExportFiles.directory(worldRoot);
        Path iris = StudioExportFiles.directory(irisRoot);
        if (world.startsWith(iris) || iris.startsWith(world)) {
            throw new IOException("World storage and Studio inputs overlap");
        }
        Path slot = home(iris, owner).resolve("exports").resolve(fingerprint);
        read(slot, owner, fingerprint);
        var repository = new GenerationPackRepository(world);
        repository.publish(fingerprint, fingerprint, VERSION, slot.resolve(KEY));
        return require(world, fingerprint, seed);
    }

    /** An existing selection can never bootstrap itself from the workspace or an owner export. */
    public static AuramEngine.Pack require(Path worldRoot, String fingerprint, long seed) throws IOException {
        checkDigest(fingerprint, "fingerprint");
        var repository = new GenerationPackRepository(StudioExportFiles.directory(worldRoot));
        Path pack = repository.requireExactPack(fingerprint, fingerprint, VERSION);
        StudioExportFiles.checkPack(pack);
        return new AuramEngine.Pack(pack, KEY, seed, -64, 1088, 1088, 62);
    }

    private static Path home(Path irisRoot, UUID owner) throws IOException {
        if (owner == null) throw new IOException("Missing Studio owner");
        return StudioExportFiles.directory(irisRoot.resolve("studio").resolve(owner.toString()));
    }

    private static Export reuse(Path target, UUID owner, Export selected) throws IOException {
        Export prior = read(target, owner, selected.fingerprint());
        if (!prior.revision().equals(selected.revision())) throw new IOException("Studio export revision conflict");
        return prior;
    }

    private static Export read(Path slot, UUID owner, String fingerprint) throws IOException {
        Path directory = StudioExportFiles.directory(slot);
        Export value = StudioExportFiles.readManifest(directory, owner, fingerprint);
        verify(directory.resolve(KEY), value);
        return value;
    }

    private static void verify(Path pack, Export value) throws IOException {
        StudioExportFiles.checkPack(pack);
        if (!value.revision().equals(StudioPreviewRevision.read(pack))) {
            throw new IOException("Studio project does not match the applied revision " + value.revision());
        }
        if (!value.fingerprint().equals(GenerationPackFingerprint.compute(pack, VERSION))) {
            throw new IOException("Studio generation inputs do not match preview " + value.fingerprint());
        }
    }

    static void checkDigest(String value, String field) throws IOException {
        if (value == null || !DIGEST.matcher(value).matches()) throw new IOException("Invalid Studio " + field);
    }
}
