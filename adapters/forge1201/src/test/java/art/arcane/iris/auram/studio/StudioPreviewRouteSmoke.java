package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.PreviewVolumeSmoke;
import com.google.gson.JsonObject;
import net.minecraft.core.RegistryAccess;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static art.arcane.iris.auram.studio.StudioEditorSmoke.FILE;
import static art.arcane.iris.auram.studio.StudioEditorSmoke.SITE;

/** Uses the ordinary editor pairing, request headers and apply counter. */
final class StudioPreviewRouteSmoke {
    private static final String PATH = "/packs/auram/preview";
    private static final int X = -168;
    private static final int Z = 91;

    private StudioPreviewRouteSmoke() {}

    static void real(StudioEditorSmoke client, StudioEditorSession session, AuramEngine.Pack pack) throws Exception {
        String revision = client.revision();
        JsonObject body = query(revision, X, Z);
        error(client.request("POST", "/packs/other/preview", body, 403), "folder-denied");
        body.addProperty("seed", "0");
        error(client.request("POST", PATH, body, 400), "invalid-request");
        body.remove("seed");
        body.addProperty("x", 1.25);
        error(client.request("POST", PATH, body, 400), "invalid-request");
        body.addProperty("x", 1875000);
        error(client.request("POST", PATH, body, 400), "invalid-request");
        body.addProperty("x", X);
        body.addProperty("at", 1);
        error(client.request("POST", PATH, body, 409), "preview-expired");
        refused(client, "0".repeat(64), 409, "stale-revision");

        byte[] bytes = download(client, pack, revision, X, Z);
        var terrain = session.preview().generate(revision, X, Z).get(120, TimeUnit.SECONDS);
        StudioChunkWireSmoke.verify(bytes, pack, X, Z, terrain::block, terrain::biome);
        require(revision.equals(client.revision()), "preview changed the pack");

        // A real wide-palette v1 record exceeds N's single-response cap after Base64 expansion.
        var tall = new AuramEngine.Pack(pack.directory(), "overworld", pack.seed(), -64, 1088, 1088, 62);
        byte[] wide = StudioChunkWire.encode(tall, X, Z,
                (x, y, z) -> "mod:block_" + ((y + 64) % 257), (x, y, z) -> "minecraft:plains");
        PreviewVolumeSmoke.verify(tall, revision, X, Z, wide);
    }

    static void refused(StudioEditorSmoke client, String revision, int status, String code) throws Exception {
        error(client.request("POST", PATH, query(revision, X, Z), status), code);
    }

    static byte[] download(StudioEditorSmoke client, AuramEngine.Pack pack, String revision, int x, int z)
            throws Exception {
        var bytes = new ByteArrayOutputStream();
        int total = -1;
        String digest = null;
        do {
            JsonObject body = query(revision, x, z);
            body.addProperty("at", bytes.size());
            JsonObject part = client.request("POST", PATH, body, 200);
            require(pack.dimensionKey().equals(part.get("pack").getAsString())
                    && revision.equals(part.get("revision").getAsString()), "wrong applied pack");
            require(part.getAsJsonPrimitive("seed").isString()
                    && Long.toString(pack.seed()).equals(part.get("seed").getAsString()), "lossy seed");
            require(x == part.get("x").getAsInt() && z == part.get("z").getAsInt(), "wrong chunk");
            if (total == -1) {
                total = part.get("bytes").getAsInt();
                digest = part.get("sha256").getAsString();
                require(total > 0 && total <= 8 << 20, "invalid chunk size");
            }
            require(total == part.get("bytes").getAsInt() && digest.equals(part.get("sha256").getAsString())
                    && bytes.size() == part.get("at").getAsInt(), "mixed pieces");
            byte[] piece = Base64.getDecoder().decode(part.get("volume").getAsString());
            require(piece.length > 0 && piece.length <= 704 << 10, "wrong piece size");
            bytes.write(piece);
        } while (bytes.size() < total);
        byte[] raw = bytes.toByteArray();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        require(raw.length == total && sha.equals(digest), "volume changed in transit");
        return raw;
    }

