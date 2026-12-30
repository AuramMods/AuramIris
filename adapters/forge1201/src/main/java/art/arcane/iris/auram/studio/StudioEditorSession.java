package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.StudioPlatformLease;
import art.arcane.iris.studio.editor.OpenStudios;
import art.arcane.iris.studio.editor.StudioChunkRoute;
import net.minecraft.core.RegistryAccess;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** One explicit local open. Run open and close on a serialized lifecycle worker. */
public final class StudioEditorSession implements AutoCloseable {
    private static final AtomicReference<StudioEditorSession> ACTIVE = new AtomicReference<>();

    @FunctionalInterface
    interface PreviewFactory {
        StudioPreviewSession create(AuramEngine.Pack draft, RegistryAccess access, Thread serverThread);
    }

    private final PreviewFactory previews;
    private boolean used;
    private StudioPlatformLease lease;
    private volatile boolean stopped;
    private volatile StudioPreviewSession preview;
    private volatile StudioEditorService editor;
    private volatile Running running;

    private record Running(Path project, StudioEditorService editor, StudioPreviewSession preview,
                           CompletableFuture<Void> initial) {}

    public StudioEditorSession() {
        this(StudioPreviewSession::new);
    }

    StudioEditorSession(PreviewFactory previews) {
        this.previews = previews;
    }

    /** Supply the trusted source pack. A preview failure is reported by initialPreview(), never by open. */
    public synchronized void open(StudioEditorService.Owner owner, Path studioRoot, AuramEngine.Pack source,
                                  URI webOrigin, RegistryAccess access, Thread serverThread) throws IOException {
        if (used) throw new IllegalStateException("Create a new Studio session for each open.");
        used = true;
        if (!ACTIVE.compareAndSet(null, this)) {
            throw new IllegalStateException("Finish closing the existing Studio session first.");
        }
        try {
            owner = owner.whileRequested(() -> !stopped);
            owner.requireConnected();
            if (!source.dimensionKey().equals(source.directory().getFileName().toString())) {
                throw new IOException("Studio needs a source pack named for its dimension.");
            }
            lease = new StudioPlatformLease(studioRoot, access, serverThread);
            owner.requireConnected();
            Path project = StudioWorkspace.open(studioRoot, source.directory()).toRealPath();
            var draft = new AuramEngine.Pack(project, source.dimensionKey(), source.seed(), source.minY(),
                    source.height(), source.logicalHeight(), source.waterTop());
            // Constructing the queue does no I/O. The editor recovers interrupted writes before
            // starting its listener. Only then may the preview capture or validate this pack.
            owner.requireConnected();
            preview = previews.create(draft, access, serverThread);
            owner.requireConnected();
            editor = new StudioEditorService(owner);
            var reader = new OpenStudios.Studio(project, preview::reload, preview::reload);
            editor.start(reader, webOrigin, lease.platform(), new StudioChunkRoute(draft, preview));
            owner.requireConnected();
            running = new Running(project, editor, preview, preview.reload());
        } catch (IOException | RuntimeException | Error failure) {
            try {
                close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private Running current() {
        Running open = running;
        if (open == null || stopped) throw new IllegalStateException("Studio is not open.");
        return open;
    }

    public Path project() { return current().project(); }
    public StudioEditorService editor() { return current().editor(); }
    public StudioPreviewSession preview() { return current().preview(); }
    public CompletableFuture<Void> initialPreview() { return current().initial().copy(); }

    /** Do not acquire the open/close monitor here. Startup may still be doing disk I/O. */
    public void requestStop() {
        stopped = true;
        StudioPreviewSession queue = preview;
        if (queue != null) queue.requestStop();
    }

    @FunctionalInterface
    private interface Disconnect extends AutoCloseable {
        @Override void close();
    }

    /** Attempt both listeners off Forge, independently of engine drain and any ongoing export. */
    public void disconnect(StudioSite site) {
        StudioEditorService service = editor;
        try (Disconnect api = service == null ? null : service::disconnect) {
            if (site != null) site.close();
        }
    }

    /** An incomplete drain retains the queue, lease and reservation until a successful retry. */
    @Override
    public synchronized void close() {
        requestStop();
        used = true;
        running = null;
        if (editor != null) editor.drainWrites();
        if (preview != null) {
            preview.close();
            preview = null;
        }
        // A reload can still be reading the draft when the listeners stop.
        if (editor != null) {
            editor.close();
            editor = null;
        }
        if (lease != null) {
            lease.close();
            lease = null;
        }
        ACTIVE.compareAndSet(this, null);
    }
}
