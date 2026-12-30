package art.arcane.iris.studio.editor;

import art.arcane.volmlib.util.editor.EditorTokens;
import art.arcane.volmlib.util.editor.service.EditorContext;
import art.arcane.volmlib.util.editor.service.EditorError;
import art.arcane.volmlib.util.editor.service.EditorModule;
import art.arcane.volmlib.util.editor.service.EditorReports;
import art.arcane.volmlib.util.editor.service.EditorRoute;
import art.arcane.volmlib.util.editor.service.EditorServiceSettings;
import art.arcane.volmlib.util.editor.service.EditorStreams;
import art.arcane.volmlib.util.editor.transport.EditorRequest;
import com.google.gson.JsonObject;

import java.util.Optional;

/** Add one route behind the existing editor gate. The original module owns every other operation. */
record LocalPreviewModule(IrisEditorModule editor, EditorContext<IrisEditorScope> context,
                          LocalEditorHost host, StudioChunkRoute chunks) implements EditorModule<IrisEditorScope> {
    @Override
    public Optional<EditorRoute<IrisEditorScope>> route(String method, String[] segments) {
        if (method.equals("POST") && segments.length == 3 && segments[0].equals("packs")
                && segments[2].equals("preview")) {
            String key = segments[1]; // Canonical Studio keys contain only [a-z0-9_-].
            return Optional.of(EditorRoute.of(IrisEditorScope.READ, (request, token) -> {
                requireOwner();
                return chunks.handle(context, host, key, request, token);
            }));
        }
        // The API can still have a valid token while the listener is being retired.
        return editor.route(method, segments).map(route -> new EditorRoute<>(route.scope(), route.counted(),
                (request, token) -> {
                    requireOwner();
                    return route.handler().handle(request, token);
                }));
    }

    private void requireOwner() throws EditorError {
        if (!host.connected().getAsBoolean()) {
            throw new EditorError(EditorError.Code.UNAUTHORIZED, "The Studio owner disconnected.");
        }
    }

    @Override
    public EditorStreams.Feed stream(EditorRequest request, EditorTokens.Token<IrisEditorScope> token,
                                     JsonObject open) throws EditorError {
        requireOwner();
        return editor.stream(request, token, open);
    }

    @Override public Optional<EditorReports<IrisEditorScope>> reports() { return editor.reports(); }
    @Override public void settings(EditorServiceSettings settings) { editor.settings(settings); }
    @Override public void tick() { editor.tick(); }
    @Override public void ended(String tokenId) { chunks.forget(tokenId); editor.ended(tokenId); }
    @Override public void idle() { chunks.clear(); editor.idle(); }
    @Override public void close() { chunks.close(); editor.close(); }
}
