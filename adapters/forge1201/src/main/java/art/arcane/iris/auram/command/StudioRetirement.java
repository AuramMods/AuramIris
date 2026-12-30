package art.arcane.iris.auram.command;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.studio.StudioShutdown;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.minecraft.world.level.chunk.ChunkGenerator;

/** Only the outgoing server publishes. The next server never owns or cancels this work. */
public final class StudioRetirement {
    private static final long STARTUP_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static volatile CompletableFuture<Void> previous = CompletableFuture.completedFuture(null);

    private StudioRetirement() {}

    static void track(CompletableFuture<Void> cleanup) {
        previous = cleanup;
    }

    static boolean draining() {
        var cleanup = previous;
        return !cleanup.isDone() || cleanup.isCompletedExceptionally();
    }

    /** A client may abandon or time out its own launch. Neither can release the old session. */
    public static Optional<CompletableFuture<Void>> pendingLaunch(Supplier<ChunkGenerator> generator) {
        if (!draining() || !(generator.get() instanceof IrisChunkGenerator)) return Optional.empty();
        return Optional.of(previous.copy().orTimeout(STARTUP_MILLIS, TimeUnit.MILLISECONDS));
    }

    /** Also protect a server started outside the vanilla client flow, before either lease. */
    public static void awaitPrevious() {
        awaitPrevious(STARTUP_MILLIS);
    }

    static void awaitPrevious(long budgetMillis) {
        var cleanup = previous;
        if (!cleanup.isDone() && !Thread.currentThread().isInterrupted()) {
            System.getLogger("irisworldgen").log(System.Logger.Level.INFO,
                    "Waiting for the previous Iris Studio session to release the world generator.");
        }
        try {
            cleanup.get(budgetMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            var refusal = refused("Interrupted while waiting for Iris Studio cleanup", interrupted);
            Thread.currentThread().interrupt();
            throw refusal;
        } catch (TimeoutException timeout) {
            throw refused("The previous Iris Studio session is still closing", timeout);
        } catch (ExecutionException | CancellationException failure) {
            throw refused("The previous Iris Studio session failed to close", failure);
        }
    }

    private static IllegalStateException refused(String reason, Throwable failure) {
        StudioShutdown.warn("blocked world startup", failure);
        // Do not attach transport errors or arbitrary author content to a Minecraft crash report.
        return new IllegalStateException(reason + ". Wait for cleanup and reopen the world. "
                + "If this persists, restart Minecraft. Keep the save and its Iris files intact.");
    }
}
