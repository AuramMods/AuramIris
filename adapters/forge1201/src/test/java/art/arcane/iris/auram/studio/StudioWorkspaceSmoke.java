package art.arcane.iris.auram.studio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;

/** Standalone Java 17 smoke. Uses no game, registry, editor service or installed save. */
public final class StudioWorkspaceSmoke {
    private StudioWorkspaceSmoke() {}

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("iris-workspace-");
        try {
            independentDraft(root);
            failedCopy(root);
            unsafePaths(root);
            concurrentOpen(root);
            System.out.println("PASS StudioWorkspace isolation, draft reuse, resource filtering, retry, links and concurrent open");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static void independentDraft(Path root) throws IOException {
        Path source = pack(root.resolve("game/iris/packs/auram"));
        Path studio = root.resolve("game/iris/studio");
        byte[] binary = {0, 42, -1, -128, 0};
        List<String> resources = List.of("objects/tree/oak.iob", "images/terrain/slope.PNG",
                "snippet/procedural-part/site/wall.json", "generators/group/foo.json");
        for (String file : resources) write(source.resolve(file), binary);
        List<String> ignored = List.of(".iris/structure-index.json", "Schema.json", "files.txt",
                "biomes/.draft/old.json", "biomes/.hidden.json", "biomes/service-account-1.json",
                "biomes/foo-firebase-adminsdk-key.json", "objects/readme.json", "images/x.jpg", "cache/thing.json");
        for (String file : ignored) write(source.resolve(file), binary);

        Path project = StudioWorkspace.open(studio, source);
        require(project.equals(studio.resolve("packs/auram")), "wrong project path");
        for (String file : resources) {
            require(Arrays.equals(binary, Files.readAllBytes(project.resolve(file))), "lost resource " + file);
            require(!Files.isSameFile(source.resolve(file), project.resolve(file)), "shared file " + file);
        }
        for (String file : ignored) require(!Files.exists(project.resolve(file)), "copied metadata " + file);
        Path dimension = project.resolve("dimensions/auram.json");
        Path original = source.resolve("dimensions/auram.json");
        require(Files.mismatch(original, dimension) == -1, "changed dimension");
        Files.writeString(dimension, "{unfinished");
        require(Files.readString(original).equals("{}"), "edited the source");
        Files.writeString(original, "{\"new\":true}");
        Files.delete(project.resolve(resources.get(0)));
        Files.writeString(project.resolve("manual.txt"), "mine");
        write(source.resolve("biomes/new.json"), binary);
        require(StudioWorkspace.open(studio, source).equals(project), "changed project");
        require(Files.readString(dimension).equals("{unfinished"), "overwrote malformed draft");
        require(Files.readString(project.resolve("manual.txt")).equals("mine"), "removed manual file");
        require(!Files.exists(project.resolve(resources.get(0))), "restored a deletion");
        require(!Files.exists(project.resolve("biomes/new.json")), "merged new source into draft");
        require(Files.readString(original).equals("{\"new\":true}"), "rewrote source");
    }

    private static void failedCopy(Path root) throws IOException {
        Path source = root.resolve("input/overworld");
        Path studio = root.resolve("work");
        write(source.resolve("regions/forest.json"), new byte[]{1});
        refuse(studio, source);
        try (var children = Files.list(studio.resolve("packs"))) {
            require(children.findAny().isEmpty(), "failed publication left partial files");
        }
        Path project = StudioWorkspace.open(studio, pack(source));
        require(Files.isRegularFile(project.resolve("regions/forest.json")), "retry did not publish");
        Files.delete(project.resolve("dimensions/overworld.json"));
        StudioWorkspace.open(studio, source);
        require(!Files.exists(project.resolve("dimensions/overworld.json")), "silently repaired existing project");
    }

    private static void unsafePaths(Path root) throws IOException {
        Path source = pack(root.resolve("unsafe/input/auram"));
        Path studio = root.resolve("unsafe/studio");
        Path dimension = source.resolve("dimensions/auram.json");
        refuse(source, source);
        refuse(source.resolve("nested"), source);
        refuse(source.getParent(), source);
        require(!Files.exists(source.resolve("nested")), "created a workspace in the source");
        refuse(studio, pack(root.resolve("unsafe/Bad.Key")));
        Path blocked = root.resolve("blocked/packs/auram");
        write(blocked, new byte[]{7});
        refuse(root.resolve("blocked"), source);
        require(Files.readAllBytes(blocked)[0] == 7, "replaced existing file");

        if (!root.getFileSystem().supportedFileAttributeViews().contains("unix")) return;
        Path link = Files.createSymbolicLink(root.resolve("alias"), source);
        refuse(studio, link);
        refuse(link.resolve("subdirectory"), source);
        Path external = Files.createDirectory(root.resolve("external"));
        Files.createSymbolicLink(studio, external);
        refuse(studio, source);
        Files.delete(studio);
        Files.createDirectory(studio);
        Files.createSymbolicLink(studio.resolve("packs"), external);
        refuse(studio, source);
        Files.delete(studio.resolve("packs"));
        require(!Files.exists(external.resolve("packs")) && !Files.exists(external.resolve("auram")), "followed parent link");

        Path unsafe = source.resolve("alias.json");
        Files.createSymbolicLink(unsafe, dimension);
        refuse(studio, source);
        Files.delete(unsafe);
        Files.createSymbolicLink(unsafe, external);
        refuse(studio, source);
        Files.delete(unsafe);
        Files.createLink(unsafe, dimension);
        refuse(studio, source);
        Files.delete(unsafe);
        Path project = studio.resolve("packs/auram");
        Files.createSymbolicLink(project, source);
        refuse(studio, source);
        Files.delete(project);
        StudioWorkspace.open(studio, source);
        Path draft = project.resolve("link");
        Files.createSymbolicLink(draft, source.resolve("missing"));
        refuse(studio, source);
        Files.delete(draft);
        Files.createLink(draft, dimension);
        refuse(studio, source);
        require(Files.readString(dimension).equals("{}"), "changed linked source");
    }

    private static void concurrentOpen(Path root) throws Exception {
        Path source = pack(root.resolve("concurrent/input/overworld"));
        Path studio = root.resolve("concurrent/studio");
        var workers = Executors.newFixedThreadPool(2);
        try {
            var one = workers.submit(() -> StudioWorkspace.open(studio, source));
            var two = workers.submit(() -> StudioWorkspace.open(studio, source));
            require(one.get().equals(two.get()), "concurrent opens chose different projects");
            require(Files.readString(one.get().resolve("dimensions/overworld.json")).equals("{}"), "incomplete project");
        } finally {
            workers.shutdownNow();
        }
    }

    private static Path pack(Path source) throws IOException {
        Files.createDirectories(source.resolve("dimensions"));
        Files.writeString(source.resolve("dimensions/" + source.getFileName() + ".json"), "{}");
        return source;
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    private static void refuse(Path studio, Path source) {
        try {
            StudioWorkspace.open(studio, source);
            throw new AssertionError("Accepted unsafe or incomplete pack " + source + " in " + studio);
        } catch (IOException expected) {
            // Filesystem errors must be reported to the caller.
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
