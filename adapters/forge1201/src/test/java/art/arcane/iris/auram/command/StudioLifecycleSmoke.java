package art.arcane.iris.auram.command;

import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.StudioPlatformLease;
import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.auram.studio.StudioPreviewSession.Snapshot;
import art.arcane.iris.spi.IrisPlatforms;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.ChunkGenerator;

/** Run through IrisCommandsSmoke. No network, browser, world or real editor grant. */
public final class StudioLifecycleSmoke {
    private final Thread owner = Thread.currentThread();
    private final BlockingQueue<Runnable> replies = new LinkedBlockingQueue<>();
    private final List<String> text = new ArrayList<>();
    private final List<String> actions = new ArrayList<>();
    private final List<String> operations = new ArrayList<>();
    private final StudioLifecycle studio = new StudioLifecycle(replies::add, this::receive);
    private Thread worker;

    public static void main(String[] args) throws Exception {
        new StudioLifecycleSmoke().replaceAndRepair();
        new StudioLifecycleSmoke().closeFailures();
        new StudioLifecycleSmoke().shutdownDuringOpen();
        new StudioLifecycleSmoke().abnormalShutdown();
        new StudioLifecycleSmoke().stopDuringRevisionRead();
        new StudioLifecycleSmoke().boundedShutdownAndReentry();
        failedRetirement();
        new StudioLifecycleSmoke().exportChecks();
        new StudioLifecycleSmoke().cancelExport();
        System.out.println("PASS Studio private pairing, revision checks, serial replacement and shutdown");
    }

    private void replaceAndRepair() throws Exception {
        var first = new Session("one");
        var second = new Session("two");
        try {
            studio.open(first);
            Runnable stale = take(); // Worker already produced the link, server has yet to display it.
            studio.open(second);
            stale.run();
            take().run();
            require(actions.equals(List.of("test-two")), "stale grant reached owner");
            require(operations.equals(List.of("open one", "close one", "open two")), "overlapping opens");
            studio.status();
            require(last().contains("loading"), "pending preview shown as ready");
            second.initial.completeExceptionally(new IOException("bad draft"));
            take().run();
            require(last().contains("unavailable") && !second.closed, "preview failure disabled repair");

            second.active = "fixed";
            second.project = "fixed";
            studio.status();
            take().run();
            require(last().contains("ready at fixed"), "Apply repair not recognized");

            second.project = "rejected";
            studio.preview(-17, 23);
            take().run();
            require(last().contains("unavailable") && second.calls == 0, "sampled previous revision");
            second.project = "fixed";
            studio.preview(-17, 23);
            second.request().complete("generated");
            take().run();
            require(last().contains("generated") && last().contains("fixed"), "missing signed sample");

            studio.preview(-17, 23);
            var pending = second.request();
            second.project = "changed on disk";
            pending.complete("outdated");
            take().run();
            require(!last().contains("outdated") && last().contains("changed"), "missed Apply during generation");
            second.project = "fixed";

            studio.preview(-17, 23);
            second.request().complete("obsolete");
            Runnable result = take();
            second.active = second.project = "new";
            result.run();
            require(!last().contains("obsolete") && last().contains("changed"), "old terrain reached chat");

            studio.preview(-17, 23);
            var inFlight = second.request();
            studio.stop();
            inFlight.complete("after stop");
            take().run();
            require(second.closed && last().contains("stopped"), "logout did not close");
            var third = new Session("three");
            studio.open(third);
            take().run();
            require(actions.equals(List.of("test-two", "test-three")), "reopen did not replace pairing");
            studio.stop();
            third.initial.complete(null);
            take().run();
            require(third.closed && replies.isEmpty(), "late preview completion survived stop");
            require(text.stream().noneMatch(t -> t.contains("after stop")), "sample survived stop");
        } finally {
            studio.shutdown();
        }
    }

    private void closeFailures() throws Exception {
        var broken = new Session("broken");
        broken.failOpen = true;
        broken.failures = 1;
        var live = new Session("live");
        try {
            studio.open(broken);
            take().run();
            require(broken.closed && actions.isEmpty() && last().contains("could not open"), "startup cleanup");
            studio.open(live);
            take().run();
            live.failures = 2;
            live.closeGate = new CountDownLatch(1);
            var blocked = new Session("blocked");
            studio.open(blocked);
            take().run();
            require(live.closing.await(5, TimeUnit.SECONDS), "no automatic close retry");
            require(!live.closed && !operations.contains("open blocked") && last().contains("still closing"),
                    "lost a failed close or started a replacement");
            studio.stop();
            live.closeGate.countDown();
            take().run();
            require(live.closed && operations.get(operations.size() - 1).equals("close live"), "retry lost handle");
        } finally {
            if (live.closeGate != null) live.closeGate.countDown();
            studio.shutdown();
        }
    }

