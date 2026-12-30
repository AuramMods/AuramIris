package art.arcane.iris.auram.studio;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Function;

/** Run standalone on Java 17 with game libraries. Add --bundled to also check the packaged N client. */
public final class StudioSiteStandaloneTest {
    private static final String APP = "static/app/123456abcdef/";
    private static final String NOISE = "static/noise/123456abcdef/";
    private static final String FONT = "packages/arcane_ui_jaspr/fonts/lucide.woff2";
    private static final String WORKER = "static/data/worker.123456abcdef.js";
    private static final String REGION = "static/regions/123456abcdef/standard.js";
    private static final Map<String, byte[]> FILES = Map.ofEntries(
            Map.entry("index.html", bytes("<!doctype html><title>Iris Studio</title>")),
            Map.entry(APP + "main.js", bytes("window.irisFiles = {};")),
            Map.entry(APP + "main.js_1.part.js", bytes("self.part = 1;")),
            Map.entry(WORKER, bytes("window.irisWorker = function(){};")),
            Map.entry(NOISE + "wasm.js", bytes("document.currentScript.receive(\"H4sI\");")),
            Map.entry(NOISE + "noise.wasm", new byte[]{0, 97, 115, 109, 1, 0, 0, 0}),
            Map.entry(REGION, new byte[1024 * 1024 + 7]),
            Map.entry(FONT, bytes("wOF2")),
            Map.entry("brand/favicon.ico", new byte[]{0, 0, 1, 0}),
            Map.entry("static/stills/123456abcdef/standard.webp", bytes("RIFF")),
            Map.entry("static/data/catalog.json", bytes("{\"label\":\"Studio\"}")));

    public static void main(String[] args) throws Exception {
        Path scratch = Files.createTempDirectory("studio-site-");
        try {
            Path bundle = Files.createDirectory(scratch.resolve("bundle"));
            Path web = Files.createDirectories(bundle.resolve("META-INF/auramiris/studio"));
            JsonObject manifest = new JsonObject();
            for (var entry : FILES.entrySet()) {
                Path file = web.resolve(entry.getKey());
                Files.createDirectories(file.getParent());
                Files.write(file, entry.getValue());
                manifest.addProperty(entry.getKey(), digest(entry.getValue()));
            }
            Files.writeString(web.resolve("files.json"), manifest.toString());
            Files.writeString(web.resolve("static/unlisted.json"), "not an asset");
            Files.writeString(web.resolveSibling("NOTICE.txt"), "outside the site");
            Path root = Files.createDirectory(scratch.resolve("studio"));
            Files.writeString(root.resolve(".studio-identity-overworld.json"), "private fixture");
            Files.writeString(Files.createDirectories(root.resolve("packs/overworld")).resolve("pack.json"), "{}");
            try (var loader = new URLClassLoader(new URL[]{bundle.toUri().toURL()}, null)) {
                exercise(root, name -> loader.getResource(name.substring(1)));
            }
            if (Arrays.asList(args).contains("--bundled")) bundled(scratch.resolve("real"));
            System.out.println("StudioSiteStandaloneTest passed");
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static void exercise(Path root, Function<String, URL> resources) throws Exception {
        Path port = root.resolve(".studio-site-port");
        StudioSite first = StudioSite.open(root, resources);
        URI origin;
        try (first) {
            origin = first.origin();
            check(origin.toString().equals("http://127.0.0.1:" + origin.getPort()), "IPv4 origin");
            check(Files.readString(port).trim().equals(Integer.toString(origin.getPort())), "saved port");
            check(Arrays.equals(get(origin, "", "text/html"), FILES.get("index.html")), "root");
            for (var entry : FILES.entrySet()) {
                String name = entry.getKey();
                check(Arrays.equals(get(origin, name, type(name)), entry.getValue()), "changed bytes " + name);
            }
            check(Arrays.equals(get(origin, WORKER + "?retry=123", "text/javascript"), FILES.get(WORKER)), "retry");
            check(request(origin, "HEAD", APP + "main.js", 200, "text/javascript").length == 0, "HEAD body");
            request(origin, "POST", "", 405, null);
            for (String path : new String[]{"missing", "static/missing.js", "static/unlisted.json", "static/",
                    "packs/overworld/pack.json", ".studio-site-port", ".studio-identity-overworld.json",
                    "%2e%2e/NOTICE.txt", "META-INF/auramiris/NOTICE.txt"}) {
                request(origin, "GET", path, 404, null);
                request(origin, "HEAD", path, 404, null);
            }
            try (StudioSite duplicate = StudioSite.open(root, resources)) {
                check(duplicate.origin().equals(origin), "busy port changed origin");
                throw new AssertionError("busy port allowed a second site");
            } catch (BindException expected) {
                check(expected.getMessage().contains(Integer.toString(origin.getPort())), "busy port guidance");
            }
            get(origin, "", "text/html");
        }
        first.close();
        try {
            first.origin();
            throw new AssertionError("closed site still advertised an origin");
        } catch (IllegalStateException expected) {
            // A closed session must not hand out stale links.
        }
        stopped(origin);
        try (StudioSite second = StudioSite.open(root, resources)) {
            check(origin.equals(second.origin()), "origin changed after restart");
            get(second.origin(), "", "text/html");
        }
        stopped(origin);
        Files.writeString(port, "0\n");
        try (StudioSite unexpected = StudioSite.open(root, resources)) {
            throw new AssertionError("invalid port replaced with " + unexpected.origin().getPort());
        } catch (IOException expected) {
            check(Files.readString(port).equals("0\n"), "invalid port overwritten");
        }
    }

    static void stopped(URI origin) throws IOException {
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(origin.getHost(), origin.getPort()), 2000);
            throw new AssertionError("site listener still open");
        } catch (ConnectException expected) {
            // The operating system refused the new connection.
        }
    }

