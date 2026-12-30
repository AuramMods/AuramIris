package art.arcane.iris.auram.studio;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.apache.http.ExceptionLogger;
import org.apache.http.Header;
import org.apache.http.HttpInetConnection;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.config.ConnectionConfig;
import org.apache.http.config.MessageConstraints;
import org.apache.http.config.SocketConfig;
import org.apache.http.entity.EntityTemplate;
import org.apache.http.impl.bootstrap.HttpServer;
import org.apache.http.impl.bootstrap.ServerBootstrap;
import org.apache.http.protocol.HttpContext;
import org.apache.http.protocol.HttpCoreContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.BindException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Static assets for an explicitly authorized local Studio session. No editor state is served here. */
public final class StudioSite implements AutoCloseable {
    private static final String PREFIX = "/META-INF/auramiris/studio/";
    private static final String HOST = "127.0.0.1";
    private final HttpServer server;
    private final URI origin;
    private boolean closed;

    private StudioSite(HttpServer server) {
        this.server = server;
        origin = URI.create("http://" + HOST + ":" + server.getLocalPort());
    }

    /** Call on the lifecycle worker after authorizing the integrated owner. */
    public static StudioSite open(Path studioRoot) throws IOException {
        return open(studioRoot, StudioSite.class::getResource);
    }

    static StudioSite open(Path studioRoot, Function<String, URL> resources) throws IOException {
        Assets assets = Assets.load(resources);
        Path root = Files.createDirectories(studioRoot);
        if (Files.isSymbolicLink(root)) throw new IOException("Expected a separate Studio directory.");
        Path file = root.resolve(".studio-site-port");
        int port = readPort(file);
        var limits = MessageConstraints.custom().setMaxLineLength(8192).setMaxHeaderCount(100).build();
        HttpServer server = ServerBootstrap.bootstrap()
                .setLocalAddress(InetAddress.getByName(HOST))
                .setListenerPort(port)
                .setSocketConfig(SocketConfig.custom().setSoTimeout(10000).setSoReuseAddress(true).build())
                .setConnectionConfig(ConnectionConfig.custom().setMessageConstraints(limits).build())
                .setExceptionLogger(ExceptionLogger.NO_OP)
                .registerHandler("*", assets::serve)
                .create();
        try {
            server.start();
            // The browser stores drafts by origin. Never replace the choice of a concurrent first open.
            if (port == 0) {
                Files.writeString(file, server.getLocalPort() + "\n", StandardCharsets.US_ASCII,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            }
            return new StudioSite(server);
        } catch (IOException | RuntimeException | Error failure) {
            server.shutdown(0, TimeUnit.SECONDS);
            if (port != 0 && failure instanceof BindException) {
                BindException busy = new BindException("Studio port " + port
                        + " is unavailable. Free the port and retry to keep access to browser drafts.");
                busy.initCause(failure);
                throw busy;
            }
            throw failure;
        }
    }

    private static int readPort(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            String value = new String(input.readNBytes(7), StandardCharsets.US_ASCII);
            if (value.matches("[1-9][0-9]{0,4}\n?")) {
                int port = Integer.parseInt(value.trim());
                if (port <= 65535) return port;
            }
            throw new IOException("Invalid saved Studio port. Restore the original port to keep browser drafts.");
        } catch (NoSuchFileException firstOpen) {
            return 0;
        }
    }

    public synchronized URI origin() {
        if (closed) throw new IllegalStateException("Studio site is closed.");
        return origin;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        server.shutdown(0, TimeUnit.SECONDS);
        try {
            server.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        closed = true;
    }

    private record Assets(Map<String, URL> paths) {
        // site.py emits ASCII paths. Never pass a request target to a file or class loader.
        private static final Pattern NAME = Pattern.compile(
                "index\\.html|(?:static|packages|brand)(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+");

        static Assets load(Function<String, URL> resources) throws IOException {
            URL manifest = resources.apply(PREFIX + "files.json");
            if (manifest == null) throw new IOException("Missing bundled Studio files.json.");
            Map<String, URL> paths = new HashMap<>();
            paths.put("/files.json", manifest);
            try (var reader = new InputStreamReader(manifest.openStream(), StandardCharsets.UTF_8)) {
                JsonElement data = JsonParser.parseReader(reader);
                if (!data.isJsonObject()) throw new IOException("Invalid Studio asset manifest.");
                for (String name : data.getAsJsonObject().keySet()) {
                    if (!NAME.matcher(name).matches()) throw new IOException("Invalid Studio asset name.");
                    URL asset = resources.apply(PREFIX + name);
                    if (asset == null) throw new IOException("Missing bundled Studio asset " + name);
                    paths.put("/" + name, asset);
                }
            } catch (JsonParseException invalid) {
                throw new IOException("Invalid Studio asset manifest.", invalid);
            }
            URL index = paths.get("/index.html");
            if (index == null) throw new IOException("Missing bundled Studio index.html.");
            paths.put("/", index);
            return new Assets(Map.copyOf(paths));
        }

        void serve(HttpRequest request, HttpResponse response, HttpContext context) {
            response.setHeader("Cache-Control", "no-store");
            Header[] hosts = request.getHeaders("Host");
            int port = HttpCoreContext.adapt(context).getConnection(HttpInetConnection.class).getLocalPort();
            if (hosts.length != 1 || !(HOST + ":" + port).equals(hosts[0].getValue())) {
                response.setStatusCode(400);
                return;
            }
            String method = request.getRequestLine().getMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                response.setHeader("Allow", "GET, HEAD");
                response.setStatusCode(405);
                return;
            }
            String path = request.getRequestLine().getUri();
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            URL asset = paths.get(path);
            if (asset == null) {
                response.setStatusCode(404);
                return;
            }

            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Referrer-Policy", "no-referrer");
            response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
            // N's inline bootstrap, Blob workers and eval-based noise fallback must run offline.
            response.setHeader("Content-Security-Policy", "default-src 'self'; base-uri 'self'; "
                    + "object-src 'none'; frame-ancestors 'none'; form-action 'none'; "
                    + "script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; worker-src 'self' blob:; "
                    + "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; "
                    + "connect-src 'self' http://127.0.0.1:* ws://127.0.0.1:* blob: data:");
            if (path.startsWith("/static/")) {
                response.setHeader("Cache-Control", "private, max-age=31536000, immutable");
            }
            // HttpCore skips writeTo on HEAD. Large regions and script-wrapped gzip data stream unchanged.
            EntityTemplate body = new EntityTemplate(output -> {
                try (InputStream input = asset.openStream()) {
                    input.transferTo(output);
                }
            });
            body.setChunked(true);
            body.setContentType(mimeType(path));
            response.setEntity(body);
        }

        private static String mimeType(String path) {
            if (path.equals("/")) return "text/html; charset=utf-8";
            return switch (path.substring(path.lastIndexOf('.') + 1)) {
                case "html" -> "text/html; charset=utf-8";
                case "js", "mjs" -> "text/javascript; charset=utf-8";
                case "json" -> "application/json; charset=utf-8";
                case "wasm" -> "application/wasm";
                case "woff2" -> "font/woff2";
                case "woff" -> "font/woff";
                case "css" -> "text/css; charset=utf-8";
                case "txt" -> "text/plain; charset=utf-8";
                case "png" -> "image/png";
                case "jpg", "jpeg" -> "image/jpeg";
                case "ico" -> "image/x-icon";
                case "webp" -> "image/webp";
                case "svg" -> "image/svg+xml";
                case "gz" -> "application/gzip";
                default -> "application/octet-stream";
            };
        }
    }
}
