package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import art.arcane.iris.world.history.GenerationPackRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Standalone Java 17. The optional argument is an extracted, adapted source directory named overworld. */
public final class StudioExportsSmoke {
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final String DIMENSION = """
            {"mode":{"type":"OVERWORLD"},"version":4024,"environment":"NORMAL",
             "dimensionHeight":{"min":-64,"max":1024},"logicalHeight":1088,"fluidHeight":62}
            """;
    private static final String PROFILE = "biomes/ocean/dark-depth-ocean.json";
    private static final long SEED = 104729L;

    private StudioExportsSmoke() {}

    public static void main(String[] args) throws IOException {
        Path root = Files.createTempDirectory("iris-studio-exports-").toRealPath();
        try {
            isolation(root.resolve("isolated"));
            failures(root.resolve("failures"));
            tampering(root.resolve("tamper"));
            if (args.length == 1) adapted(root.resolve("actual"), Path.of(args[0]));
            System.out.println("PASS StudioExports owner isolation, revision, checksum, failed capture and reopen");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static Path fixture(Path iris, UUID owner) throws IOException {
        Path pack = iris.resolve("studio").resolve(owner.toString()).resolve("packs/overworld");
        Files.createDirectories(pack.resolve("dimensions"));
        Files.writeString(pack.resolve("dimensions/overworld.json"), DIMENSION);
        Files.createDirectories(pack.resolve("biomes/ocean"));
        Files.writeString(pack.resolve(PROFILE), "{\"name\":\"Deep\"}");
        Files.createDirectories(pack.resolve("objects"));
        Files.write(pack.resolve("objects/rock.iob"), new byte[]{0, 1, -1, 42});
        return pack;
    }

    private static StudioExports.Export capture(Path iris, Path project, long seed) throws IOException {
        return StudioExports.create(iris, OWNER, project, StudioPreviewRevision.read(project), hash(project), seed);
    }

    private static String hash(Path project) throws IOException {
        return GenerationPackFingerprint.compute(project, 2);
    }

    private static Path exports(Path iris, UUID owner) {
        return iris.resolve("studio").resolve(owner.toString()).resolve("exports");
    }

    private static void isolation(Path root) throws IOException {
        Path iris = root.resolve("iris");
        check(StudioExports.list(iris, OWNER).isEmpty() && !Files.exists(iris), "list created an owner");
        Path project = fixture(iris, OWNER);
        Path profile = project.resolve(PROFILE);
        Files.createDirectories(project.resolve(".iris"));
        Files.writeString(project.resolve(".iris/structure-index.json"), "{}");
        var a = capture(iris, project, Long.MIN_VALUE);
        check(capture(iris, project, SEED).equals(a), "repeat changed the first preview seed");
        Path first = exports(iris, OWNER).resolve(a.fingerprint()).resolve("overworld");
        check(!Files.exists(first.resolve(".iris")), "copied private cache");
        check(!Files.isSameFile(profile, first.resolve(PROFILE)), "export aliases workspace");
        check(Files.mismatch(first.resolve("objects/rock.iob"), project.resolve("objects/rock.iob")) == -1,
                "binary input changed");

        Files.writeString(profile, "{\"name\":\"Reef\"}");
        String revisionB = StudioPreviewRevision.read(project);
        String fingerprintB = hash(project);
        refuse(() -> StudioExports.create(iris, OWNER, project, a.revision(), fingerprintB, SEED));
        refuse(() -> StudioExports.create(iris, OWNER, project, revisionB, a.fingerprint(), SEED));
        var b = capture(iris, project, Long.MAX_VALUE);
        check(!b.revision().equals(a.revision()) && !b.fingerprint().equals(a.fingerprint()), "same revision");
        List<StudioExports.Export> sorted = List.of(a, b).stream()
                .sorted(Comparator.comparing(StudioExports.Export::fingerprint)).toList();
        Files.createDirectory(exports(iris, OWNER).resolve(".export-incomplete"));
        check(StudioExports.list(iris, OWNER).equals(sorted), "wrong order or incomplete stage listed");
        check(StudioExports.list(iris, OTHER).isEmpty(), "foreign export listed");

        Path peer = exports(iris, OWNER).resolve(b.fingerprint()).resolve("manifest.json");
        String receipt = Files.readString(peer);
        Files.writeString(peer, receipt.replace(Long.toString(Long.MAX_VALUE), "123"));
        check(StudioExports.list(iris, OWNER).equals(List.of(a)), "corrupt metadata hid the valid export");
        Files.writeString(peer, receipt);
        Path world = Files.createDirectory(root.resolve("new-world"));
        refuse(() -> StudioExports.require(world, a.fingerprint(), SEED));
        refuse(() -> StudioExports.publish(world, iris, OTHER, a.fingerprint(), SEED));
        check(!Files.exists(world.resolve("iris")), "read or foreign selection wrote to save");
        // Choose A after B exists. The live seed is independent of both preview seeds.
        AuramEngine.Pack pinned = StudioExports.publish(world, iris, OWNER, a.fingerprint(), SEED);
        check(pinned.equals(new AuramEngine.Pack(new GenerationPackRepository(world).packRoot(a.fingerprint()),
                "overworld", SEED, -64, 1088, 1088, 62)), "incorrect save layout");
        check(!Files.isSameFile(first.resolve(PROFILE), pinned.directory().resolve(PROFILE)), "save aliases export");
        check(Files.mismatch(first.resolve(PROFILE), pinned.directory().resolve(PROFILE)) == -1, "latest won");
        refuse(() -> StudioExports.require(world, b.fingerprint(), SEED));
        AtomicDirectoryPublisher.deleteTree(iris);
        check(StudioExports.require(world, a.fingerprint(), SEED).equals(pinned), "reopen needs owner");
        check(!Files.exists(iris), "reopen recreated the owner's workspace");
        Files.writeString(pinned.directory().resolve(PROFILE), "{}");
        refuse(() -> StudioExports.require(world, a.fingerprint(), SEED));
        check(Files.readString(pinned.directory().resolve(PROFILE)).equals("{}"), "reopen patched tampered save");
    }

    private static void failures(Path root) throws IOException {
        Path iris = root.resolve("iris");
        Path pack = fixture(iris, OWNER);
        Path other = fixture(iris, OTHER);
        String revision = StudioPreviewRevision.read(pack);
        String fingerprint = hash(pack);
        refuse(() -> StudioExports.create(iris, OWNER, other, revision, fingerprint, SEED));
        refuse(() -> StudioExports.create(iris, OWNER, pack, "../", fingerprint, SEED));
        refuse(() -> StudioExports.create(iris, OWNER, pack, revision, "A".repeat(64), SEED));
        refuse(() -> StudioExports.require(root, "../" + fingerprint, SEED));
        Path dimension = pack.resolve("dimensions/overworld.json");
        for (String field : List.of("4024", "1088", "-64", "1024", "62")) {
            Files.writeString(dimension, DIMENSION.replace(field, "0"));
            refuse(() -> capture(iris, pack, SEED));
        }
        Files.writeString(dimension, DIMENSION);
        // This file affects G but is absent from Studio's authoring view. The stage cannot silently lose it.
        Path extra = Files.writeString(pack.resolve("outside.txt"), "unexpected input");
        check(revision.equals(StudioPreviewRevision.read(pack)) && !fingerprint.equals(hash(pack)), "bad fixture");
        refuse(() -> capture(iris, pack, SEED));
        try (var entries = Files.list(exports(iris, OWNER))) {
            check(entries.findAny().isEmpty(), "failed capture left a stage or a published export");
        }
        Files.delete(extra);
        Path link = pack.resolve("biomes/alias.json");
        Files.createSymbolicLink(link, other.resolve(PROFILE));
        refuse(() -> StudioExports.create(iris, OWNER, pack, revision, fingerprint, SEED));
        Files.delete(link);
        if (pack.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            Files.createLink(link, other.resolve(PROFILE));
            refuse(() -> capture(iris, pack, SEED));
            Files.delete(link);
        }
        Path alias = Files.createSymbolicLink(root.resolve("alias"), pack);
        refuse(() -> StudioExports.create(iris, OWNER, alias, revision, fingerprint, SEED));
        Path output = exports(iris, OWNER);
        Files.delete(output);
        Files.createSymbolicLink(output, other);
        refuse(() -> capture(iris, pack, SEED));
        Files.delete(output);
        check(capture(iris, pack, SEED).fingerprint().equals(fingerprint), "retry failed");
        refuse(() -> StudioExports.publish(other, iris, OWNER, fingerprint, SEED));
        check(!Files.exists(other.resolve("iris")), "published inside another owner");
    }

    private static void tampering(Path root) throws IOException {
        Path iris = root.resolve("iris");
        Path pack = fixture(iris, OWNER);
        var a = capture(iris, pack, SEED);
        String g = a.fingerprint();
        Path slot = exports(iris, OWNER).resolve(g);
        Path world = Files.createDirectory(root.resolve("world"));
        Path manifest = slot.resolve("manifest.json");
        String original = Files.readString(manifest);
        Files.writeString(manifest, original.replace(OWNER.toString(), OTHER.toString()));
        refuse(() -> StudioExports.publish(world, iris, OWNER, g, SEED));
        Files.writeString(manifest, original.replace(g, "0".repeat(64)));
        refuse(() -> StudioExports.publish(world, iris, OWNER, g, SEED));
        Files.writeString(manifest, original);
        Path profile = slot.resolve("overworld").resolve(PROFILE);
        Files.writeString(profile, "{}");
        refuse(() -> StudioExports.list(iris, OWNER));
        refuse(() -> capture(iris, pack, SEED));
        refuse(() -> StudioExports.publish(world, iris, OWNER, g, SEED));
        check(!Files.exists(world.resolve("iris")) && Files.readString(profile).equals("{}"), "export repaired");
        Files.writeString(profile, Files.readString(pack.resolve(PROFILE)));
        Path saved = StudioExports.publish(world, iris, OWNER, g, SEED).directory();
        Files.delete(saved.resolve(PROFILE));
        refuse(() -> StudioExports.require(world, g, SEED));
        refuse(() -> StudioExports.publish(world, iris, OWNER, g, SEED));
        check(!Files.exists(saved.resolve(PROFILE)), "republished over an incomplete epoch");
    }

    private static void adapted(Path root, Path source) throws IOException {
        Path iris = root.resolve("iris");
        Path project = StudioWorkspace.open(iris.resolve("studio").resolve(OWNER.toString()), source);
        var a = capture(iris, project, SEED);
        Path profile = project.resolve(PROFILE);
        String before = Files.readString(profile);
        String after = before.replace("\"max\": -70,", "\"max\": -38,").replace("\"min\": -80", "\"min\": -48");
        check(!after.equals(before), "missing Dark depths generator");
        Files.writeString(profile, after);
        var b = capture(iris, project, SEED);
        check(!a.fingerprint().equals(b.fingerprint()) && !a.revision().equals(b.revision()), "unchanged pack");
        Path world = Files.createDirectory(root.resolve("world"));
        var pinned = StudioExports.publish(world, iris, OWNER, b.fingerprint(), SEED);
        Files.writeString(profile, before);
        check(StudioExports.require(world, b.fingerprint(), SEED).equals(pinned), "pin lost after restore");
        check(Files.readString(pinned.directory().resolve(PROFILE)).equals(after), "wrong pinned profile");
        System.out.println("Applied 4024 exports " + a + " -> " + b);
    }

    private static void refuse(Action action) throws IOException {
        try {
            action.run();
            throw new AssertionError("Expected Studio storage to reject this operation");
        } catch (IOException expected) {
            // Failed before an unsafe result was returned.
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    @FunctionalInterface
    private interface Action {
        void run() throws IOException;
    }
}
