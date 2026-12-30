package art.arcane.iris.auram.client;

import art.arcane.iris.auram.command.StudioRetirement;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.world.level.chunk.ChunkGenerator;

/** One pending client launch. Screen removal can win even after cleanup has queued its reply. */
public final class StudioLaunch implements AutoCloseable {
    private final CompletableFuture<Void> ready;
    private Runnable abandon;

    private StudioLaunch(CompletableFuture<Void> ready, Runnable abandon) {
        this.ready = ready;
        this.abandon = abandon;
    }

    public static Optional<StudioLaunch> creation(Supplier<ChunkGenerator> baked) {
        // Before allocation only the Create screen owns the settings, datapacks and export request.
        return pending(baked, () -> {});
    }

    /** An existing save has already opened its stem and storage lock. Release them if abandoned. */
    public static Optional<StudioLaunch> pending(Supplier<ChunkGenerator> generator, Runnable abandon) {
        return StudioRetirement.pendingLaunch(generator).map(ready -> new StudioLaunch(ready, abandon));
    }

    public void resume(Executor client, BooleanSupplier current, Runnable confirmed, Consumer<Throwable> failed) {
        // Only enqueue from the lifecycle worker. All ownership changes happen on the client.
        ready.whenComplete((ignored, failure) -> client.execute(() -> {
            if (abandon == null) return;
            if (!current.getAsBoolean()) {
                close();
            } else if (failure != null) {
                close();
                failed.accept(failure);
            } else {
                abandon = null;
                confirmed.run();
            }
        }));
    }

    @Override
    public void close() {
        if (abandon == null) return;
        Runnable release = abandon;
        abandon = null;
        ready.cancel(false);
        release.run();
    }
}
