package art.arcane.iris.auram.studio;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.IrisPlatform;
import art.arcane.iris.studio.editor.IrisEditorScope;
import art.arcane.iris.studio.editor.LocalEditorHost;
import art.arcane.iris.studio.editor.OpenStudios;
import art.arcane.iris.studio.editor.StudioChunkRoute;
import art.arcane.iris.world.lifecycle.LifecycleOperationCoordinator;
import art.arcane.volmlib.util.editor.EditorTokens;
import art.arcane.volmlib.util.editor.service.EditorService;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Private link and API address of the editor owned by StudioEditorSession. */
public final class StudioEditorService {
    /** Captured on the server thread, before handing the disk and listener work to a worker. */
    public static final class Owner {
        private final UUID id;
        private final String name;
        private final BooleanSupplier connected;

        Owner(UUID id, String name, BooleanSupplier connected) {
            this.id = id;
            this.name = name;
            this.connected = connected;
        }

        Owner whileRequested(BooleanSupplier requested) {
            return new Owner(id, name, () -> requested.getAsBoolean() && connected.getAsBoolean());
        }

        void requireConnected() throws IOException {
            if (!connected.getAsBoolean()) throw new IOException("The Studio owner disconnected.");
        }
    }

    public static Owner authorize(ServerPlayer player) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isSameThread() || server.isDedicatedServer()
                || !server.isSingleplayerOwner(player.getGameProfile())
                || server.getPlayerList().getPlayer(player.getUUID()) != player
                || player.connection == null || !player.connection.connection.isMemoryConnection()) {
            throw new IllegalArgumentException("Only the local single-player owner can open Iris Studio.");
        }
        return new Owner(player.getUUID(), player.getGameProfile().getName(), player.connection.connection::isConnected);
    }

    private final Owner owner;
    private Path project;
    private Path session;
    private EditorService<IrisEditorScope> editor;
    private String tokenId;
    private URI api;
    private volatile String pairingUrl;

    StudioEditorService(Owner owner) {
        this.owner = owner;
    }

    void start(Path project, URI webOrigin, Supplier<CompletableFuture<Void>> reload,
               IrisPlatform platform) throws IOException {
        start(new OpenStudios.Studio(project, reload), webOrigin, platform, null);
    }

    synchronized void start(OpenStudios.Studio reader, URI webOrigin, IrisPlatform platform,
                            StudioChunkRoute chunks) throws IOException {
        owner.requireConnected();
        Path project = reader.pack();
        int port = webOrigin.getPort();
        if (port < 1 || port > 65535 || !webOrigin.toString().equals("http://127.0.0.1:" + port)) {
            throw new IllegalArgumentException("Use the Studio site's http://127.0.0.1:port origin.");
        }

        Path draft = project.toRealPath();
        Path packs = draft.getParent();
        if (packs == null || packs.getFileName() == null || !packs.getFileName().toString().equals("packs")
                || Files.isSymbolicLink(project) || Files.isSymbolicLink(project.toAbsolutePath().getParent())) {
            throw new IOException("Expected a Studio workspace pack.");
        }
        Path studio = packs.getParent();
        Path gameplay = platform.packsFolderNoCreate().toPath();
        Path live = Files.exists(gameplay) ? gameplay.toRealPath() : gameplay.toAbsolutePath().normalize();
        String key = draft.getFileName().toString();
        if (studio.startsWith(live) || live.startsWith(packs) || !key.matches("[a-z0-9_-]{1,64}")
                || IrisData.hasActiveEngines(draft.toFile())) {
            throw new IOException("Studio needs a separate authoring copy of the pack.");
        }

        LocalEditorHost host = new LocalEditorHost(platform, studio, owner.id, owner.name, owner.connected);
        OpenStudios readers = () -> {
            // Reject a queued Apply woken by a cancelled reload before token revocation
            // finishes. An empty list would instead authorize whole-directory publication.
            if (!owner.connected.getAsBoolean()) throw new CancellationException("The Studio owner disconnected.");
            return List.of(reader);
        };
        this.project = draft;
        session = Files.createTempDirectory(studio, ".editor-");
        editor = host.create(session, key, webOrigin, readers, chunks);
        if (!Files.isRegularFile(draft.resolve("dimensions/" + key + ".json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Studio cannot open dimensions/" + key + ".json.");
        }
        owner.requireConnected();
        editor.start();
        owner.requireConnected();
        var grant = new EditorTokens.Grant<>("Auram Studio", Optional.of(owner.id),
                List.of(IrisEditorScope.READ, IrisEditorScope.APPLY), List.of(key), Duration.ofHours(1));
        var link = editor.pair(grant, true);
        tokenId = link.pairing().tokenId();
        owner.requireConnected();
        api = URI.create("http://127.0.0.1:" + editor.listenerPort());
        pairingUrl = link.url() + "?pack=" + key;
    }

    public UUID ownerId() { return owner.id; }
    public URI apiOrigin() { return api; }

    /** One-time link for the owner's private chat action. Never print the fragment in a log. */
    public String pairingUrl() {
        String link = pairingUrl;
        if (link == null || !owner.connected.getAsBoolean()) throw new IllegalStateException("Studio editor is closed.");
        return link;
    }

    /** The listener can be revoked before the lifecycle worker finishes its current operation. */
    synchronized void disconnect() {
        pairingUrl = null;
        if (editor == null) return;
        try {
            if (tokenId != null) editor.revoke(tokenId);
        } catch (IOException | RuntimeException failure) {
            StudioShutdown.warn("could not revoke the local pairing", failure);
        } finally {
            tokenId = null;
            editor.close();
            editor = null;
        }
    }

    void drainWrites() {
        disconnect();
        if (project != null) {
            // EditorChanges stops admitting writes, but its 15 second wait can expire mid-rollback.
            // EditorApply holds this exact lease through commit/restore and staging cleanup.
            var operation = LifecycleOperationCoordinator.get().active(LifecycleOperationCoordinator.Domain.PACK_MUTATION);
            if (operation.isPresent()
                    && operation.get().kind() == LifecycleOperationCoordinator.OperationKind.PACK_PUBLISH
                    && operation.get().target().equals(project.getFileName().toString())) {
                throw new ApplyPending();
            }
        }
    }

    void close() {
        drainWrites();
        if (project != null) {
            IrisData.closeLoadedUnder(project.toFile());
            project = null;
        }
        if (session != null) {
            try {
                AtomicDirectoryPublisher.deleteTree(session);
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot remove local Studio editor data", failure);
            }
            session = null;
        }
    }

    static final class ApplyPending extends IllegalStateException {
        ApplyPending() { super("Studio Apply is still writing or restoring the draft."); }
    }
}