    static void busy(StudioEditorService.Owner owner, Path root, AuramEngine.Pack source, RegistryAccess access)
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stopping = new CountDownLatch(1);
        var drain = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var client = new StudioEditorSmoke();
        try (var session = new StudioEditorSession((pack, registries, server) ->
                new StudioPreviewSession(pack.directory(), storage -> new StudioPreviewSession.Preview() {
                    private final AuramEngine engine = AuramEngine.openPreview(storage, pack, registries, server);
                    @Override public AuramEngine.Terrain generate(int x, int z) {
                        require(Thread.currentThread() != server, "generation on server thread");
                        boolean first = calls.incrementAndGet() == 1;
                        (first ? entered : stopping).countDown();
                        try {
                            require((first ? release : drain).await(30, TimeUnit.SECONDS), "blocked preview timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                        return engine.generate(x, z);
                    }
                    @Override public void requestStop() { engine.requestPreviewStop(); }
                    @Override public void close() { engine.close(); }
                }))) {
            session.open(owner, root, source, SITE, access, Thread.currentThread());
            session.initialPreview().get(120, TimeUnit.SECONDS);
            client.pair(session.editor(), IrisPlatforms.get());
            String revision = client.revision();
            Path dimension = session.project().resolve(FILE);
            byte[] initial = Files.readAllBytes(dimension);
            try {
                JsonObject asked = query(revision, X, Z);
                require(client.request("POST", PATH, asked, 202).get("working").getAsBoolean(), "missing working");
                require(entered.await(15, TimeUnit.SECONDS), "generation did not start");
                require(client.request("POST", PATH, asked, 202).get("working").getAsBoolean(), "poll did not join");
                error(client.request("POST", PATH, query(revision, X + 1, Z), 503), "busy");
                require(revision.equals(client.revision()), "blocked generation held the editor");
                // Apply has committed, but its exact reload is queued behind the first generation.
                String edit = new String(initial, StandardCharsets.UTF_8) + "\n";
                String change = client.submit(revision, edit.getBytes(StandardCharsets.UTF_8));
                JsonObject pending = client.awaitChange(change, "reloading");
                String committed = client.revision();
                require(!pending.has("hotload") && !committed.equals(revision)
                        && revision.equals(session.preview().revision()), "premature reload result");

                // Another author writes before the queued preview can take its snapshot.
                Files.writeString(dimension, edit + "\n");
                release.countDown();
                JsonObject done = client.awaitChange(change, "done");
                require(committed.equals(done.get("revision").getAsString())
                        && done.getAsJsonArray("hotload").get(0).getAsString().contains("changed since revision " + committed)
                        && revision.equals(session.preview().revision()), "Apply reloaded a different revision");
                refused(client, revision, 409, "stale-revision");
                require(calls.get() == 1, "duplicate generation");
            } finally {
                release.countDown();
                Files.write(dimension, initial);
            }

            // A second request is still generating when the lifecycle worker closes the editor.
            StudioEditorService editor = session.editor();
            StudioPreviewSession preview = session.preview();
            CompletableFuture<Void> closing;
            try {
                client.request("POST", PATH, query(revision, X + 1, Z), 202);
                require(stopping.await(15, TimeUnit.SECONDS), "second generation did not start");
                session.requestStop();
                // The socket is still bound and the pairing token has not yet been revoked.
                client.request("GET", "/packs/auram", null, 401);
                client.request("POST", PATH, query(revision, X + 1, Z), 401);
                session.disconnect(null);
                StudioSiteStandaloneTest.stopped(editor.apiOrigin());
                closing = CompletableFuture.runAsync(session::close);
                require(preview.revision() == null && !closing.isDone() && IrisPlatforms.isBound(),
                        "did not retain platform while draining paired generation");
                try {
                    editor.pairingUrl();
                    throw new AssertionError("pairing survived stop");
                } catch (IllegalStateException expected) {
                    // Admission is closed even though the preview still owns the engine.
                }
            } finally {
                drain.countDown();
            }
            closing.get(90, TimeUnit.SECONDS);
            require(calls.get() == 2 && !IrisPlatforms.isBound(), "incomplete paired shutdown");
        }
    }

    private static JsonObject query(String revision, int x, int z) {
        JsonObject body = new JsonObject();
        body.addProperty("revision", revision);
        body.addProperty("x", x);
        body.addProperty("z", z);
        return body;
    }

    private static void error(JsonObject body, String code) {
        require(!body.has("volume") && code.equals(body.getAsJsonObject("error").get("code").getAsString()),
                "expected " + code);
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
