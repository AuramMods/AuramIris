package art.arcane.iris.auram.command;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.OverworldPack;
import art.arcane.iris.auram.studio.StudioBiomeContract;
import art.arcane.iris.auram.studio.StudioEditorService;
import art.arcane.iris.auram.studio.StudioEditorSession;
import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.auram.studio.StudioPreviewSession.Snapshot;
import art.arcane.iris.auram.studio.StudioShutdown;
import art.arcane.iris.auram.studio.StudioSite;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import art.arcane.iris.world.lifecycle.LifecycleOperationCoordinator;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import net.minecraft.core.RegistryAccess;

/** Immutable server inputs plus the resources of one explicit open, including partial startup. */
final class StudioRuntime implements StudioLifecycle.Session {
    private final StudioEditorService.Owner owner;
    private final Path root;
    private final UUID id;
    private final long seed;
    private final RegistryAccess registries;
    private final Thread serverThread;
    private final StudioEditorSession session = new StudioEditorSession();
    private BooleanSupplier requested;
    private volatile StudioSite site;
    private CompletableFuture<Void> revocation;
    private AuramEngine.Pack source;

    StudioRuntime(StudioEditorService.Owner owner, Path root, UUID id, long seed,
                  RegistryAccess registries, Thread serverThread) {
        this.owner = owner;
        this.root = root;
        this.id = id;
        this.seed = seed;
        this.registries = registries;
        this.serverThread = serverThread;
    }

    @Override
    public void open(BooleanSupplier requested) throws IOException {
        // Share the draft across the owner's worlds. Installing and hashing the immutable
        // source can take seconds, so only capture its inputs on the server thread.
        this.requested = requested;
        if (!requested.getAsBoolean()) return;
        Path studio = root.resolve("studio").resolve(id.toString());
        source = OverworldPack.pack(root, seed);
        if (!requested.getAsBoolean()) return;
        site = StudioSite.open(studio);
        if (!requested.getAsBoolean()) return;
        session.open(owner, studio, source, site.origin(), registries, serverThread);
        if (!id.equals(session.editor().ownerId())) throw new IOException("Studio owner changed.");
    }

    @Override public String pairingUrl() { return session.editor().pairingUrl(); }
    @Override public CompletableFuture<Void> initialPreview() { return session.initialPreview(); }
    @Override public String revision() { return session.preview().revision(); }
    @Override public String projectRevision() throws IOException { return StudioPreviewRevision.read(session.project()); }

    @Override public Snapshot exportable() { return session.preview().exportable(); }

    @Override
    public StudioExports.Export export(Snapshot expected, BooleanSupplier authorize) throws IOException {
        if (!requested.getAsBoolean() || exportable() != expected || !id.equals(session.editor().ownerId())) {
            throw new IOException("The Studio owner or preview changed.");
        }
        Path project = session.project();
        var draft = new AuramEngine.Pack(project, "overworld", seed, -64, 1088, 1088, 62);
        // Share EditorApply's mutation lease. Its file publication and this capture must never interleave.
        try (var lease = LifecycleOperationCoordinator.get().acquire(LifecycleOperationCoordinator.Domain.PACK_MUTATION,
                LifecycleOperationCoordinator.OperationKind.PACK_PUBLISH, draft.dimensionKey())) {
            verify(project, expected);
            StudioBiomeContract.validate(draft, expected.fingerprint());
            if (!requested.getAsBoolean() || exportable() != expected) throw new IOException("Studio export cancelled.");
            var saved = StudioExports.create(root, id, project, expected.revision(), expected.fingerprint(), seed,
                    () -> authorize.getAsBoolean() && exportable() == expected);
            verify(project, expected);
            return saved;
        } catch (LifecycleOperationCoordinator.BusyException busy) {
            throw new IOException("A pack operation is in progress. Retry after Apply finishes.", busy);
        }
    }

    private void verify(Path project, Snapshot expected) throws IOException {
        if (!requested.getAsBoolean() || !expected.revision().equals(StudioPreviewRevision.read(project))
                || !expected.fingerprint().equals(GenerationPackFingerprint.compute(project, 2))
                || exportable() != expected) {
            throw new IOException("The draft changed. Apply it and wait for the new preview.");
        }
    }

    @Override
    public CompletableFuture<String> sample(String revision, int x, int z) {
        return session.preview().generate(revision, x, z).thenApply(terrain -> describe(source, terrain, x, z));
    }

    static String describe(AuramEngine.Pack pack, AuramEngine.Terrain terrain, int x, int z) {
        int y = pack.minY() + pack.height() - 1;
        while (y >= pack.minY()) {
            String block = terrain.block(8, y, 8);
            if (!block.equals("minecraft:air") && !block.equals("minecraft:cave_air")
                    && !block.equals("minecraft:void_air")) {
                return "Chunk (" + x + ", " + z + "), top block at (" + (x * 16 + 8) + ", Y=" + y
                        + ", " + (z * 16 + 8) + ") " + block + " | Iris biome " + terrain.biome(8, y, 8);
            }
            y--;
        }
        return "Chunk (" + x + ", " + z + ") has an empty center column | Iris biome "
                + terrain.biome(8, pack.minY(), 8);
    }

    @Override
    public synchronized void requestStop() {
        try {
            session.requestStop();
        } finally {
            if (site != null && revocation == null) {
                revocation = StudioShutdown.async("disconnect", () -> session.disconnect(site));
            }
        }
    }

    @Override
    public void close() {
        requestStop();
        try {
            if (revocation != null) revocation.join();
        } catch (RuntimeException failure) {
            synchronized (this) {
                revocation = null;
            }
            throw failure;
        }
        // Startup may have installed a listener after the first pass took its snapshot.
        session.disconnect(site);
        session.close();
        site = null;
    }
}