    private void shutdownDuringOpen() throws Exception {
        var session = new Session("slow");
        session.gate = new CountDownLatch(1);
        studio.open(session);
        require(session.started.await(5, TimeUnit.SECONDS), "startup did not begin");
        studio.disconnect();
        require(session.revoked.getCount() == 0 && !session.closed, "open blocked immediate revocation");
        session.gate.countDown();
        studio.shutdown();
        session.initial.complete(null);
        for (Runnable reply : replies) reply.run();
        require(session.cancelled && session.closed && actions.isEmpty() && replies.isEmpty(),
                "shutdown leaked a session, pairing action or late reply");
        require(operations.equals(List.of("open slow", "close slow")), "shutdown returned before drain");
    }

    private void abnormalShutdown() throws Exception {
        var session = new Session("abrupt");
        session.failures = 1;
        studio.open(session);
        Runnable pendingLink = take();
        studio.shutdown();
        pendingLink.run();
        require(session.closed && actions.isEmpty(), "abnormal stop did not invalidate queued link");
        require(operations.equals(List.of("open abrupt", "close abrupt", "close abrupt")), "shutdown missed retry");
    }

    private void stopDuringRevisionRead() throws Exception {
        var session = new Session("checking");
        session.active = session.project = "revision";
        session.readGate = new CountDownLatch(1);
        try {
            studio.open(session);
            take().run();
            studio.preview(-17, 23);
            require(session.reading.await(5, TimeUnit.SECONDS), "missing revision check");
            studio.stop();
            require(session.revoked.getCount() == 0, "owner revocation waited for the file read");
            session.readGate.countDown();
            take().run();
            require(session.calls == 0 && session.closed && replies.isEmpty(), "submitted a sample after stop");
        } finally {
            session.readGate.countDown();
            studio.shutdown();
        }
    }

    private void boundedShutdownAndReentry() throws Exception {
        var session = new Session("old world");
        session.active = session.project = "revision";
        session.failures = 2;
        session.closeGate = new CountDownLatch(1);
        studio.open(session);
        take().run();
        studio.preview(-17, 23);
        var late = session.request();
        try {
            long started = System.nanoTime();
            var drain = studio.shutdown(50);
            StudioCommands.retire(studio);
            require(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "Forge stopped waited for drain");
            require(StudioRetirement.draining() && session.revoked.getCount() == 0
                    && studio.shutdown() == drain && !drain.isDone(), "lost or duplicated shutdown barrier");
            require(session.closing.await(5, TimeUnit.SECONDS), "did not retry both close failures");
            refused(() -> StudioRetirement.awaitPrevious(0), "still closing");
            require(!drain.isDone(), "startup timeout cancelled or completed cleanup");
            late.complete("old terrain");
            session.initial.complete(null);
            require(!session.closed && StudioRetirement.draining(), "next world admitted over live resources");
        } finally {
            session.closeGate.countDown();
        }
        studio.shutdown().get(5, TimeUnit.SECONDS);
        StudioRetirement.awaitPrevious(0);
        require(StudioRetirement.pendingLaunch(() -> {
            throw new AssertionError("consulted a world when no Studio retirement was pending");
        }).isEmpty(), "deferred a clean launch");
        for (Runnable reply : replies) reply.run();
        require(!StudioRetirement.draining() && session.closed && text.stream().noneMatch(t -> t.contains("old terrain")),
                "stale owner, resources or reply survived drain");
        require(operations.equals(List.of("open old world", "close old world", "close old world", "close old world")),
                "unexpected close count");
        new StudioLifecycleSmoke().nextWorld();
    }

