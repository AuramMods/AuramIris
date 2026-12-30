package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.InterruptedStudioApply;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import com.google.gson.JsonParser;
import net.minecraft.core.RegistryAccess;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static art.arcane.iris.auram.studio.StudioEditorSmoke.FILE;
import static art.arcane.iris.auram.studio.StudioEditorSmoke.SITE;

/** Runs inside StudioEditorSmoke after its gameplay engine releases Forge, as on Normal. */
final class StudioEditorLifecycleSmoke {
    private final StudioEditorSmoke client = new StudioEditorSmoke();
    private final StudioEditorService.Owner owner =
            new StudioEditorService.Owner(UUID.randomUUID(), "Author", () -> true);
    private final Path root;
    private final AuramEngine.Pack source;
    private final RegistryAccess access;

    private StudioEditorLifecycleSmoke(Path root, Path pack, RegistryAccess access) {
        this.root = root;
        this.source = new AuramEngine.Pack(pack, "auram", 123456789L, -64, 384, 384, 62);
        this.access = access;
    }

    static void run(Path world, Path pack, RegistryAccess access) throws Exception {
        require(!IrisPlatforms.isBound(), "Normal fixture started with a platform");
        String original = StudioPreviewRevision.read(pack);
        var smoke = new StudioEditorLifecycleSmoke(world.resolve("normal-studio"), pack, access);
        smoke.failedOpen();
        smoke.disconnectDuringOpen();
        smoke.repairAndRecover();
        smoke.activeWrite();
        smoke.retryDrain();
        StudioPreviewRouteSmoke.busy(smoke.owner, smoke.root, smoke.source, access);
        require(original.equals(StudioPreviewRevision.read(pack)), "Studio modified its source");
        require(!IrisPlatforms.isBound(), "Normal retained a platform");
    }

    private void open(StudioEditorSession session) throws IOException {
        session.open(owner, root, source, SITE, access, Thread.currentThread());
    }

    private void failedOpen() throws Exception {
        try (var session = new StudioEditorSession()) {
            session.open(owner, root, source, java.net.URI.create("http://0.0.0.0:5173"),
                    access, Thread.currentThread());
            throw new AssertionError("accepted a non-loopback origin");
        } catch (IllegalArgumentException expected) {
            require(!IrisPlatforms.isBound(), "failed startup leaked its lease");
        }
    }

    private void disconnectDuringOpen() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        Thread server = Thread.currentThread();
        var session = new StudioEditorSession((draft, registries, thread) -> {
            entered.countDown();
            try {
                require(resume.await(10, TimeUnit.SECONDS), "revocation waited for startup");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return new StudioPreviewSession(draft.directory(), storage -> {
                throw new AssertionError("started preview after disconnect");
            });
        });
        try (session) {
            var opening = StudioShutdown.async("fixture open", () -> {
                try {
                    session.open(owner, root, source, SITE, access, server);
                    throw new AssertionError("published a session after disconnect");
                } catch (IOException expected) {
                    require(expected.getMessage().contains("disconnected"), "wrong startup failure");
                }
            });
            try {
                require(entered.await(15, TimeUnit.SECONDS), "missing preview factory");
                session.requestStop();
                require(!opening.isDone() && IrisPlatforms.isBound(), "released the lease during startup");
            } finally {
                resume.countDown();
            }
            opening.get(15, TimeUnit.SECONDS);
            require(!IrisPlatforms.isBound(), "abandoned startup retained the platform");
        }
    }

    private void repairAndRecover() throws Exception {
        Path project;
        String fingerprint;
        String broken;
        byte[] valid;
        try (var first = new StudioEditorSession()) {
            open(first);
            first.initialPreview().get(120, TimeUnit.SECONDS);
            project = first.project();
            fingerprint = client.pair(first.editor(), IrisPlatforms.get());
            String working = client.revision();
            require(working.equals(first.preview().revision()), "first preview mismatch");
            valid = client.download();
            var dimension = JsonParser.parseString(new String(valid, StandardCharsets.UTF_8)).getAsJsonObject();
            require(dimension.get("fluidHeight").getAsInt() == 62, "unexpected fixture water");
            dimension.addProperty("fluidHeight", 61);
            var change = client.apply(working, dimension.toString().getBytes(StandardCharsets.UTF_8));
            require(change.getAsJsonArray("hotload").size() > 0, "incompatible water unexpectedly loaded");
            broken = client.revision();
            require(!broken.equals(working) && broken.equals(change.get("revision").getAsString()),
                    "bad layout did not persist");
            require(working.equals(first.preview().revision()), "lost previous good preview");
            StudioPreviewRouteSmoke.refused(client, working, 409, "stale-revision");
            StudioPreviewRouteSmoke.refused(client, broken, 422, "preview-unavailable");
        }
        require(!IrisPlatforms.isBound(), "initial Normal editor leaked its platform");

        String repaired;
        try (var second = new StudioEditorSession()) {
            open(second);
            try {
                second.initialPreview().get(120, TimeUnit.SECONDS);
                throw new AssertionError("accepted water level 61 on reopen");
            } catch (ExecutionException expected) {
                require(expected.getCause().getMessage().contains("water Y 61"), "wrong preview failure");
            }
            require(second.preview().revision() == null && IrisPlatforms.isBound(), "no repair platform");
            require(fingerprint.equals(client.pair(second.editor(), IrisPlatforms.get())), "draft identity lost");
            require(broken.equals(client.revision()), "reopen overwrote the saved layout");
            StudioPreviewRouteSmoke.refused(client, broken, 422, "preview-unavailable");
            var result = client.apply(broken, valid);
            require(result.getAsJsonArray("hotload").size() == 0, "corrected layout did not reload");
            repaired = result.get("revision").getAsString();
            checkTerrain(second, repaired);
            StudioPreviewRouteSmoke.download(client, source, repaired, -168, -256);
        }
        require(!IrisPlatforms.isBound(), "repair retained platform");

        for (boolean incomplete : new boolean[]{false, true}) {
            InterruptedStudioApply.leave(project, incomplete);
            if (incomplete) {
                require(!Files.exists(project.resolve(FILE)), "partial fixture still loadable");
            } else {
                require(!repaired.equals(StudioPreviewRevision.read(project)), "loadable edit was not staged");
            }
            try (var recovered = new StudioEditorSession()) {
                open(recovered);
                recovered.initialPreview().get(120, TimeUnit.SECONDS);
                require(fingerprint.equals(client.pair(recovered.editor(), IrisPlatforms.get())), "recovery changed identity");
                require(!Files.exists(project.resolveSibling(".studio-writing-auram.json")), "write note retained");
                require(Arrays.equals(valid, client.download()), "recovery did not restore the dimension");
                checkTerrain(recovered, repaired);
            }
            require(!IrisPlatforms.isBound(), "recovery leaked platform");
        }
    }

