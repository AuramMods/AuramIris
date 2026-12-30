package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Real workspace and editor digests with controlled engine failures and generation barriers. */
public final class StudioPreviewSessionSmoke {
    private StudioPreviewSessionSmoke() {}

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("iris-session-test-");
        try {
            Path source = root.resolve("save/iris/packs/auram");
            Files.createDirectories(source.resolve("dimensions"));
            Files.writeString(source.resolve("dimensions/auram.json"), "{}");
            Path project = StudioWorkspace.open(root.resolve("studio"), source);
            diagnostics();
            replacement(project);
            identities(project);
            cancelledReload(project);
            shutdown(project);
            stopDuringOpen(project);
            require(Files.readString(source.resolve("dimensions/auram.json")).equals("{}"), "source changed");
            System.out.println("PASS Studio preview revisions, snapshot rollback, bounded work, signed chunks and close");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static void diagnostics() {
        var failure = new IllegalStateException("private grant", new IOException("private draft"));
        failure.addSuppressed(new UnsupportedOperationException("private listener"));
        String report = StudioShutdown.diagnostic(failure, 0);
        require(report.contains("IllegalStateException") && report.contains("IOException")
                && report.contains("UnsupportedOperationException") && !report.contains("private"),
                "close diagnostics lost a cause or exposed private data");
    }

    private static void replacement(Path project) throws Exception {
        Path dimension = project.resolve("dimensions/auram.json");
        String first = StudioPreviewRevision.read(project);
        Probe probe = new Probe();
        var session = new StudioPreviewSession(project, probe);
        try (session) {
            refused(session.generate(first, 0, 0), IllegalStateException.class);
            await(session.reload(first));
            await(session.reload());
            require(first.equals(session.revision()) && probe.storage.size() == 1, "duplicate snapshot");
            Path original = probe.storage.get(0);
            require(!original.startsWith(project), "world storage overlaps authoring files");

            Files.writeString(dimension, "{\"version\":2}");
            String second = StudioPreviewRevision.read(project);
            refused(session.reload(first), IOException.class);
            require(probe.storage.size() == 1, "opened a stale revision");
            probe.failOpen = true;
            refused(session.reload(second), IOException.class);
            require(Files.isDirectory(original) && Files.notExists(probe.storage.get(1)), "failed open leaked");
            refused(session.generate(second, 1, 1), IllegalStateException.class);
            await(session.generate(first, -17, 23));
            require(probe.calls.equals(List.of("1:-17,23")), "prior engine lost or coordinates changed");

            probe.drift = dimension;
            refused(session.reload(second), IOException.class);
            require(first.equals(session.revision()) && Files.notExists(probe.storage.get(2)), "drift published");
            require(probe.closed.equals(List.of(3)), "discarded candidate left open");
            String third = StudioPreviewRevision.read(project);
            var replacement = session.reload(third);
            var stale = session.generate(first, 12, 15);
            await(replacement);
            refused(stale, IllegalStateException.class);
            require(third.equals(session.revision()) && Files.notExists(original), "old world survived swap");
            await(session.generate(third, 9, -45));
            require(probe.calls.equals(List.of("1:-17,23", "4:9,-45")), "wrong engine or stale work");
            require(probe.closed.equals(List.of(3, 1)), "incorrect retirement");
        }
        session.close();
        require(probe.closed.equals(List.of(3, 1, 4)), "double close or engine leak");
        require(probe.storage.stream().noneMatch(Files::exists), "storage leaked");
        refused(session.reload(), RejectedExecutionException.class);
        refused(session.generate(first, -1, -1), RejectedExecutionException.class);
    }

    private static void identities(Path project) throws Exception {
        Probe probe = new Probe();
        probe.inputs = project;
        Path extra = project.resolve("README.md");
        var session = new StudioPreviewSession(project, probe);
        try (session) {
            await(session.reload());
            var first = session.exportable();
            require(first != null && first.revision().equals(StudioPreviewRevision.read(project))
                    && first.fingerprint().equals(GenerationPackFingerprint.compute(project, 2)), "initial R/G");
            Files.writeString(extra, "generation input outside the editor manifest");
            String fingerprint = GenerationPackFingerprint.compute(project, 2);
            require(first.revision().equals(StudioPreviewRevision.read(project))
                    && !first.fingerprint().equals(fingerprint), "expected G-only drift");
            require(first == session.exportable(), "preview identity followed the draft");
            await(session.reload());
            var next = session.exportable();
            require(next != null && next.revision().equals(first.revision()) && next.fingerprint().equals(fingerprint)
                    && probe.storage.size() == 2, "reused a stale engine for matching R");
            refused(session.reload("wrong"), IOException.class);
            require(session.exportable() == null && next.revision().equals(session.revision()), "failed reload exported");
            await(session.reload());
            require(next.equals(session.exportable()) && next != session.exportable(), "reused permission after reload");
        } finally {
            Files.deleteIfExists(extra);
        }
        require(session.exportable() == null, "closed preview exported");
    }

    private static void cancelledReload(Path project) throws Exception {
        Probe probe = new Probe();
        probe.inputs = project;
        probe.block = true;
        try (var session = new StudioPreviewSession(project, probe)) {
            await(session.reload());
            String revision = session.revision();
            var running = session.generate(revision, 0, 0);
            try {
                require(probe.entered.await(10, TimeUnit.SECONDS), "generation did not block");
                var reload = session.reload();
                require(session.exportable() == null, "pending refresh authorized export");
                require(reload.cancel(false), "queued reload completed too early");
            } finally {
                probe.release.countDown();
            }
            await(running);
            await(session.generate(revision, 0, 0));
            require(session.exportable() == null, "cancelled reload authorized export");
        }
    }

    private static void shutdown(Path project) throws Exception {
        Probe probe = new Probe();
        probe.inputs = project;
        probe.block = true;
        probe.failClose = true;
        var session = new StudioPreviewSession(project, probe);
        try {
            await(session.reload());
            String revision = session.revision();
            var running = session.generate(revision, -1, -2);
            require(probe.entered.await(10, TimeUnit.SECONDS), "generator never started");
            var pending = new ArrayList<CompletableFuture<AuramEngine.Terrain>>();
            for (int i = 0; i < StudioPreviewSession.MAX_PENDING - 1; i++) {
                pending.add(session.generate(revision, i, i));
            }
            require(session.exportable() != null, "ready snapshot missing");
            var reload = session.reload(revision);
            refused(session.generate(revision, 999, 999), RejectedExecutionException.class);
            refused(session.reload(), RejectedExecutionException.class);
            require(session.exportable() == null, "rejected reload exported");
            session.requestStop();
            session.requestStop();
            require(probe.stop.getCount() == 0 && session.revision() == null, "missed prompt engine stop");
            var closing = CompletableFuture.runAsync(session::close);
            for (var queued : pending) refused(queued, RejectedExecutionException.class);
            refused(reload, RejectedExecutionException.class);
            refused(session.generate(revision, 1, 2), RejectedExecutionException.class);
            require(!closing.isDone() && !running.isDone() && Files.isDirectory(probe.storage.get(0)),
                    "released in-flight work on stop signal");
            probe.release.countDown();
            refused(running, RejectedExecutionException.class);
            refused(closing, IllegalStateException.class);
            require(Files.isDirectory(probe.storage.get(0)), "storage deleted after failed close");
            require(probe.calls.equals(List.of("1:-1,-2")), "queued command ran after shutdown");
        } finally {
            probe.release.countDown();
            session.close();
        }
        require(probe.closed.equals(List.of(1)) && Files.notExists(probe.storage.get(0)), "retry did not release");
    }

    private static void stopDuringOpen(Path project) throws Exception {
        Probe probe = new Probe();
        probe.pauseOpen = true;
        try (var session = new StudioPreviewSession(project, probe)) {
            var initial = session.reload();
            try {
                require(probe.entered.await(10, TimeUnit.SECONDS), "engine did not begin to open");
                session.requestStop();
                refused(session.reload(), RejectedExecutionException.class);
                require(session.revision() == null && session.exportable() == null, "published a partial engine");
            } finally {
                probe.release.countDown();
            }
            refused(initial, RejectedExecutionException.class);
            require(probe.stop.getCount() == 0 && probe.closed.equals(List.of(1))
                    && Files.notExists(probe.storage.get(0)), "late candidate was not stopped and discarded");
        }
    }

    private static final class Probe implements StudioPreviewSession.Opener {
        final Thread owner = Thread.currentThread();
        final List<Path> storage = new ArrayList<>();
        final List<Integer> closed = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        final CountDownLatch stop = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Thread worker;
        Path inputs;
        Path drift;
        boolean failOpen;
        boolean pauseOpen;
        boolean block;
        boolean failClose;

        @Override
        public StudioPreviewSession.Preview open(Path root) throws IOException {
            if (worker == null) worker = Thread.currentThread();
            require(worker != owner && Thread.currentThread() == worker, "opened on wrong thread");
            require(!storage.contains(root), "reused storage");
            storage.add(root);
            int id = storage.size();
            Files.writeString(root.resolve("world"), "private");
            if (pauseOpen) {
                entered.countDown();
                try {
                    require(release.await(20, TimeUnit.SECONDS), "candidate did not drain");
                } catch (InterruptedException interrupted) {
                    throw new AssertionError("candidate interrupted", interrupted);
                }
            }
            if (failOpen) {
                failOpen = false;
                throw new IOException("test snapshot failure");
            }
            if (drift != null) {
                Files.writeString(drift, "{\"version\":3}");
                drift = null;
            }
            String fingerprint = inputs == null ? null : GenerationPackFingerprint.compute(inputs, 2);
            return new StudioPreviewSession.Preview() {
                @Override public String generationPackFingerprint() { return fingerprint; }
                @Override public void requestStop() {
                    require(stop.getCount() != 0, "duplicate stop signal");
                    stop.countDown();
                }

                @Override
                public AuramEngine.Terrain generate(int x, int z) {
                    require(Thread.currentThread() == worker && !closed.contains(id), "wrong generation lifetime");
                    calls.add(id + ":" + x + "," + z);
                    entered.countDown();
                    try {
                        if (block) require(release.await(20, TimeUnit.SECONDS), "chunk did not drain");
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError("active generation was interrupted", interrupted);
                    }
                    // This probe checks scheduling. StudioPreviewEngineSmoke checks actual terrain.
                    return null;
                }

                @Override
                public void close() {
                    require(!block || release.getCount() == 0, "closed during generation");
                    if (failClose) {
                        failClose = false;
                        throw new IllegalStateException("test incomplete drain");
                    }
                    closed.add(id);
                }
            };
        }
    }

    private static void await(CompletableFuture<?> future) throws Exception {
        future.get(15, TimeUnit.SECONDS);
    }

    private static void refused(CompletableFuture<?> future, Class<? extends Throwable> expected) throws Exception {
        try {
            await(future);
            throw new AssertionError("expected " + expected.getName());
        } catch (ExecutionException failure) {
            if (!expected.isInstance(failure.getCause())) throw failure;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
