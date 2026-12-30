package art.arcane.iris.auram.studio;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** A persistent Studio project, independent of the pack a running world reads. */
public final class StudioWorkspace {
    // Keep the authoring surface aligned with core's package-private EditorSnapshot.include.
    private static final Set<String> JSON = Set.of("biomes", "caves", "expressions", "procedural", "loot",
            "dimensions", "entities", "blocks", "structures", "generators", "image-maps", "spawners",
            "regions", "markers", "doors", "snippet");

    private StudioWorkspace() {}

    /** Only explicit Studio opens call this. Serialize first publication across concurrent commands. */
    public static synchronized Path open(Path studioRoot, Path sourcePack) throws IOException {
        Path source = sourcePack.toAbsolutePath().normalize();
        Path studio = studioRoot.toAbsolutePath().normalize();
        if (source.getFileName() == null || !source.getFileName().toString().matches("[a-z0-9_-]{1,64}")) {
            throw new IOException("Invalid Studio pack folder: " + source);
        }
        String key = source.getFileName().toString();
        Path packs = studio.resolve("packs");
        Path project = packs.resolve(key);
        checkLocation(source, studio);
        checkLocation(studio, source);
        if (directory(packs) && directory(project)) {
            // A draft may be incomplete or invalid. Its files belong to the author now.
            visitProject(project, null);
            return project;
        }

        Files.createDirectories(packs);
        Path stage = Files.createTempDirectory(packs, ".studio-");
        try {
            visitProject(source, stage);
            Path dimension = Path.of("dimensions", key + ".json");
            if (!Files.isRegularFile(stage.resolve(dimension), NOFOLLOW_LINKS)) {
                throw new IOException("Missing Studio dimension: " + source.resolve(dimension));
            }
            // ATOMIC_MOVE can replace an empty directory on Unix. Check again after the long copy.
            if (directory(project)) throw new FileAlreadyExistsException(project.toString());
            return Files.move(stage, project, ATOMIC_MOVE);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                deleteStage(stage);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void checkLocation(Path path, Path other) throws IOException {
        if (path.startsWith(other)) throw new IOException("Overlapping Studio and source paths: " + path);
        boolean otherExists = Files.exists(other, NOFOLLOW_LINKS);
        for (Path parent = path; parent != null; parent = parent.getParent()) {
            // macOS exposes temporary storage through /var and /tmp.
            if (!parent.equals(path) && (parent.equals(Path.of("/var")) || parent.equals(Path.of("/tmp")))
                    && Files.isSymbolicLink(parent) && parent.toRealPath().equals(Path.of("/private").resolve(parent.getFileName()))) {
                continue;
            }
            if (directory(parent) && otherExists && Files.isSameFile(parent, other)) {
                throw new IOException("Overlapping Studio and source paths: " + parent);
            }
        }
    }

    private static boolean directory(Path path) throws IOException {
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException("Expected a directory without links: " + path);
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    /** A null destination checks links in an existing project without reading or changing file contents. */
    private static void visitProject(Path root, Path destination) throws IOException {
        boolean unix = root.getFileSystem().supportedFileAttributeViews().contains("unix");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile() || (unix && (int) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) != 1)) {
                    throw new IOException("Unsafe link or special file in Studio pack: " + file);
                }
                if (destination != null) {
                    Path relative = root.relativize(file);
                    if (resource(relative)) {
                        Path copy = destination.resolve(relative);
                        Files.createDirectories(copy.getParent());
                        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                            Files.copy(input, copy);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean resource(Path relative) {
        if (relative.getNameCount() < 2) return false;
        for (Path part : relative) {
            if (part.toString().startsWith(".")) return false;
        }
        String name = relative.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.startsWith("service-account") || name.contains("firebase-adminsdk")) return false;
        String folder = relative.getName(0).toString();
        return switch (folder) {
            case "objects" -> name.endsWith(".iob");
            case "images" -> name.endsWith(".png");
            default -> JSON.contains(folder) && name.endsWith(".json");
        };
    }

    private static void deleteStage(Path stage) throws IOException {
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
