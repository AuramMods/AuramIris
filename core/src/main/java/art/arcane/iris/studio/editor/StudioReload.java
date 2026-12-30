package art.arcane.iris.studio.editor;

import com.google.gson.JsonArray;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Hotloads the studio worlds of a changed pack and collects why one could not take the files over. */
final class StudioReload {
    // Studio reads at most 16 KiB of an answer, and one character can take six bytes in it.
    private static final int MAX_ERRORS = 3;
    private static final int MAX_LENGTH = 800;

    private final List<CompletableFuture<String>> outcomes = new ArrayList<>();
    private final CompletableFuture<JsonArray> result;

    private StudioReload(List<OpenStudios.Studio> studios, String revision) {
        for (OpenStudios.Studio studio : studios) {
            try {
                outcomes.add(studio.reload().apply(revision).handle((ignored, failure) -> error(failure)));
            } catch (RuntimeException | Error failure) {
                outcomes.add(CompletableFuture.completedFuture(error(failure)));
            }
        }
        result = CompletableFuture.allOf(outcomes.toArray(CompletableFuture<?>[]::new))
                .thenApply(ignored -> errors());
    }

    static StudioReload run(List<OpenStudios.Studio> studios, String revision) {
        return new StudioReload(studios, revision);
    }

    /** Empty only when all submitted reloads succeeded. No timer or polling request drives completion. */
    CompletableFuture<JsonArray> result() {
        return result;
    }

    /** Settle our observations only. The backend still owns draining its engines. */
    void close() {
        for (CompletableFuture<String> outcome : outcomes) {
            outcome.complete("The editor closed before the studio world reloaded.");
        }
    }

    private JsonArray errors() {
        Set<String> errors = new LinkedHashSet<>();
        for (CompletableFuture<String> outcome : outcomes) {
            String error = outcome.getNow(null);
            if (error != null && errors.size() < MAX_ERRORS) {
                errors.add(error);
            }
        }
        JsonArray messages = new JsonArray();
        errors.forEach(messages::add);
        return messages;
    }

    private static String error(Throwable failure) {
        if (failure == null) return null;
        try {
            if (failure instanceof CancellationException
                    || (failure instanceof CompletionException || failure instanceof ExecutionException)
                    && failure.getCause() instanceof CancellationException) {
                return "The studio world was closed before it reloaded.";
            }
            return describe(failure);
        } catch (RuntimeException malformed) {
            // A third-party exception may itself throw from getMessage(). Still release this pack.
            return failure.getClass().getName();
        }
    }

    private static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder();
        Set<Throwable> seen = new LinkedHashSet<>();
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            boolean wrapper = cause.getCause() != null
                    && (cause instanceof CompletionException || cause instanceof ExecutionException);
            String message = cause.getMessage();
            if (wrapper || message == null || message.isBlank() || text.indexOf(message) >= 0) {
                continue;
            }
            text.append(text.isEmpty() ? "" : ": ").append(message);
        }
        String line = text.isEmpty() ? failure.getClass().getSimpleName() : text.toString();
        line = line.replaceAll("\\p{Cntrl}+", " ").strip();
        return line.length() > MAX_LENGTH ? line.substring(0, MAX_LENGTH - 3) + "..." : line;
    }
}
