package art.arcane.iris.studio.editor;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.world.lifecycle.LifecycleOperationCoordinator;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Stop between real LivePackUpdate writes and UnfinishedChange.end. Recovery owns the leftovers. */
public final class InterruptedStudioApply {
    private InterruptedStudioApply() {}

    public static void leave(Path project, boolean incomplete) throws IOException {
        var pack = EditorSnapshot.find(project.getParent(), "auram").orElseThrow();
        replace(pack, Files.createTempDirectory(project.getParent(), ".studio-ready-"), incomplete);
    }

    /** Keep the actual reversible file operation and its mutation lease live across Studio close. */
    public static void rollback(Path project, CountDownLatch written, CountDownLatch resume) throws IOException {
        var pack = EditorSnapshot.find(project.getParent(), "auram").orElseThrow();
        try (var lease = LifecycleOperationCoordinator.get().acquire(LifecycleOperationCoordinator.Domain.PACK_MUTATION,
                LifecycleOperationCoordinator.OperationKind.PACK_PUBLISH, pack.key())) {
            Path stage = Files.createTempDirectory(project.getParent(), ".studio-ready-");
            var update = replace(pack, stage, true);
            try {
                written.countDown();
                if (!resume.await(30, TimeUnit.SECONDS)) throw new AssertionError("rollback did not resume");
            } catch (InterruptedException interrupted) {
                throw new AssertionError("rollback interrupted", interrupted);
            } finally {
                if (!update.restore()) throw new AssertionError("incomplete Studio rollback");
                UnfinishedChange.end(pack);
                update.discard();
                AtomicDirectoryPublisher.deleteTree(stage);
            }
        }
    }

    private static LivePackUpdate replace(EditorSnapshot pack, Path stage, boolean incomplete) throws IOException {
        Path backup = PackBackups.next(pack);
        var update = new LivePackUpdate(pack.root(), stage, backup);
        String changed = incomplete ? "biomes/downs.json" : pack.dimension();
        var json = JsonParser.parseString(Files.readString(pack.root().resolve(changed))).getAsJsonObject();
        json.addProperty("name", "Interrupted Studio edit");
        Files.createDirectories(stage.resolve(changed).getParent());
        Files.writeString(stage.resolve(changed), json.toString());
        update.backUp();
        UnfinishedChange.begin(pack, backup, incomplete ? Set.of(changed, pack.dimension()) : Set.of(changed));
        update.replace(changed);
        if (incomplete) update.delete(pack.dimension());
        return update;
    }
}
