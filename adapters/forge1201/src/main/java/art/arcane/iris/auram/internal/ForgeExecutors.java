package art.arcane.iris.auram.internal;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Java 17 replacements for the two thread-per-task factories used by the bundled libraries. */
public final class ForgeExecutors {
    private ForgeExecutors() {}

    public static ExecutorService packFlushes() {
        return bounded(task -> {
            Thread thread = new Thread(task, "Auram Iris pack flush");
            thread.setDaemon(true);
            return thread;
        });
    }

    public static ExecutorService bounded(ThreadFactory threads) {
        int workers = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
        return new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(workers * 4), threads, (task, pool) -> {
                    // Backpressure instead of dropping a submitted Future, which could hang pack publication.
                    if (pool.isShutdown()) throw new RejectedExecutionException("Executor is closed");
                    task.run();
                });
    }
}
