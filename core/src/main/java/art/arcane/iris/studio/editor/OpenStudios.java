package art.arcane.iris.studio.editor;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/** The studio worlds that are open on this server. */
@FunctionalInterface
public interface OpenStudios {
    List<Studio> list();

    /** Apply supplies the committed revision to backends that can pin the engine to it. */
    record Studio(Path pack, Supplier<CompletableFuture<Void>> hotload, Function<String, CompletableFuture<Void>> reload) {
        /** Existing worlds hotload the files of the pack and fail with the reason when they cannot. */
        public Studio(Path pack, Supplier<CompletableFuture<Void>> hotload) {
            this(pack, hotload, ignored -> hotload.get());
        }
    }
}
