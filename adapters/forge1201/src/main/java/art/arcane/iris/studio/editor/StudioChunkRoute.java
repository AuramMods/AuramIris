package art.arcane.iris.studio.editor;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.studio.StudioChunkWire;
import art.arcane.iris.auram.studio.StudioPreviewSession;
import art.arcane.volmlib.util.editor.EditorRefusal;
import art.arcane.volmlib.util.editor.EditorTokens;
import art.arcane.volmlib.util.editor.service.EditorContext;
import art.arcane.volmlib.util.editor.service.EditorError;
import art.arcane.volmlib.util.editor.service.EditorReplies;
import art.arcane.volmlib.util.editor.transport.EditorRequest;
import art.arcane.volmlib.util.editor.transport.EditorResponse;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** A single paired editor may generate one chunk at a time, always from the applied workspace. */
public final class StudioChunkRoute {
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{64}");
    private static final long KEEP_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final EditorError.Code STALE = new EditorError.Code("stale-revision", 409);
    private static final EditorError.Code EXPIRED = new EditorError.Code("preview-expired", 409);
    private static final EditorError.Code UNAVAILABLE = new EditorError.Code("preview-unavailable", 422);

    private record Key(String token, String revision, int x, int z) {}
    private record Job(Key key, CompletableFuture<PreviewVolume> result) {}

    private final AuramEngine.Pack pack;
    private final StudioPreviewSession preview;
    private final AtomicBoolean reading = new AtomicBoolean();
    private volatile Job latest;
    private volatile boolean closed;

    public StudioChunkRoute(AuramEngine.Pack pack, StudioPreviewSession preview) {
        this.pack = pack;
        this.preview = preview;
    }

    CompletionStage<EditorResponse> handle(EditorContext<IrisEditorScope> context, LocalEditorHost host,
                                            String name, EditorRequest request,
                                            EditorTokens.Token<IrisEditorScope> token) throws EditorError {
        EditorChanges.reach(token, name);
        if (!name.equals(pack.dimensionKey()) || request.transport() != EditorRequest.Transport.DIRECT) {
            throw new EditorError(EditorError.Code.NOT_FOUND, "No local preview for this pack.");
        }
        JsonObject body = EditorReplies.body(request);
        EditorReplies.fields(body, Set.of("revision", "x", "z", "at"));
        Key key = new Key(token.id(), EditorReplies.string(body, "revision", REVISION),
                integer(body, "x", -1875000, 1874999), integer(body, "z", -1875000, 1874999));
        int at = body.has("at") ? integer(body, "at", 0, PreviewVolume.MAX_BYTES - 1) : 0;

        // Keep polls from filling the file lane. It reauthenticates before any disk access.
        if (!reading.compareAndSet(false, true)) throw busy();
        try {
            return context.files(token, current -> answer(context, host, key, at))
                    .whenComplete((response, error) -> reading.set(false));
        } catch (EditorError | RuntimeException | Error failure) {
            reading.set(false);
            throw failure;
        }
    }

    private EditorResponse answer(EditorContext<IrisEditorScope> context, LocalEditorHost host,
                                  Key key, int at) throws EditorError {
        authorize(context, host, key);
        Job job = latest;
        if (job != null && !job.result().isDone()) {
            if (!job.key().equals(key)) throw busy();
            return working();
        }

        // Recheck the authoring bytes on every delivery, including a delayed poll and later pieces.
        // A failed Apply hotload deliberately leaves the previous engine alive.
        String revision;
        try {
            revision = StudioPreviewRevision.read(pack.directory());
        } catch (IOException | RuntimeException invalidDraft) {
            throw unavailable();
        }
        if (!revision.equals(key.revision())) {
            throw new EditorError(STALE, "The applied pack changed. Refresh it before previewing.");
        }
        if (!revision.equals(preview.revision())) throw unavailable();

        if (job != null && job.key().equals(key)) {
            PreviewVolume volume;
            try {
                volume = job.result().getNow(null);
            } catch (CancellationException cancelled) {
                throw unavailable();
            } catch (CompletionException failure) {
                latest = null;
                if (failure.getCause() instanceof RejectedExecutionException) throw busy();
                if (failure.getCause() instanceof EditorError error) throw error;
                throw unavailable();
            }
            if (System.nanoTime() - volume.finished() < KEEP_NANOS) {
                EditorResponse piece = volume.piece(at);
                authorize(context, host, key);
                if (latest != job || !revision.equals(preview.revision())) {
                    throw new EditorError(STALE, "The preview changed. Refresh the pack.");
                }
                return piece;
            }
        }
        if (at != 0) throw new EditorError(EXPIRED, "Restart the chunk download.");
        authorize(context, host, key);
        start(key);
        return working();
    }

    private synchronized void start(Key key) throws EditorError {
        if (closed) throw unavailable();
        // The completion runs on the preview worker or, for an already finished result, the file
        // worker. Neither generation nor encoding blocks an HTTP handler or Minecraft's main thread.
        latest = new Job(key, preview.generate(key.revision(), key.x(), key.z()).thenApply(terrain -> {
            byte[] bytes = StudioChunkWire.encode(pack, key.x(), key.z(), terrain);
            try {
                return new PreviewVolume(pack, key.revision(), key.x(), key.z(), bytes);
            } catch (EditorError tooLarge) {
                throw new CompletionException(tooLarge);
            }
        }));
    }

    private void authorize(EditorContext<IrisEditorScope> context, LocalEditorHost host, Key key) throws EditorError {
        if (closed || !host.connected().getAsBoolean()) {
            throw new EditorError(EditorError.Code.UNAUTHORIZED, "The Studio owner disconnected.");
        }
        try {
            var current = context.tokens().stillValid(key.token());
            if (!current.has(IrisEditorScope.READ)) throw EditorError.scopeMissing(IrisEditorScope.READ);
            EditorChanges.reach(current, pack.dimensionKey());
        } catch (EditorRefusal ended) {
            throw EditorError.of(ended);
        }
    }

    private static int integer(JsonObject body, String name, int min, int max) throws EditorError {
        if (body.get(name) instanceof JsonPrimitive number && number.isNumber()) {
            try {
                int value = Integer.parseInt(number.getAsString());
                if (min <= value && value <= max) return value;
            } catch (NumberFormatException ignored) {
                // Reject fractions and overflow instead of rounding or wrapping a chunk index.
            }
        }
        throw invalid(name);
    }

    private static EditorError invalid(String name) {
        return new EditorError(EditorError.Code.INVALID_REQUEST, "Invalid preview " + name + ".");
    }

    private static EditorError busy() {
        return new EditorError(EditorError.Code.BUSY, "A Studio chunk is already being prepared.", 1000, null);
    }

    private static EditorError unavailable() {
        return new EditorError(UNAVAILABLE, "Preview unavailable. Wait for the applied pack or repair it and Apply.");
    }

    private static EditorResponse working() {
        JsonObject body = new JsonObject();
        body.addProperty("working", true);
        return EditorResponse.json(202, body);
    }

    synchronized void forget(String token) {
        if (latest != null && latest.key().token().equals(token)) clear();
    }

    synchronized void clear() {
        // The session, not this transport, owns and drains the actual generator.
        if (latest != null) latest.result().cancel(false);
        latest = null;
    }

    synchronized void close() {
        closed = true;
        clear();
    }
}
