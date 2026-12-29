package art.arcane.iris.world.history;

import art.arcane.iris.auram.internal.ForgeExecutors;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercise the two executor paths absent from the terrain pilot. */
public final class PackFlushSmoke {
    public static void run() throws Exception {
        checkBackpressure();
        Path root = Files.createTempDirectory("iris-flush-");
        try {
            // More than the maximum number of workers plus queued tasks.
            for (int i = 0; i < 64; i++) Files.createFile(root.resolve("entry-" + i));
            Set<Path> seen = ConcurrentHashMap.newKeySet();
            IOException diskFull = new IOException("disk full");
            try {
                GenerationPackRepository.forceTree(root, path -> {
                    seen.add(path);
                    if (path.equals(root)) throw diskFull;
                });
                throw new AssertionError("Pack publication lost the flush failure");
            } catch (IOException expected) {
                if (expected.getCause() != diskFull) throw expected;
            }
            if (seen.size() != 65) throw new AssertionError("Incomplete pack flush: " + seen.size());
        } finally {
            try (var entries = Files.list(root)) {
                for (Path path : entries.toList()) Files.delete(path);
            }
            Files.delete(root);
        }
        System.out.println("PASS pack flush, backpressure and shutdown");
    }

    private static void checkBackpressure() throws InterruptedException {
        var executor = ForgeExecutors.bounded(Executors.defaultThreadFactory());
        CountDownLatch release = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        AtomicBoolean handled = new AtomicBoolean();
        try {
            for (int i = 0; i < 64 && !handled.get(); i++) {
                executor.execute(() -> {
                    if (Thread.currentThread() == caller) {
                        handled.set(true);
                        return;
                    }
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            if (!handled.get()) throw new AssertionError("No backpressure on a saturated executor");
        } finally {
            release.countDown();
            executor.shutdown();
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) throw new AssertionError("Workers did not drain");
        }
        try {
            executor.submit(() -> {});
            throw new AssertionError("Closed executor accepted a task");
        } catch (RejectedExecutionException expected) {
            // Dropping it silently would leave the caller holding an unfinished Future.
        }
    }
}
