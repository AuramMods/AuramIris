package art.arcane.iris.auram.command;

import art.arcane.iris.auram.client.StudioLaunch;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.generator.StudioWorldPin;
import art.arcane.iris.auram.studio.StudioExports;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.FileUtil;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.storage.LevelStorageSource;

/** Called by IrisStudioPinChecks after creating a real owner export. No client or clock required. */
public final class StudioCreationChecks {
    private StudioCreationChecks() {}

    // Expire just one launch copy while the Studio owner is still holding its original future.
    private static final class Retirement extends CompletableFuture<Void> {
        private CompletableFuture<Void> latest;

        @Override
        public CompletableFuture<Void> copy() {
            latest = super.copy();
            return latest;
        }
    }

    public static void run(IrisChunkGenerator preset, NoiseBasedChunkGenerator normal, LevelStorageSource saves,
                           Path iris, UUID owner, String fingerprint, long seed) throws IOException {
        String name = "Studio retry";
        Path world = saves.getBaseDir().resolve(name);
        var replies = new ArrayDeque<Runnable>();
        var allocations = new AtomicInteger();
        var failures = new AtomicInteger();
        var retired = new Retirement();
        StudioRetirement.track(retired);
        try (var selected = preset.withStudioExport(owner, fingerprint);
             var baked = selected.apply(normal); var retry = selected.apply(normal)) {
            require(StudioLaunch.creation(() -> normal).isEmpty(), "delayed Normal creation");
            var bundled = StudioLaunch.creation(() -> preset).orElseThrow();
            bundled.resume(replies::add, () -> true, () -> { throw new AssertionError("created bundled world"); },
                    failure -> { throw new AssertionError(failure); });
            bundled.close();
            replies.remove().run();

            Runnable premature = () -> { throw new AssertionError("resumed abandoned confirmation"); };
            // Reopen owns real inputs on the same screen path. Replacement must release once,
            // and a successful handoff must never close the inputs vanilla now owns.
            var releases = new AtomicInteger();
            var opens = new AtomicInteger();
            var replaced = StudioLaunch.pending(() -> baked, releases::incrementAndGet).orElseThrow();
            replaced.resume(replies::add, () -> false, premature, failure -> { throw new AssertionError(failure); });
            var opened = StudioLaunch.pending(() -> baked, releases::incrementAndGet).orElseThrow();
            opened.resume(replies::add, () -> true, opens::incrementAndGet, failure -> { throw new AssertionError(failure); });

            var escaped = StudioLaunch.creation(() -> baked).orElseThrow();
            escaped.resume(replies::add, () -> true, premature, failure -> { throw new AssertionError(failure); });
            escaped.close(); // Escape removes the wait screen, returning to the original Create screen.
            escaped.close();
            replies.remove().run();
            require(Files.notExists(world) && selected.hasStudioRequest(owner) && !retired.isDone(),
                    "Escape reserved a folder, spent the selection or signalled shutdown");

            var expired = StudioLaunch.creation(() -> baked).orElseThrow();
            expired.resume(replies::add, () -> true, premature, failure -> {
                require(failure instanceof TimeoutException, "wrong expiry reason");
                failures.incrementAndGet();
            });
            retired.latest.completeExceptionally(new TimeoutException());
            replies.remove().run();
            require(failures.get() == 1 && !retired.isDone() && selected.hasStudioRequest(owner)
                    && Files.notExists(world), "timeout changed the save, selection or retirement");
            require(FileUtil.findAvailableName(saves.getBaseDir(), name, "").equals(name), "numbered retry folder");

            // Queue a stale confirmation and a retry. Only the last visible screen may allocate.
            var stale = StudioLaunch.creation(() -> baked).orElseThrow();
            stale.resume(replies::add, () -> true, premature, failure -> { throw new AssertionError(failure); });
            var accepted = StudioLaunch.creation(() -> retry).orElseThrow();
            accepted.resume(replies::add, () -> true, () -> {
                require(allocations.incrementAndGet() == 1, "allocated twice");
                require(StudioLaunch.creation(() -> retry).isEmpty(), "recursive wait on resume");
                try (var access = saves.createAccess(name)) {
                    var allocated = Optional.of(access);
                    require(StudioWorldPin.publish(allocated, selected, retry, owner, seed, () -> iris,
                            failure -> { throw new AssertionError(failure); }) == allocated, "lost exact grant");
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }, failure -> { throw new AssertionError(failure); });
            require(replies.isEmpty() && allocations.get() == 0 && Files.notExists(world), "early directory");
            retired.complete(null);
            stale.close(); // Completion posted to the client before removal. Its runnable has not executed.
            require(replies.size() == 4 && Files.notExists(world), "allocated on the completion thread");
            while (!replies.isEmpty()) {
                Runnable next = replies.remove();
                next.run();
                next.run();
            }
            accepted.close();
            replaced.close();
            opened.close();
            require(releases.get() == 1 && opens.get() == 1, "reopen released or resumed the wrong inputs");
            require(allocations.get() == 1 && !selected.hasStudioRequest(owner)
                    && !baked.hasStudioRequest(owner) && !retry.hasStudioRequest(owner), "grant was reusable");
            require(StudioExports.require(world, fingerprint, seed).seed() == seed, "missing exact save-local pin");
        } finally {
            retired.complete(null);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
