package art.arcane.iris.auram.command;

import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercise the command's publication hook against real staged directories, without a server. */
public final class StudioExportGuardSmoke {
    private StudioExportGuardSmoke() {}

    public static void main(String[] args) throws IOException {
        Path root = Files.createTempDirectory("iris-export-command-").toRealPath();
        try {
            UUID owner = UUID.randomUUID();
            Path home = root.resolve("studio").resolve(owner.toString());
            Path project = home.resolve("packs/overworld");
            Files.createDirectories(project.resolve("dimensions"));
            Files.writeString(project.resolve("dimensions/overworld.json"), """
                    {"mode":{"type":"OVERWORLD"},"environment":"NORMAL","version":4024,
                     "dimensionHeight":{"min":-64,"max":1024},"logicalHeight":1088,"fluidHeight":62}
                    """);
            String revision = StudioPreviewRevision.read(project);
            String fingerprint = GenerationPackFingerprint.compute(project, 2);
            Path exports = home.resolve("exports");
            var checked = new AtomicBoolean();
            try {
                StudioExports.create(root, owner, project, revision, fingerprint, 104729, () -> {
                    require(!Files.exists(exports.resolve(fingerprint)), "authorization followed publication");
                    try (var files = Files.list(exports)) {
                        require(files.anyMatch(path -> Files.isRegularFile(path.resolve("manifest.json"))
                                && Files.isRegularFile(path.resolve("overworld/dimensions/overworld.json"))),
                                "owner was checked before the slow copy finished");
                    } catch (IOException failure) {
                        throw new AssertionError(failure);
                    }
                    checked.set(true);
                    return false;
                });
                throw new AssertionError("cancelled publication succeeded");
            } catch (IOException expected) {
                require(checked.get(), "unexpected capture failure");
            }
            try (var files = Files.list(exports)) {
                require(files.findAny().isEmpty(), "cancelled export leaked a staging directory or receipt");
            }
            var saved = StudioExports.create(root, owner, project, revision, fingerprint, 104729, () -> true);
            try {
                StudioExports.create(root, owner, project, revision, fingerprint, -3, () -> false);
                throw new AssertionError("cancelled reuse succeeded");
            } catch (IOException expected) {
                require(StudioExports.list(root, owner).equals(List.of(saved)), "cancel damaged an earlier export");
            }
            Files.writeString(project.resolve("README.md"), "outside R");
            require(revision.equals(StudioPreviewRevision.read(project)), "test did not isolate G");
            try {
                StudioExports.create(root, owner, project, revision, fingerprint, 0, () -> true);
                throw new AssertionError("accepted stale G with current R");
            } catch (IOException expected) {
                require(StudioExports.list(root, owner).equals(List.of(saved)), "stale G changed exports");
            }
            System.out.println("PASS private Studio publication cancellation, immutable reuse and fingerprint drift");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
