package art.arcane.iris.studio.editor;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.studio.StudioPreviewSession;
import art.arcane.iris.auram.studio.StudioWorkspace;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import net.minecraft.core.RegistryAccess;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Exercise the real Apply and reload callbacks against the frozen 4024 registry from ForgeBiomeChunkSmoke. */
public final class StudioPreviewBindingSmoke {
    private static final String FILE = "biomes/estranged/candlewood-grove.json";
    private static final String CHANGED = "iris:biomes/8781c50acec0dd47bbcdb09adae23c5367be255ed02bcf09dde95d72eb8ac959";

    private StudioPreviewBindingSmoke() {}

    public static void run(Path root, AuramEngine.Pack pack, RegistryAccess access) throws Exception {
        Path project = StudioWorkspace.open(root.resolve("studio"), pack.directory());
        var draft = new AuramEngine.Pack(project, pack.dimensionKey(), pack.seed(), pack.minY(),
                pack.height(), pack.logicalHeight(), pack.waterTop());
        Thread owner = Thread.currentThread();
        // Same files, but this registry has none of the custom holders. Even the first open must fail cleanly.
        try (var missing = new StudioPreviewSession(draft, AuramEngineSmoke.vanillaRegistries(), owner)) {
            try {
                missing.reload().get(180, TimeUnit.SECONDS);
                throw new AssertionError("Opened 4024 without its registered biomes");
            } catch (ExecutionException expected) {
                require(expected.getCause().getMessage().contains("no registered biome iris:biomes/"),
                        "Unexpected failure on first load: " + expected.getCause());
                require(missing.revision() == null && missing.exportable() == null, "Published unbound preview");
            }
        }
        require(!IrisPlatforms.isBound(), "Failed initial preview retained its binding");

        Path file = project.resolve(FILE);
        String original = Files.readString(file);
        String color = original.replace("#B0B8E2", "#B0B8E3");
        String raised = original.replace("\"max\": 31", "\"max\": 35").replace("\"min\": 9", "\"min\": 13");
        require(!original.equals(color) && !original.equals(raised), "Candlewood fixture changed");
        try (var session = new StudioPreviewSession(draft, access, owner)) {
            session.reload().get(180, TimeUnit.SECONDS);
            var first = session.exportable();
            require(first != null, "Initial 4024 preview unavailable");

            var broken = apply(root, project, session, first.revision(), color);
            var errors = broken.hotload();
            require(errors.size() == 1, "Expected a reload error after committing the color edit: " + errors);
            String message = errors.get(0).getAsString();
            require(message.contains("Candlewood Grove") && message.contains(FILE) && message.contains(CHANGED)
                    && message.contains("registered") && message.contains("Apply"), message);
            require(Files.readString(file).equals(color) && broken.pack().revision().equals(StudioPreviewRevision.read(project)),
                    "Reload discarded the author's draft");
            require(first.revision().equals(session.revision()) && session.exportable() == null,
                    "Failed Apply replaced the preview or allowed stale export");
            String before = session.generate(first.revision(), -17, 23).get(180, TimeUnit.SECONDS).biome(8, pack.minY(), 8);

            // Restore the registered definition and edit woodland height in the same file. This must open a new engine.
            var repaired = apply(root, project, session, broken.pack().revision(), raised);
            require(repaired.hotload().size() == 0, "Repair failed: " + repaired.hotload());
            var next = session.exportable();
            require(next != null && repaired.pack().revision().equals(next.revision())
                    && !first.fingerprint().equals(next.fingerprint()) && next.fingerprint().equals(
                    GenerationPackFingerprint.compute(project, GenerationPackFingerprint.CURRENT_VERSION)),
                    "Repair did not activate the edited snapshot");
            String after = session.generate(next.revision(), -17, 23).get(180, TimeUnit.SECONDS).biome(8, pack.minY(), 8);
            require(!before.isBlank() && before.equals(after), "Height edit changed the physical biome");
        }
        require(Files.readString(pack.directory().resolve(FILE)).equals(original), "Edited the source pack");
        require(!IrisPlatforms.isBound(), "Preview retained the platform");
        System.out.println("PASS Studio 4024 holder lookup, Candlewood Apply error, retained preview and terrain repair");
    }

    private static EditorApply.Applied apply(Path root, Path project, StudioPreviewSession session, String revision,
                                              String text) throws Exception {
        Path upload = Files.writeString(root.resolve("upload.json"), text);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(upload)));
        var source = EditorSnapshot.find(project.getParent(), "overworld").orElseThrow();
        var change = new EditorApply.Change(source, revision, Map.of(FILE, Optional.of(hash)));
        var reader = new OpenStudios.Studio(project, session::reload, session::reload);
        var applied = EditorApply.apply(change, key -> hash.equals(key) ? Optional.of(upload) : Optional.empty(),
                () -> List.of(reader), new EditorApply.Authority() {
                    @Override public void check() {}
                    @Override public boolean commands() { return false; }
                }, step -> {});
        applied.reload().result().get(180, TimeUnit.SECONDS);
        return applied;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
