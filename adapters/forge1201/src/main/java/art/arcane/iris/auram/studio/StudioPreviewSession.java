package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.PackValidator;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import net.minecraft.core.RegistryAccess;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A single authoring project, seed and registry lifetime. Never reloads the gameplay engine. */
public final class StudioPreviewSession implements AutoCloseable {
    static final int MAX_PENDING = 8;

    private final Path project;
    private final Opener opener;
    private volatile Thread workerThread;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING), task -> {
                Thread thread = new Thread(task, "Auram Iris Studio preview");
                thread.setDaemon(true);
                workerThread = thread;
                return thread;
            });

    // One worker owns both slots until close has drained it. Readers only observe immutable identities.
    private volatile Slot active;
    private Slot retired;
    // Admission and publication share this session's short monitor. Never hold it over I/O or drain.
    private Preview opening;
    private final Object closeLock = new Object();
    private CompletableFuture<Void> rejected = CompletableFuture.completedFuture(null);
    private volatile Thread rejectingThread;
    private CompletableFuture<Snapshot> latest;

    /** One successful reload. Two reloads of identical files still have distinct request identities. */
    public record Snapshot(String revision, String fingerprint) {}

    /** A failed or pending Apply must not export the previous engine, even after an on-disk rollback. */
    public synchronized Snapshot exportable() {
        if (worker.isShutdown() || latest == null || !latest.isDone() || latest.isCompletedExceptionally()) return null;
        return latest.getNow(null);
    }

    public StudioPreviewSession(AuramEngine.Pack pack, RegistryAccess access, Thread serverThread) {
        this(pack.directory(), new ForgeOpener(pack, Objects.requireNonNull(access, "registry access"),
                Objects.requireNonNull(serverThread, "server thread")));
    }

    StudioPreviewSession(Path project, Opener opener) {
        this.project = project;
        this.opener = opener;
    }

    /** Current editor revision, or null before a successful open and during shutdown. */
    public String revision() {
        Slot current = active;
        return current == null || worker.isShutdown() ? null : current.revision;
    }

    /** Fits OpenStudios.Studio's callback after the editor has committed the change. */
    public CompletableFuture<Void> reload() {
        return requestReload(null);
    }

    public CompletableFuture<Void> reload(String revision) {
        Objects.requireNonNull(revision, "editor revision");
        return requestReload(revision);
    }

    private synchronized CompletableFuture<Void> requestReload(String expected) {
        latest = submit(() -> {
            replace(expected);
            Slot loaded = active;
            return loaded.fingerprint == null ? null : new Snapshot(loaded.revision, loaded.fingerprint);
        });
        var load = latest;
        CompletableFuture<Void> result = load.thenApply(ignored -> null);
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) load.cancel(false);
        });
        return result;
    }

    /** Coordinates are signed chunk indices. Check the revision on execution, after earlier reloads. */
    public CompletableFuture<AuramEngine.Terrain> generate(String revision, int chunkX, int chunkZ) {
        Objects.requireNonNull(revision, "editor revision");
        return submit(() -> {
            Slot current = active;
            if (current == null || !current.revision.equals(revision)) {
                throw new IllegalStateException("Requested Studio revision is not active: " + revision);
            }
            return current.engine.generate(chunkX, chunkZ);
        });
    }

    private void replace(String expected) throws IOException {
        String revision = StudioPreviewRevision.read(project);
        requireOpen();
        if (expected != null && !revision.equals(expected)) {
            throw new IOException("The Studio project has changed since revision " + expected);
        }
        if (active != null && revision.equals(active.revision)
                && (active.fingerprint == null || active.fingerprint.equals(
                        GenerationPackFingerprint.compute(project, GenerationPackFingerprint.CURRENT_VERSION)))) return;

        // Never accumulate engines after a failed drain. Retry it before allocating another world.
        releaseRetired();
        requireOpen();
        Slot candidate = new Slot(revision);
        try {
            // On Normal, the first preview itself establishes the Forge binding. PackValidator
            // skips registry checks until then. Every later edit can be checked before opening.
            boolean bound = IrisPlatforms.isBound();
            if (bound) opener.validate();
            requireOpen();
            candidate.engine = opener.open(candidate.storage);
            synchronized (this) {
                // Stop can win while the constructor is still capturing the snapshot.
                if (worker.isShutdown()) candidate.engine.requestStop();
                requireOpen();
                opening = candidate.engine;
            }
            candidate.fingerprint = candidate.engine.generationPackFingerprint();
            requireOpen();
            if (!bound) opener.validate();
            requireOpen();
            if (!revision.equals(StudioPreviewRevision.read(project))) {
                throw new IOException("The Studio project changed while opening its preview");
            }
            synchronized (this) {
                requireOpen();
                opening = null;
                retired = active;
                active = candidate;
            }
        } catch (IOException | RuntimeException | Error failure) {
            synchronized (this) {
                opening = null;
            }
            retired = candidate;
            try {
                releaseRetired();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }

        try {
            releaseRetired();
        } catch (RuntimeException cleanup) {
            // Publication succeeded. Keep the old slot for another drain before the next swap or close.
            StudioShutdown.warn("previous preview still needs cleanup", cleanup);
        }
    }

    private void releaseRetired() {
        if (retired == null) return;
        retired.close();
        retired = null;
    }

    private synchronized <T> CompletableFuture<T> submit(Work<T> task) {
        var job = new Job<>(task);
        try {
            worker.execute(job);
            return job.result;
        } catch (RejectedExecutionException rejected) {
            String reason = worker.isShutdown() ? "Studio preview is closed" : "Studio preview queue is full";
            return CompletableFuture.failedFuture(new RejectedExecutionException(reason, rejected));
        }
    }

    private final class Job<T> implements Runnable {
        private final Work<T> work;
        private final CompletableFuture<T> result = new CompletableFuture<>();

        Job(Work<T> work) { this.work = work; }

        void reject() {
            result.completeExceptionally(new RejectedExecutionException("Studio preview is closing"));
        }

        @Override
        public void run() {
            if (result.isDone()) return;
            try {
                requireOpen();
                T value = work.run();
                requireOpen();
                result.complete(value);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }
    }

    private void requireOpen() {
        if (worker.isShutdown()) throw new RejectedExecutionException("Studio preview is closing");
    }

    /** Seal admission even during a reload. Never interrupt generation or wait on it here. */
    public synchronized void requestStop() {
        if (worker.isShutdown()) return;
        // No submission can race this monitor. Drain before shutdown so a worker
        // about to take the last removed job is woken by shutdown's idle interrupt.
        var pending = new ArrayList<Runnable>();
        worker.getQueue().drainTo(pending);
        worker.shutdown();
        if (!pending.isEmpty()) {
            rejected = StudioShutdown.async("cancel queue", () -> {
                rejectingThread = Thread.currentThread();
                try {
                    for (Runnable task : pending) ((Job<?>) task).reject();
                } finally {
                    rejectingThread = null;
                }
            });
        }
        if (active != null) active.engine.requestStop();
        if (opening != null) opening.requestStop();
    }

    /** The lifecycle owner waits for actual worker exit, even if every caller dropped its future. */
    @Override
    public void close() {
        if (Thread.currentThread() == workerThread || Thread.currentThread() == rejectingThread) {
            throw new IllegalStateException("Close Studio from the lifecycle owner outside preview callbacks");
        }
        requestStop();
        rejected.join();
        try {
            if (!worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("Studio preview did not terminate.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted draining Studio preview. Retry close.", interrupted);
        }
        synchronized (closeLock) {
            Slot previous = retired;
            try (previous) {
                if (active != null) active.close();
                active = null;
            }
            retired = null;
        }
    }

    @FunctionalInterface
    private interface Work<T> {
        T run() throws IOException;
    }

    @FunctionalInterface
    interface Opener {
        Preview open(Path storage) throws IOException;
        default void validate() throws IOException {}
    }

    private record ForgeOpener(AuramEngine.Pack pack, RegistryAccess access, Thread serverThread) implements Opener {
        @Override
        public void validate() throws IOException {
            var validation = PackValidator.validate(pack.directory().toFile());
            if (!validation.isLoadable()) {
                throw new IOException("Invalid Studio pack: " + String.join("; ", validation.getBlockingErrors()));
            }
        }

        @Override
        public Preview open(Path storage) {
            // openPreview owns the verified pack snapshot. Only the disposable world goes here.
            AuramEngine engine = AuramEngine.openPreview(storage, pack, access, serverThread);
            return new Preview() {
                @Override public String generationPackFingerprint() { return engine.generationPackFingerprint(); }
                @Override public AuramEngine.Terrain generate(int x, int z) { return engine.generate(x, z); }
                @Override public void requestStop() { engine.requestPreviewStop(); }
                @Override public void close() { engine.close(); }
            };
        }
    }

    interface Preview extends AutoCloseable {
        // Scheduling-only test engines have no verified loader and cannot authorize an export.
        default String generationPackFingerprint() { return null; }
        default void requestStop() {}
        AuramEngine.Terrain generate(int chunkX, int chunkZ);
        @Override void close();
    }

    private static final class Slot implements AutoCloseable {
        private final String revision;
        private final Path storage;
        private Preview engine;
        private String fingerprint;

        private Slot(String revision) throws IOException {
            this.revision = revision;
            storage = Files.createTempDirectory("auram-studio-preview-");
        }

        @Override
        public void close() {
            if (engine != null) {
                // Keep ownership and storage intact on an incomplete Iris drain so close can retry.
                engine.close();
                engine = null;
            }
            try {
                AtomicDirectoryPublisher.deleteTree(storage);
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot remove Studio preview storage " + storage, failure);
            }
        }
    }
}