    private void checkTerrain(StudioEditorSession session, String expected) throws Exception {
        String revision = client.revision();
        require(expected.equals(revision) && revision.equals(session.preview().revision()),
                "editor and initial preview disagree");
        var terrain = session.preview().generate(revision, -168, -256).get(120, TimeUnit.SECONDS);
        require(!terrain.biome(0, 64, 0).isBlank(), "preview did not generate Iris terrain");
    }

    private void activeWrite() throws Exception {
        var written = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        try (var session = new StudioEditorSession()) {
            open(session);
            session.initialPreview().get(120, TimeUnit.SECONDS);
            var draft = session.project();
            String original = StudioPreviewRevision.read(draft);
            var writer = StudioShutdown.async("fixture write", () -> {
                try {
                    InterruptedStudioApply.rollback(draft, written, resume);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
            try {
                require(written.await(10, TimeUnit.SECONDS), "write did not reach rollback boundary");
                require(Files.notExists(draft.resolve(FILE)), "fixture did not remove the dimension");
                try {
                    session.close();
                    throw new AssertionError("released the session during an active write");
                } catch (StudioEditorService.ApplyPending expected) {
                    require(IrisPlatforms.isBound() && !writer.isDone(), "lost the Apply lease");
                    try (var files = Files.list(root)) {
                        require(files.anyMatch(path -> path.getFileName().toString().startsWith(".editor-")),
                                "deleted the editor while restoring");
                    }
                }
                try (var replacement = new StudioEditorSession()) {
                    open(replacement);
                    throw new AssertionError("recovery raced an active write");
                } catch (IllegalStateException expected) {
                    require(expected.getMessage().contains("existing Studio session"), "wrong reservation failure");
                }
            } finally {
                resume.countDown();
                writer.get(15, TimeUnit.SECONDS);
            }
            require(original.equals(StudioPreviewRevision.read(draft)), "rollback changed the draft");
        }
        require(!IrisPlatforms.isBound(), "Apply drain retained the lease");
    }

    private void retryDrain() throws Exception {
        AtomicInteger drains = new AtomicInteger();
        var blocked = new IllegalStateException("test incomplete drain");
        try (var site = StudioSite.open(root);
             var session = new StudioEditorSession((pack, registries, server) ->
                new StudioPreviewSession(pack.directory(), storage -> new StudioPreviewSession.Preview() {
                    @Override public AuramEngine.Terrain generate(int x, int z) { throw new AssertionError(); }
                    @Override public void close() {
                        require(IrisPlatforms.isBound(), "released platform before preview");
                        if (drains.incrementAndGet() == 1) throw blocked;
                    }
                }))) {
            var origin = site.origin();
            session.open(owner, root, source, origin, access, Thread.currentThread());
            session.initialPreview().get(120, TimeUnit.SECONDS);
            var editor = session.editor();
            session.requestStop();
            session.disconnect(site);
            StudioSiteStandaloneTest.stopped(origin);
            StudioSiteStandaloneTest.stopped(editor.apiOrigin());
            require(drains.get() == 0 && IrisPlatforms.isBound(), "listener close released the preview");
            try {
                session.close();
                throw new AssertionError("ignored incomplete drain");
            } catch (IllegalStateException failure) {
                require(failure == blocked && IrisPlatforms.isBound(), "lost drain ownership");
            }
            try {
                editor.pairingUrl();
                throw new AssertionError("pairing survived shutdown");
            } catch (IllegalStateException expected) {
                // Link was removed before preview shutdown.
            }
            try (var concurrent = new StudioEditorSession()) {
                open(concurrent);
                throw new AssertionError("opened over undrained preview");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("existing Studio session"), "wrong replacement failure");
            }
        }
        require(drains.get() == 2 && !IrisPlatforms.isBound(), "retry did not finish shutdown");
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
