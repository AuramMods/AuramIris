package art.arcane.iris.studio.editor;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.volmlib.util.editor.service.EditorError;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

public final class PreviewVolumeSmoke {
    private PreviewVolumeSmoke() {}

    public static void verify(AuramEngine.Pack pack, String revision, int x, int z, byte[] bytes) throws EditorError {
        var volume = new PreviewVolume(pack, revision, x, z, bytes);
        var received = new ByteArrayOutputStream();
        int count = 0;
        while (received.size() < bytes.length) {
            var body = volume.piece(received.size()).body().orElseThrow().getAsJsonObject();
            if (body.toString().getBytes(StandardCharsets.UTF_8).length > 1 << 20
                    || body.get("at").getAsInt() != received.size() || body.get("bytes").getAsInt() != bytes.length
                    || !body.get("sha256").getAsString().equals(EditorSnapshot.digest(bytes))) {
                throw new AssertionError("invalid preview piece");
            }
            byte[] piece = Base64.getDecoder().decode(body.get("volume").getAsString());
            if (piece.length == 0) throw new AssertionError("empty preview piece");
            received.writeBytes(piece);
            count++;
        }
        if (count != 2 || !Arrays.equals(received.toByteArray(), bytes)) throw new AssertionError("split volume");
        try {
            volume.piece(bytes.length);
            throw new AssertionError("accepted end offset");
        } catch (EditorError expected) {
            if (!expected.code().equals(EditorError.Code.INVALID_REQUEST)) throw expected;
        }
        try {
            new PreviewVolume(pack, revision, x, z, new byte[PreviewVolume.MAX_BYTES + 1]);
            throw new AssertionError("retained oversized volume");
        } catch (EditorError expected) {
            if (!expected.code().equals(EditorError.Code.TOO_LARGE)) throw expected;
        }
    }
}
