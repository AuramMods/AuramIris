package art.arcane.iris.studio.editor;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.volmlib.util.editor.service.EditorError;
import art.arcane.volmlib.util.editor.transport.EditorResponse;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.Base64;

/** One uncompressed IRISDUMP. All positions and the digest refer to raw bytes. */
final class PreviewVolume {
    static final int MAX_BYTES = 8 << 20;
    private final long finished;
    private final byte[] bytes;
    private final JsonObject metadata = new JsonObject();

    PreviewVolume(AuramEngine.Pack pack, String revision, int x, int z, byte[] bytes) throws EditorError {
        if (bytes.length > MAX_BYTES) {
            throw new EditorError(EditorError.Code.TOO_LARGE, "The preview is too large.");
        }
        this.bytes = bytes;
        metadata.addProperty("pack", pack.dimensionKey());
        metadata.addProperty("revision", revision);
        metadata.addProperty("seed", Long.toString(pack.seed()));
        metadata.addProperty("x", x);
        metadata.addProperty("z", z);
        metadata.addProperty("bytes", bytes.length);
        metadata.addProperty("sha256", EditorSnapshot.digest(bytes));
        finished = System.nanoTime();
    }

    long finished() { return finished; }

    EditorResponse piece(int at) throws EditorError {
        if (at < 0 || at >= bytes.length) {
            throw new EditorError(EditorError.Code.INVALID_REQUEST, "Invalid preview at.");
        }
        // 704 KiB raw plus Base64 and bounded ASCII metadata fit N's 1 MiB direct response cap.
        int end = Math.min(bytes.length, at + EditorParts.PIECE);
        JsonObject body = metadata.deepCopy();
        body.addProperty("at", at);
        body.addProperty("volume", Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, at, end)));
        return EditorResponse.json(200, body);
    }
}
