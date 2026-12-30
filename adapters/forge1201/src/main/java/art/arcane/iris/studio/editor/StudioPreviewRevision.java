package art.arcane.iris.studio.editor;

import java.io.IOException;
import java.nio.file.Path;

/** Use the same file set and digest as Studio Apply, including a fresh read of every resource. */
public final class StudioPreviewRevision {
    private StudioPreviewRevision() {}

    public static String read(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        if (root.getParent() == null) throw new IOException("Missing Studio project name: " + root);
        EditorSnapshot pack = EditorSnapshot.find(root.getParent(), root.getFileName().toString())
                .orElseThrow(() -> new IOException("Missing Studio project or primary dimension: " + root));
        return PackReader.fresh(pack).revision();
    }
}
