package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatform;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.iris.spi.PlatformScheduler;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import net.minecraft.server.packs.resources.MultiPackResourceManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Run in engineSmoke17. Real editor HTTP and events on ephemeral loopback, no game or web server. */
public final class StudioEditorSmoke {
    private static final long SEED = -9_007_199_254_740_993L;
    static final URI SITE = URI.create("http://127.0.0.1:5173");
    static final String FILE = "dimensions/auram.json";
    private static final String PACK = "/packs/auram";
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private URI api;
    private String token;
    private int counter;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path world = Files.createTempDirectory("iris-editor-");
        try {
            RegistryAccess access = registries();
            Path iris = world.resolve("iris");
            try (var engine = AuramEngineSmoke.open(world, access, SEED, 384)) {
                new StudioEditorSmoke().run(iris, access);
            }
            require(!IrisPlatforms.isBound(), "editor leaked the world platform");
            StudioEditorLifecycleSmoke.run(world, iris.resolve("packs/auram"), access);
        } finally {
            AtomicDirectoryPublisher.deleteTree(world);
        }
        require(!IrisPlatforms.isBound(), "editor leaked the world platform");
        System.out.println("PASS Studio editor, paired chunks, grants, Apply, Normal repair, interrupted writes and drain retry");
    }

    private void run(Path iris, RegistryAccess access) throws Exception {
        Path source = iris.resolve("packs/auram");
        byte[] original = Files.readAllBytes(source.resolve(FILE));
        Path project = StudioWorkspace.open(iris.resolve("studio"), source);
        IrisPlatform world = IrisPlatforms.get();
        IrisPlatform offline = offline(world);
        var owner = new StudioEditorService.Owner(UUID.randomUUID(), "Author", () -> true);
        expectFailure(owner, source, SITE, offline);
        expectFailure(owner, project, URI.create("http://0.0.0.0:5173"), offline);
        var departed = new StudioEditorService.Owner(UUID.randomUUID(), "Gone", () -> false);
        expectFailure(departed, project, SITE, offline);

        AtomicInteger reloads = new AtomicInteger();
        String fingerprint;
        var editor = new StudioEditorService(owner);
        try {
            editor.start(project, SITE, () -> {
                reloads.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }, offline);
            fingerprint = pair(editor, world);
            try (var events = new Events()) {
                events.connect(client, api, token);
                require(request("GET", "/packs/other", null, 403).has("error"), "unexpected folder grant");
                checkCatalog();
                String base = get(PACK).get("revision").getAsString();
                require(Arrays.equals(original, download()), "server draft differs from source");
                JsonObject dimension = JsonParser.parseString(new String(original, StandardCharsets.UTF_8)).getAsJsonObject();
                dimension.addProperty("name", "Studio integration test");
                byte[] edited = dimension.toString().getBytes(StandardCharsets.UTF_8);
                String hash = upload(edited);
                require(Arrays.equals(original, Files.readAllBytes(project.resolve(FILE))), "upload wrote the draft");

                JsonObject applied = apply(base, hash, "done");
                require(applied.getAsJsonArray("hotload").size() == 0 && reloads.get() == 1, "reload missing");
                String revision = get(PACK).get("revision").getAsString();
                require(!base.equals(revision) && revision.equals(applied.get("revision").getAsString()), "bad revision");
                require(Arrays.equals(edited, download()), "editor readback differs");
                Path backup = project.getParent().resolve(".backups").resolve(applied.get("backup").getAsString());
                require(Arrays.equals(original, Files.readAllBytes(backup.resolve(FILE))), "wrong backup");
                JsonObject stale = apply(base, hash, "refused");
                require("conflict".equals(stale.getAsJsonObject("error").get("code").getAsString()), "stale revision");
                apply(revision, upload("{".getBytes(StandardCharsets.UTF_8)), "refused");
                require(reloads.get() == 1 && Arrays.equals(edited, Files.readAllBytes(project.resolve(FILE))),
                        "refused change affected the workspace");
                require(Arrays.equals(original, Files.readAllBytes(source.resolve(FILE))), "live pack was edited");
            }
        } finally {
            editor.close();
        }
        require(world == IrisPlatforms.get(), "editor replaced or unbound Forge");
        try (var files = Files.list(iris.resolve("studio"))) {
            require(files.noneMatch(file -> file.getFileName().toString().startsWith(".editor-")), "session data retained");
        }
        var pack = new AuramEngine.Pack(source, "auram", SEED, -64, 384, 384, 62);
        try (var next = new StudioEditorSession()) {
            next.open(owner, iris.resolve("studio"), pack, SITE, access, Thread.currentThread());
            next.initialPreview().get(120, TimeUnit.SECONDS);
            require(fingerprint.equals(pair(next.editor(), world)), "workspace identity changed");
            require(revision().equals(next.preview().revision()), "shared preview revision mismatch");
            StudioPreviewRouteSmoke.real(this, next, pack);
            require(new String(download(), StandardCharsets.UTF_8).contains("Studio integration test"), "lost draft");
        }
        require(world == IrisPlatforms.get(), "closing shared Studio released gameplay");
        Path other = StudioWorkspace.open(iris.resolve("other-studio"), source);
        var separate = new StudioEditorService(owner);
        try {
            separate.start(other, SITE, () -> CompletableFuture.completedFuture(null), offline);
            require(!fingerprint.equals(pair(separate, world)), "unrelated workspace reused editor identity");
        } finally {
            separate.close();
        }
    }

    String pair(StudioEditorService service, IrisPlatform world) throws Exception {
        api = service.apiOrigin();
        if (token != null) {
            request("GET", PACK, null, 401);
            token = null;
        }
        request("POST", PACK + "/preview", new JsonObject(), 401);
        String url = service.pairingUrl();
        String prefix = SITE + "/#/pair/IRS1.";
        require(url.startsWith(prefix) && url.endsWith("?pack=auram"), "incorrect site or pack");
        String code = url.substring(prefix.length(), url.indexOf('?'));
        JsonObject link = json(Base64.getUrlDecoder().decode(code));
        require(api.toString().equals(link.get("directUrl").getAsString()) && !link.has("relayUrl"), "nonlocal pairing");
        JsonObject hello = get("/hello");
        require(hello.get("fingerprint").equals(link.get("fingerprint"))
                && world.irisVersion().equals(hello.get("iris").getAsString()), "wrong editor identity");
        JsonObject body = new JsonObject();
        body.add("tokenId", link.get("tokenId"));
        body.add("secret", link.get("secret"));
        JsonObject response = request("POST", "/pair", body, 200);
        require(response.get("folders").toString().equals("[\"auram\"]")
                && response.get("scopes").toString().equals("[\"read\",\"apply\"]"), "excessive grant");
        token = response.get("token").getAsString();
        counter = response.get("counter").getAsInt();
        return hello.get("fingerprint").getAsString();
    }

    String revision() throws Exception {
        return get(PACK).get("revision").getAsString();
    }

    JsonObject apply(String revision, byte[] dimension) throws Exception {
        return apply(revision, upload(dimension), "done");
    }

    private void checkCatalog() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            JsonObject part = get("/catalog?at=" + bytes.size());
            byte[] data = Base64.getDecoder().decode(part.get("data").getAsString());
            require(data.length > 0, "empty catalog part");
            bytes.write(data);
            if (bytes.size() >= part.get("bytes").getAsInt()) break;
        }
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            JsonObject catalog = json(gzip.readAllBytes());
            require(catalog.get("minecraft").getAsString().equals("1.20.1"), "wrong catalog version");
            require(catalog.getAsJsonObject("registries").getAsJsonObject("block").has("minecraft:stone"), "empty catalog");
        }
    }

    byte[] download() throws Exception {
        JsonObject body = new JsonObject();
        body.add("files", JsonParser.parseString("[\"" + FILE + "\"]"));
        JsonObject answer = request("POST", PACK + "/files", body, 200);
        byte[] archive = Base64.getDecoder().decode(answer.get("archive").getAsString());
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            require(FILE.equals(zip.getNextEntry().getName()), "wrong authoring file");
            return zip.readAllBytes();
        }
    }

    private String upload(byte[] data) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(hash));
            zip.write(data);
        }
        JsonObject body = new JsonObject();
        body.addProperty("archive", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        require(request("POST", "/uploads", body, 200).getAsJsonArray("held").get(0).getAsString().equals(hash),
                "upload was not held");
        return hash;
    }

    private JsonObject apply(String revision, String hash, String expected) throws Exception {
        return awaitChange(submit(revision, hash), expected);
    }

    String submit(String revision, byte[] dimension) throws Exception {
        return submit(revision, upload(dimension));
    }

    private String submit(String revision, String hash) throws Exception {
        String id = UUID.randomUUID().toString();
        JsonObject change = new JsonObject();
        change.addProperty("change", id);
        change.addProperty("revision", revision);
        JsonObject files = new JsonObject();
        files.addProperty(FILE, hash);
        change.add("files", files);
        request("POST", PACK + "/apply", change, 202);
        return id;
    }

    JsonObject awaitChange(String id, String expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        do {
            Thread.sleep(150);
            JsonObject result = get("/changes/" + id);
            String state = result.get("state").getAsString();
            if (state.equals(expected) || state.equals("done") || state.equals("refused")) {
                require(state.equals(expected), "unexpected change state " + result);
                return result;
            }
        } while (System.nanoTime() < end);
        throw new AssertionError("Studio Apply timed out");
    }

    private JsonObject get(String path) throws Exception {
        return request("GET", path, null, 200);
    }

    JsonObject request(String method, String path, JsonObject body, int expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        do {
            var request = HttpRequest.newBuilder(api.resolve("/iris/v1" + path))
                    .timeout(Duration.ofSeconds(20)).header("Origin", SITE.toString());
            if (token != null) request.header("Authorization", "Bearer " + token);
            if (path.endsWith("/apply")) request.header("X-Iris-Counter", Integer.toString(++counter));
            if (body != null) request.header("Content-Type", "application/json");
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body.toString()));
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            require(SITE.toString().equals(response.headers().firstValue("Access-Control-Allow-Origin").orElse("")),
                    "missing local origin on " + path);
            if (path.endsWith("/preview")) require(response.body().length <= 1 << 20, "oversized preview response");
            if (response.statusCode() == expected) return json(response.body());
            if (response.statusCode() != 202 || !json(response.body()).has("working")) {
                throw new AssertionError(method + " " + path + " returned " + response.statusCode());
            }
            Thread.sleep(150);
        } while (System.nanoTime() < end);
        throw new AssertionError("Studio transfer timed out");
    }

    private static JsonObject json(byte[] bytes) {
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static final class Events implements WebSocket.Listener, AutoCloseable {
        private final CompletableFuture<JsonObject> opened = new CompletableFuture<>();
        private final StringBuilder frame = new StringBuilder();
        private WebSocket socket;

        void connect(HttpClient client, URI api, String token) throws Exception {
            URI url = URI.create("ws://" + api.getAuthority() + "/iris/v1/events?pack=auram");
            socket = client.newWebSocketBuilder().header("Origin", SITE.toString())
                    .buildAsync(url, this).get(10, TimeUnit.SECONDS);
            try {
                socket.sendText("{\"type\":\"auth\",\"token\":\"" + token + "\"}", true).get(10, TimeUnit.SECONDS);
                JsonObject open = opened.get(15, TimeUnit.SECONDS);
                require(open.get("type").getAsString().equals("open") && open.getAsJsonArray("packs").size() == 1
                        && open.getAsJsonArray("packs").get(0).getAsJsonObject().get("pack").getAsString().equals("auram"),
                        "missing Studio opening event");
            } catch (Exception | Error failure) {
                close();
                throw failure;
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
            frame.append(text);
            if (last) {
                opened.complete(JsonParser.parseString(frame.toString()).getAsJsonObject());
                frame.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override public void onError(WebSocket socket, Throwable failure) { opened.completeExceptionally(failure); }
        @Override public void close() { if (socket != null) socket.abort(); }
    }

    // The offline smoke has no server thread or live loot manager.
    private static IrisPlatform offline(IrisPlatform platform) {
        var loader = IrisPlatform.class.getClassLoader();
        var scheduler = Proxy.newProxyInstance(loader, new Class<?>[]{PlatformScheduler.class}, (proxy, method, args) -> {
            if (!method.getName().equals("global")) throw new AssertionError(method);
            ((Runnable) args[0]).run();
            return null;
        });
        var delegate = platform.registries();
        var registries = Proxy.newProxyInstance(loader, new Class<?>[]{PlatformRegistries.class}, (proxy, method, args) -> {
            if (method.getName().equals("lootTableKeys")) return vanillaLootTableKeys();
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
        return (IrisPlatform) Proxy.newProxyInstance(loader, new Class<?>[]{IrisPlatform.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "scheduler" -> scheduler;
                    case "registries" -> registries;
                    default -> method.invoke(platform, args);
                });
    }

    private static List<String> vanillaLootTableKeys() {
        var vanilla = new VanillaPackResourcesBuilder().pushJarResources().exposeNamespace("minecraft").build();
        try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(vanilla))) {
            var files = FileToIdConverter.json("loot_tables");
            var keys = files.listMatchingResources(resources).keySet().stream()
                    .map(files::fileToId).map(ResourceLocation::toString).sorted().toList();
            require(!keys.isEmpty(), "missing vanilla loot tables");
            return keys;
        }
    }

    // Add the two worldgen registries used by Studio's pickers to the terrain smoke fixture.
    private static RegistryAccess registries() {
        var entries = new ArrayList<Registry<?>>();
        AuramEngineSmoke.vanillaRegistries().registries().forEach(entry -> entries.add(entry.value()));
        var lookup = VanillaRegistries.createLookup();
        add(entries, lookup, Registries.DIMENSION_TYPE);
        add(entries, lookup, Registries.PLACED_FEATURE);
        return new RegistryAccess.ImmutableRegistryAccess(entries).freeze();
    }

    private static <T> void add(ArrayList<Registry<?>> entries, HolderLookup.Provider lookup,
                                ResourceKey<Registry<T>> key) {
        if (entries.stream().anyMatch(entry -> entry.key().equals(key))) return;
        MappedRegistry<T> registry = new MappedRegistry<>(key, Lifecycle.stable());
        lookup.lookupOrThrow(key).listElements()
                .forEach(holder -> registry.register(holder.key(), holder.value(), Lifecycle.stable()));
        entries.add(registry.freeze());
    }

    private static void expectFailure(StudioEditorService.Owner owner, Path project, URI site, IrisPlatform platform) {
        var editor = new StudioEditorService(owner);
        try {
            editor.start(project, site, () -> CompletableFuture.completedFuture(null), platform);
            throw new AssertionError("opened an unauthorized editor");
        } catch (IOException | IllegalArgumentException | IllegalStateException expected) {
            // No link returned.
        } finally {
            editor.close();
        }
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
