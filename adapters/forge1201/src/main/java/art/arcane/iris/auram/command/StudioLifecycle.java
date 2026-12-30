package art.arcane.iris.auram.command;

import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.auram.studio.StudioPreviewSession.Snapshot;
import art.arcane.iris.auram.studio.StudioShutdown;
import java.io.IOException;
import java.net.BindException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;

/** Server-thread commands and replies, with one serialized owner of the site and editor. */
final class StudioLifecycle {
    interface Session {
        void open(BooleanSupplier requested) throws IOException;
        String pairingUrl();
        CompletableFuture<Void> initialPreview();
        String revision();
        String projectRevision() throws IOException;
        CompletableFuture<String> sample(String revision, int x, int z);
        Snapshot exportable();
        StudioExports.Export export(Snapshot expected, BooleanSupplier authorize) throws IOException;
        void requestStop();
        void close();
    }

    private static final String UNAVAILABLE = "Preview unavailable for the latest draft. "
            + "Check the editor, correct any errors and Apply again.";
    private static final String RETRY_CLOSE = "Iris Studio is still closing. Cleanup will retry automatically.";
    private static final String STOPPED = "Iris Studio is stopped.";
    private final Executor server;
    private final Consumer<Component> send;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Auram Iris Studio lifecycle");
        thread.setDaemon(true);
        return thread;
    });

    // Only the lifecycle worker touches held, even when an open fails halfway through.
    private Session held;
    private CompletableFuture<Void> closing;
    private volatile long generation;
    private volatile String stage = "idle";
    // The server owns admission even before the worker starts opening the session.
    private Session requested;
    private Session ready;
    private CompletableFuture<Void> drained = CompletableFuture.completedFuture(null);
    private CompletableFuture<Void> shutdown;
    private String state = STOPPED;
    private boolean querying;
    private CompletableFuture<Boolean> permission;

    StudioLifecycle(Executor server, Consumer<Component> send) {
        this.server = server;
        this.send = send;
    }

    private long transition(String message, boolean notifyOwner) {
        ready = null;
        querying = false;
        state = message;
        long ticket = ++generation;
        // The worker can be waiting for an owner check. Unblock it before shutdown waits for the worker.
        if (permission != null) {
            permission.complete(false);
            permission = null;
        }
        if (requested != null) {
            Session old = requested;
            requested = null;
            try {
                old.requestStop();
            } catch (RuntimeException | Error failure) {
                StudioShutdown.warn("stop signal failed", failure);
            }
            // A second replacement can arrive while the first is still draining. Never
            // detach an older barrier, even if this particular open has not begun.
            drained = drained.thenComposeAsync(ignored -> release(notifyOwner ? ticket : -1), worker);
        }
        return ticket;
    }

    private void post(long ticket, Runnable callback) {
        if (ticket == generation) server.execute(() -> {
            if (ticket == generation) callback.run();
        });
    }

    void open(Session next) {
        if (shutdown != null) return;
        long ticket = transition("Opening Iris Studio…", true);
        requested = next;
        drained.thenRunAsync(() -> {
            if (ticket != generation) return;
            held = next;
            stage = "opening";
            try {
                next.open(() -> ticket == generation);
                if (ticket != generation) return;
                String link = next.pairingUrl();
                CompletableFuture<Void> initial = next.initialPreview();
                stage = "open";
                post(ticket, () -> {
                    ready = next;
                    send.accept(pairing(link));
                    initial.whenComplete((ignored, error) -> post(ticket, () -> {
                        String revision = next.revision();
                        say(revision == null ? UNAVAILABLE : "Iris preview ready at " + revision
                                + ". Use /iris studio preview <chunkX> <chunkZ>.");
                    }));
                });
            } catch (IOException | RuntimeException | Error failure) {
                String reason = failure instanceof BindException
                        ? "The saved Studio port is busy. Close the other instance and try again."
                        : "Iris Studio could not open (" + failure.getClass().getSimpleName()
                                + "). Check the installed pack, web assets and workspace.";
                if (failure.getSuppressed().length > 0) StudioShutdown.warn("startup cleanup failed", failure);
                release(ticket).thenRun(() -> report(ticket, reason));
            }
        }, worker);
        say(state);
    }

    private static Component pairing(String link) {
        // Vanilla logs the plain text of system chat. Keep the one-time link only in the click action.
        return Component.literal("[Open Iris Studio]").withStyle(style -> style.withColor(ChatFormatting.AQUA)
                .withUnderlined(true).withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, link)));
    }

    void status() {
        query(false, 0, 0);
    }

    void preview(int x, int z) {
        query(true, x, z);
    }

    boolean export(BooleanSupplier owner, BooleanSupplier connected) {
        Session session = ready;
        if (session == null || querying || permission != null) {
            say(session == null ? state : "A Studio request is in progress. Retry when it finishes.");
            return false;
        }
        Snapshot expected = session.exportable();
        if (expected == null || !owner.getAsBoolean()) {
            say("Export requires a successful preview of the latest Apply in a private local session.");
            return false;
        }
        long ticket = generation;
        var approval = new CompletableFuture<Boolean>();
        permission = approval;
        worker.execute(() -> {
            if (ticket != generation) return;
            try {
                if (session.exportable() != expected || !connected.getAsBoolean()) {
                    throw new IOException("The preview or owner changed.");
                }
                var saved = session.export(expected, () -> {
                    // Only the server thread may inspect the player list or LAN publication state.
                    post(ticket, () -> {
                        boolean allowed = false;
                        try {
                            allowed = owner.getAsBoolean() && session.exportable() == expected;
                        } finally {
                            approval.complete(allowed);
                        }
                    });
                    return approval.join() && ticket == generation && connected.getAsBoolean()
                            && session.exportable() == expected;
                });
                post(ticket, () -> {
                    permission = null;
                    if (!owner.getAsBoolean()) return;
                    if (session.exportable() != expected) {
                        say("The preview changed. Check the saved revision before selecting an export.");
                        return;
                    }
                    say("Exported Iris revision " + saved.revision() + " | Fingerprint " + saved.fingerprint()
                            + " | Preview seed " + saved.seed()
                            + ". Choose it in Create New World → Auram Iris → Customize.");
                });
            } catch (IOException | RuntimeException failure) {
                post(ticket, () -> {
                    permission = null;
                    if (owner.getAsBoolean()) say("Studio export failed. " + exportReason(failure));
                });
            }
        });
        say("Checking the applied Studio preview for export…");
        return true;
    }

    private static String exportReason(Exception failure) {
        // Never echo unchecked exceptions, URLs, or arbitrary file contents into owner chat.
        if (failure instanceof IOException && failure.getMessage() != null) {
            String reason = failure.getMessage().replaceAll("[\\p{Cntrl}]+", " ").strip();
            if (!reason.isEmpty() && !reason.contains("://") && !reason.contains("IRS1.")) {
                return reason.substring(0, Math.min(reason.length(), 300));
            }
        }
        return "Check the applied draft and retry when its preview is ready.";
    }

    private void query(boolean sample, int x, int z) {
        if (permission != null) {
            say("Studio export is in progress.");
            return;
        }
        Session session = ready;
        if (session == null) {
            say(state);
            return;
        }
        String revision = session.revision();
        if (revision == null) {
            say(session.initialPreview().isDone() ? UNAVAILABLE : "Iris Studio is open. Preview is loading.");
            return;
        }
        if (querying) {
            say("Iris Studio is checking preview " + revision + ".");
            return;
        }
        querying = true;
        long ticket = generation;
        worker.execute(() -> {
            if (ticket != generation) return;
            if (!current(session, revision)) {
                answer(ticket, null, UNAVAILABLE);
            } else if (!sample) {
                answer(ticket, revision, "Iris Studio is open. Preview ready at " + revision + ".");
            } else if (ticket == generation) {
                // Reading the draft may have taken seconds. The session also checks admission
                // at queue insertion in case the owner leaves after this ticket check.
                CompletableFuture<String> response;
                try {
                    response = session.sample(revision, x, z);
                } catch (RuntimeException stopped) {
                    answer(ticket, null, UNAVAILABLE);
                    return;
                }
                response.whenCompleteAsync((result, failure) -> {
                    if (ticket != generation) return;
                    if (failure != null || !current(session, revision)) {
                        answer(ticket, null, "Preview failed or changed. Check /iris studio status and retry.");
                    } else {
                        answer(ticket, revision, result + " | Revision " + revision);
                    }
                }, worker);
            }
        });
        if (sample) say("Checking Iris preview for chunk (" + x + ", " + z + ")…");
    }

    // An unsuccessful Apply reload can leave an older, still usable engine installed.
    private static boolean current(Session session, String revision) {
        try {
            return revision.equals(session.projectRevision()) && revision.equals(session.revision());
        } catch (IOException | RuntimeException invalidDraft) {
            return false;
        }
    }

    private void answer(long ticket, String revision, String text) {
        post(ticket, () -> {
            querying = false;
            say(revision == null || revision.equals(ready.revision()) ? text
                    : "Preview changed. Retry with the latest revision.");
        });
    }

    void disconnect() {
        if (shutdown == null) transition(STOPPED, false);
    }

    void stop() {
        if (shutdown != null) return;
        long ticket = transition("Iris Studio is closing.", true);
        say(state);
        drained.thenRun(() -> report(ticket, STOPPED));
    }

    private void report(long ticket, String message) {
        post(ticket, () -> {
            state = message;
            say(message);
        });
    }

    private void say(String message) {
        send.accept(Component.literal(message));
    }

    // Only the lifecycle worker attempts close. A failed open and its concurrent stop
    // share one completion. A retry never relinquishes the handle or opens over it.
    private CompletableFuture<Void> release(long ticket) {
        if (held == null) return CompletableFuture.completedFuture(null);
        if (closing != null) return closing;
        var done = new CompletableFuture<Void>();
        closing = done;
        attemptClose(done, ticket, System.nanoTime(), 1);
        return done;
    }

    private void attemptClose(CompletableFuture<Void> done, long ticket, long started, int attempt) {
        stage = "closing";
        try {
            held.close();
        } catch (RuntimeException | Error failure) {
            stage = "waiting to retry close";
            // Back off and rate-limit repeated failures, preserving the first two independently.
            long delay = Math.min(5000L, 100L << Math.min(6, attempt - 1));
            worker.schedule(() -> attemptClose(done, ticket, started, attempt + 1), delay, TimeUnit.MILLISECONDS);
            if (attempt <= 2 || attempt % 12 == 0) {
                StudioShutdown.warn("close attempt " + attempt + " failed after " + elapsed(started) + " ms", failure);
            }
            if (attempt == 2 && ticket == generation) report(ticket, RETRY_CLOSE);
            return;
        }
        held = null;
        closing = null;
        stage = "idle";
        done.complete(null);
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    /** Forge must continue to its NORMAL gameplay save listener even if Studio is still draining. */
    CompletableFuture<Void> shutdown() {
        return shutdown(5000);
    }

    CompletableFuture<Void> shutdown(long budgetMillis) {
        if (shutdown != null) return shutdown;
        long started = System.nanoTime();
        transition(STOPPED, false);
        shutdown = drained.thenRun(worker::shutdown);
        try {
            shutdown.get(Math.max(0, budgetMillis - elapsed(started)), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            StudioShutdown.warn("interrupted during " + stage + " after " + elapsed(started) + " ms", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            StudioShutdown.warn("still " + stage + " after " + elapsed(started)
                    + " ms, retaining resources until cleanup completes", failure);
        }
        return shutdown;
    }
}
