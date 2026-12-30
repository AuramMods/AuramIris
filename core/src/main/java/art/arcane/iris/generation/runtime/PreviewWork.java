package art.arcane.iris.generation.runtime;

import art.arcane.iris.generation.concurrent.GenerationWait;
import art.arcane.iris.generation.context.GenerationStoppedException;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * One disposable engine. Waking its generation callers is separate from retiring
 * the helpers that may still be reading its terrain. Only private wait signals
 * may depend on stopped, so requesting stop never runs a client's completion.
 */
public final class PreviewWork {
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private int active;

    PreviewWork() {
    }

    void requestStop() {
        stopped.complete(null);
    }

    public boolean stopped() {
        return stopped.isDone();
    }

    public void check() {
        if (stopped()) {
            throw new GenerationStoppedException();
        }
    }

    /** Register on execution, not submission. A stale shared-pool dispatch cannot reenter after stop. */
    public boolean runIfActive(Runnable work) {
        synchronized (this) {
            if (stopped()) {
                return false;
            }
            active++;
        }
        try {
            work.run();
            return true;
        } finally {
            synchronized (this) {
                if (--active == 0) {
                    notifyAll();
                }
            }
        }
    }

    public void beforeGet(CompletableFuture<?> result) throws InterruptedException {
        if (!result.isDone()) {
            GenerationWait.beforeGet(CompletableFuture.anyOf(result, stopped));
        }
        check();
    }

    public void beforeJoin(CompletableFuture<?> result) {
        if (!result.isDone()) {
            GenerationWait.beforeJoin(CompletableFuture.anyOf(result, stopped));
        }
        check();
    }

    /** Only the lifecycle owner waits here. Never free an engine still in use, even on timeout. */
    synchronized void awaitQuiescence(long timeoutMillis) {
        requestStop();
        long left = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long deadline = System.nanoTime() + left;
        while (active != 0) {
            if (left <= 0) {
                throw new IllegalStateException("Preview still has " + active + " active hydrology workers. Retry close.");
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted draining preview hydrology. Retry close.", interrupted);
            }
            left = deadline - System.nanoTime();
        }
    }
}
