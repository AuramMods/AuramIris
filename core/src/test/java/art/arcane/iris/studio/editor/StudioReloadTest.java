package art.arcane.iris.studio.editor;

import com.google.gson.JsonArray;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StudioReloadTest {
    private static final String REVISION = "a".repeat(64);

    private static OpenStudios.Studio studio(CompletableFuture<Void> result) {
        return new OpenStudios.Studio(Path.of("demo"), () -> result);
    }

    private static OpenStudios.Studio failing(String message) {
        return studio(CompletableFuture.failedFuture(new IllegalStateException(message)));
    }

    @Test public void reloadedWorldsReportNothing() {
        assertEquals(new JsonArray(), StudioReload.run(List.of(studio(CompletableFuture.completedFuture(null)),
                studio(CompletableFuture.completedFuture(null))), REVISION).result().getNow(null));
    }

    @Test public void theReasonIsReadableAndNamedOnce() {
        IOException reason = new IOException("Studio pack update is invalid:\nbiomes/cold.json");
        IllegalStateException repeated = new IllegalStateException(reason.getMessage(), reason);
        IllegalStateException outer = new IllegalStateException("Iris studio hotload failed for demo", repeated);

        JsonArray errors = StudioReload.run(List.of(
                studio(CompletableFuture.failedFuture(new CompletionException(outer)))), REVISION).result().getNow(null);

        assertEquals("[\"Iris studio hotload failed for demo: Studio pack update is invalid: biomes/cold.json\"]", errors.toString());
    }

    @Test public void aReloadThatNeverStartedIsAnError() {
        OpenStudios.Studio refused = new OpenStudios.Studio(Path.of("demo"), () -> {
            throw new IllegalStateException("Studio is not ready for hotload.");
        });

        assertEquals("[\"Studio is not ready for hotload.\"]", StudioReload.run(List.of(refused), REVISION).result().getNow(null).toString());
    }

    @Test public void elapsedWaitBudgetDoesNotSettleTheBackendFuture() {
        // Model the old timed get reaching its deadline immediately, without sleeping for 60 s.
        CompletableFuture<Void> late = new CompletableFuture<>() {
            @Override public Void get(long timeout, TimeUnit unit) throws TimeoutException {
                throw new TimeoutException("still running");
            }
        };
        StudioReload reload = StudioReload.run(List.of(studio(late)), REVISION);
        assertFalse(reload.result().isDone());
        late.complete(null);
        assertEquals(new JsonArray(), reload.result().getNow(null));
    }

    @Test public void waitsForEveryReaderAndKeepsFailureOrder() {
        CompletableFuture<Void> slow = new CompletableFuture<>();
        CompletableFuture<Void> other = new CompletableFuture<>();
        StudioReload reload = StudioReload.run(List.of(studio(slow), failing("No biome."), studio(other)), REVISION);
        assertFalse(reload.result().isDone());
        other.complete(null);
        assertFalse(reload.result().isDone());
        slow.completeExceptionally(new IOException("No generator."));
        assertEquals("[\"No generator.\",\"No biome.\"]", reload.result().getNow(null).toString());
    }

    @Test public void closingOnlySettlesPendingObservations() {
        CompletableFuture<Void> slow = new CompletableFuture<>();
        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        StudioReload reload = StudioReload.run(List.of(failing("No biome."), studio(cancelled.thenRun(() -> {})), studio(slow)), REVISION);
        cancelled.cancel(false);
        assertFalse(reload.result().isDone());
        reload.close();
        String expected = "[\"No biome.\",\"The studio world was closed before it reloaded.\","
                + "\"The editor closed before the studio world reloaded.\"]";
        assertEquals(expected, reload.result().getNow(null).toString());
        assertFalse(slow.isDone());
        slow.complete(null);
        assertEquals(expected, reload.result().getNow(null).toString());
    }

    @Test public void theAnswerFitsTheLimitOfStudio() {
        List<OpenStudios.Studio> many = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            many.add(failing(index + "<".repeat(5_000)));
        }

        String answer = StudioReload.run(many, REVISION).result().getNow(null).toString();

        assertTrue(answer.getBytes(StandardCharsets.UTF_8).length < 15_000);
        assertTrue(answer.contains("..."));
    }
}