    private static void refused(Runnable launch, String reason) {
        try {
            launch.run();
            throw new AssertionError("started over an unreleased Studio session");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains(reason) && expected.getMessage().contains("restart Minecraft")
                    && expected.getCause() == null && !expected.getMessage().contains("test-private"),
                    "wrong startup refusal or leaked cleanup details");
        }
    }

    private static void failedRetirement() {
        StudioRetirement.track(CompletableFuture.failedFuture(new IOException("test-private")));
        try {
            refused(StudioRetirement::awaitPrevious, "failed to close");
            require(StudioRetirement.draining(), "exceptional cleanup admitted a new Studio owner");
        } finally {
            StudioRetirement.track(CompletableFuture.completedFuture(null));
        }
    }

    /** Called by IrisPackSelectionSmoke with the real bundled and pinned startup paths. */
    public static void overlap(Path root, ChunkGenerator iris, ChunkGenerator normal, Runnable launch) throws Exception {
        var waiting = new CountDownLatch(1);
        var retired = new CompletableFuture<Void>() {
            @Override
            public Void get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
                if (!Thread.currentThread().isInterrupted()) waiting.countDown();
                return super.get(timeout, unit);
            }
        };
        var nextServer = Executors.newSingleThreadExecutor();
        try {
            Future<?> startup;
            CompletableFuture<Void> pending;
            try (var old = new StudioPlatformLease(root, AuramEngineSmoke.vanillaRegistries(), Thread.currentThread())) {
                StudioRetirement.track(retired);
                require(StudioRetirement.pendingLaunch(() -> normal).isEmpty(), "delayed Normal startup");
                pending = StudioRetirement.pendingLaunch(() -> iris).orElseThrow();
                var abandoned = StudioRetirement.pendingLaunch(() -> iris).orElseThrow();
                require(abandoned.cancel(false), "could not abandon a launch");
                var expired = StudioRetirement.pendingLaunch(() -> iris).orElseThrow();
                try {
                    expired.orTimeout(0, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
                    throw new AssertionError("launch copy did not expire");
                } catch (ExecutionException expected) {
                    require(expected.getCause() instanceof TimeoutException, "wrong launch failure");
                }
                require(!pending.isDone() && !retired.isDone(), "abandonment or timeout released the owner");

                // Also exercise a direct server launch bypassing the client handoff.
                startup = nextServer.submit(() -> {
                    Thread.currentThread().interrupt();
                    refused(launch, "Interrupted");
                    require(Thread.interrupted(), "lost startup interrupt");
                    require(IrisPlatforms.get() == old.platform() && !retired.isDone(), "lost old lease on refusal");
                    launch.run();
                });
                require(waiting.await(10, TimeUnit.SECONDS), "startup never waited for retirement");
                require(!startup.isDone() && IrisPlatforms.get() == old.platform(), "startup displaced a live lease");
            }
            require(!IrisPlatforms.isBound(), "old session did not release the binding");
            require(!pending.isDone(), "inferred retirement from temporary absence of a binding");
            retired.complete(null);
            pending.get(5, TimeUnit.SECONDS);
            require(StudioRetirement.pendingLaunch(() -> iris).isEmpty(), "resumed into a second deferral");
            startup.get(5, TimeUnit.MINUTES);
            require(!IrisPlatforms.isBound(), "reopened world leaked a platform");
        } finally {
            retired.cancel(false);
            nextServer.shutdownNow();
        }
    }

    private void nextWorld() throws Exception {
        var next = new Session("next");
        studio.open(next);
        take().run();
        StudioCommands.retire(studio);
        require(!StudioRetirement.draining() && actions.equals(List.of("test-next")) && next.closed,
                "clean shutdown did not release the next command owner");
    }

    private void exportChecks() throws Exception {
        var session = new Session("author");
        try {
            require(!studio.export(() -> true, () -> true), "inactive export");
            studio.open(session);
            take().run();
            require(!studio.export(() -> true, () -> true), "export without hotload");
            session.snapshot = new Snapshot("applied", "loaded");
            require(!studio.export(() -> false, () -> true), "nonowner admitted");
            require(studio.export(() -> true, () -> true), "export refused");
            require(!studio.export(() -> true, () -> true), "duplicate export admitted");
            Runnable check = take();
            session.snapshot = new Snapshot("applied", "loaded"); // Same files, different reload.
            check.run();
            take().run();
            require(session.exports == 0 && last().contains("failed"), "stale preview published");

            int[] checks = {0};
            require(studio.export(() -> {
                require(Thread.currentThread() == owner, "checked player list on worker");
                return ++checks[0] == 1;
            }, () -> true), "owner lost before admission");
            take().run();
            take().run();
            require(session.exports == 0, "published after host opened to LAN");

            var connected = new java.util.concurrent.atomic.AtomicBoolean(true);
            require(studio.export(() -> true, connected::get), "disconnect case not admitted");
            check = take();
            connected.set(false);
            check.run();
            take().run();
            require(session.exports == 0, "published after disconnect");

            require(studio.export(() -> true, () -> true), "valid export refused");
            take().run();
            take().run();
            require(session.exports == 1 && last().contains("applied") && last().contains("loaded")
                    && last().contains("104729"), "missing immutable receipt or original seed");
            require(!session.closed && actions.size() == 1, "export replaced the editor");

            require(studio.export(() -> true, () -> true), "second export refused");
            take().run();
            Runnable receipt = take();
            session.snapshot = new Snapshot("new", "another");
            receipt.run();
            require(last().contains("changed") && !last().contains("loaded"), "stale receipt reached owner");
        } finally {
            studio.shutdown();
        }
    }

    private void cancelExport() throws Exception {
        var session = new Session("cancel");
        session.snapshot = new Snapshot("applied", "loaded");
        studio.open(session);
        take().run();
        require(studio.export(() -> true, () -> true), "cancel case not admitted");
        Runnable late = take();
        studio.stop();
        late.run();
        take().run();
        require(session.exports == 0 && session.closed, "stop authorized stale publication");
        var replacement = new Session("replacement");
        replacement.snapshot = session.snapshot;
        studio.open(replacement);
        take().run();
        require(studio.export(() -> true, () -> true), "shutdown case not admitted");
        late = take();
        studio.shutdown();
        late.run();
        require(replacement.exports == 0 && replacement.closed, "shutdown deadlocked or published");
    }

    private void receive(Component message) {
        require(Thread.currentThread() == owner, "off-thread feedback");
        text.add(message.getString());
        require(!last().contains("test-"), "link in visible or logged text");
        ClickEvent click = message.getStyle().getClickEvent();
        if (click != null) {
            require(click.getAction() == ClickEvent.Action.OPEN_URL, "pairing action");
            actions.add(click.getValue());
        }
    }

    private String last() { return text.get(text.size() - 1); }

    private Runnable take() throws InterruptedException {
        Runnable next = replies.poll(5, TimeUnit.SECONDS);
        require(next != null, "missing server callback");
        return next;
    }

    private void onWorker() {
        if (worker == null) worker = Thread.currentThread();
        require(Thread.currentThread() != owner && worker == Thread.currentThread(), "lifecycle thread changed");
    }

    private final class Session implements StudioLifecycle.Session {
        private final String name;
        private final CompletableFuture<Void> initial = new CompletableFuture<>();
        private final BlockingQueue<CompletableFuture<String>> samples = new LinkedBlockingQueue<>();
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch revoked = new CountDownLatch(1);
        private final CountDownLatch reading = new CountDownLatch(1);
        private final CountDownLatch closing = new CountDownLatch(1);
        private CountDownLatch gate;
        private CountDownLatch readGate;
        private CountDownLatch closeGate;
        private volatile String project;
        private volatile String active;
        private boolean cancelled;
        private boolean closed;
        private boolean failOpen;
        private int failures;
        private int calls;
        private volatile Snapshot snapshot;
        private int exports;

        Session(String name) { this.name = name; }

        @Override
        public void open(BooleanSupplier requested) throws IOException {
            onWorker();
            operations.add("open " + name);
            started.countDown();
            if (failOpen) throw new IOException("test-private");
            try {
                if (gate != null) require(gate.await(5, TimeUnit.SECONDS), "blocked open");
                cancelled = !requested.getAsBoolean();
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        }

        @Override public String pairingUrl() { require(!cancelled, "paired after stop"); return "test-" + name; }
        @Override public CompletableFuture<Void> initialPreview() { return initial; }
        @Override public String revision() { require(!closed, "read closed session"); return active; }
        @Override public String projectRevision() {
            onWorker();
            reading.countDown();
            await(readGate);
            return project;
        }

        @Override public void requestStop() {
            require(Thread.currentThread() == owner, "revocation delayed until worker");
            revoked.countDown();
        }

        private void await(CountDownLatch barrier) {
            try {
                if (barrier != null) require(barrier.await(10, TimeUnit.SECONDS), "fixture barrier timed out");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        }

        @Override
        public Snapshot exportable() { return snapshot; }

        @Override
        public StudioExports.Export export(Snapshot expected, BooleanSupplier authorize) throws IOException {
            onWorker();
            if (!authorize.getAsBoolean()) throw new IOException("The Studio owner or preview changed.");
            require(expected == snapshot, "stale input");
            exports++;
            return new StudioExports.Export(expected.revision(), expected.fingerprint(), 104729L);
        }

        @Override
        public CompletableFuture<String> sample(String revision, int x, int z) {
            onWorker();
            require(x == -17 && z == 23 && active.equals(revision), "wrong signed chunk or revision");
            calls++;
            var next = new CompletableFuture<String>();
            samples.add(next);
            return next;
        }

        CompletableFuture<String> request() throws InterruptedException {
            var request = samples.poll(5, TimeUnit.SECONDS);
            require(request != null, "missing sample");
            return request;
        }

        @Override
        public void close() {
            onWorker();
            operations.add("close " + name);
            if (failures-- > 0) throw new IllegalStateException("retry");
            closing.countDown();
            await(closeGate);
            require(!closed, "duplicate close");
            closed = true;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