    private static void bundled(Path root) throws Exception {
        try (StudioSite site = StudioSite.open(root)) {
            URI origin = site.origin();
            byte[] data = get(origin, "files.json", "application/json");
            var manifest = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
            for (var entry : manifest.entrySet()) {
                String name = entry.getKey();
                check(digest(get(origin, name, type(name))).equals(entry.getValue().getAsString()),
                        "manifest mismatch " + name);
            }
            check(digest(get(origin, "", "text/html")).equals(manifest.get("index.html").getAsString()), "index");
            System.out.println("Verified " + manifest.size() + " bundled Studio assets");
        }
    }

    private static String type(String path) {
        if (path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".wasm")) return "application/wasm";
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (path.endsWith(".webp")) return "image/webp";
        if (path.endsWith(".ico")) return "image/x-icon";
        return null;
    }

    private static byte[] get(URI origin, String name, String type) throws IOException {
        return request(origin, "GET", name, 200, type);
    }

    private static byte[] request(URI origin, String method, String name, int expected, String type) throws IOException {
        var http = (HttpURLConnection) URI.create(origin + "/" + name).toURL().openConnection(Proxy.NO_PROXY);
        http.setConnectTimeout(3000);
        http.setReadTimeout(15000);
        http.setInstanceFollowRedirects(false);
        http.setRequestMethod(method);
        try {
            check(http.getResponseCode() == expected, "unexpected " + method + " status " + http.getResponseCode());
            if (expected != 200) return new byte[0];
            if (type != null) check(type.equals(http.getContentType().split(";")[0]), "wrong type " + name);
            check(http.getContentEncoding() == null, "unexpected content encoding");
            check("no-referrer".equals(http.getHeaderField("Referrer-Policy")), "referrer policy");
            check(http.getHeaderField("Access-Control-Allow-Origin") == null, "unexpected CORS");
            String policy = http.getHeaderField("Content-Security-Policy");
            check(policy.contains("worker-src 'self' blob:") && policy.contains("ws://127.0.0.1:*")
                    && policy.contains("http://127.0.0.1:*"), "browser transport policy");
            try (InputStream body = http.getInputStream()) {
                return body.readAllBytes();
            }
        } finally {
            http.disconnect();
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String digest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
