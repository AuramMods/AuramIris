package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.generation.context.GenerationStoppedException;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Run with the mapped Forge smoke classpath. Opens the actual engine and its shipped testable v4 pack. */
public final class StudioPreviewEngineSmoke {
    private static final long SEED = 123456789L;

    private StudioPreviewEngineSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = AuramEngineSmoke.vanillaRegistries();
        Thread server = Thread.currentThread();
        Path root = Files.createTempDirectory("iris-studio-engine-");
        try {
            Path source = root.resolve("save/iris/packs/auram");
            AuramEngine.Pack pack;
            String raised;
            int edited;
            try (var gameplay = AuramEngineSmoke.open(root.resolve("save"), registries, SEED, 384)) {
                String original = StudioPreviewRevision.read(source);
                Path project = StudioWorkspace.open(root.resolve("studio"), source);
                pack = new AuramEngine.Pack(project, "auram", SEED, -64, 384, 384, 62);
                try (var session = new StudioPreviewSession(pack, registries, server)) {
                    session.reload(original).get(120, TimeUnit.SECONDS);
                    var first = session.exportable();
                    require(first != null && original.equals(first.revision())
                            && first.fingerprint().equals(GenerationPackFingerprint.compute(project, 2)),
                            "initial loaded snapshot identity");
                    // Signed indices for the highlands fixture at (-2688, -4096).
                    var signed = session.generate(original, -168, -256).get(120, TimeUnit.SECONDS);
                    require(!signed.biome(0, 64, 0).isBlank(), "missing Iris biome");
                    int baseline = downsHeight(session, original);

                    Path file = project.resolve("biomes/downs.json");
                    var biome = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                    var link = biome.getAsJsonArray("generators").get(0).getAsJsonObject();
                    link.addProperty("min", 44);
                    link.addProperty("max", 58);
                    Files.writeString(file, biome.toString());
                    raised = StudioPreviewRevision.read(project);
                    require(first == session.exportable() && !first.fingerprint().equals(
                            GenerationPackFingerprint.compute(project, 2)), "live disk replaced the engine fingerprint");
                    session.reload(raised).get(120, TimeUnit.SECONDS);
                    var published = session.exportable();
                    require(published != null && raised.equals(published.revision())
                            && published.fingerprint().equals(GenerationPackFingerprint.compute(project, 2)),
                            "applied snapshot identity");
                    edited = downsHeight(session, raised);
                    require(edited > baseline, "Downs edit did not change actual raw terrain");

                    Path dimension = project.resolve("dimensions/auram.json");
                    String valid = Files.readString(dimension);
                    var incompatible = JsonParser.parseString(valid).getAsJsonObject();
                    incompatible.addProperty("fluidHeight", 61);
                    Files.writeString(dimension, incompatible.toString());
                    try {
                        session.reload().get(120, TimeUnit.SECONDS);
                        throw new AssertionError("accepted incompatible water level");
                    } catch (ExecutionException expected) {
                        require(raised.equals(session.revision()), "invalid edit replaced preview");
                    }
                    require(edited == downsHeight(session, raised), "failed refresh lost previous terrain");
                    require(Files.readString(dimension).equals(incompatible.toString()), "rewrote invalid draft");
                    Files.writeString(dimension, valid);
                    require(session.exportable() == null, "rollback silently authorized failed hotload");
                    session.reload().get(120, TimeUnit.SECONDS);
                    require(published.equals(session.exportable()) && published != session.exportable(),
                            "repair did not establish a fresh authorization");
                }

                try (var discarded = AuramEngine.openPreview(root.resolve("discarded"), pack, registries, server)) {
                    discarded.requestPreviewStop();
                    discarded.requestPreviewStop();
                    try {
                        discarded.generate(-17, 23);
                        throw new AssertionError("discarded preview accepted terrain");
                    } catch (GenerationStoppedException expected) {
                        // The cancellation must propagate through the adapter without marking generation failed.
                    }
                }
                gameplay.requestPreviewStop();
                require(!gameplay.generate(0, 0).biome(0, 64, 0).isBlank(), "preview signal reached gameplay");
                require(IrisPlatforms.isBound() && gameplay.dimensionLabel() != null, "preview closed gameplay");
                require(original.equals(StudioPreviewRevision.read(source)), "preview changed gameplay inputs");
            }
            require(!IrisPlatforms.isBound(), "gameplay binding retained after preview");
            // A Normal-world session owns its temporary platform until the last preview closes.
            try (var reopened = new StudioPreviewSession(pack, registries, server)) {
                reopened.reload().get(120, TimeUnit.SECONDS);
                require(raised.equals(reopened.revision()) && edited == downsHeight(reopened, raised),
                        "saved revision did not reproduce terrain");
            }
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        require(!IrisPlatforms.isBound(), "preview retained platform");
        System.out.println("PASS real Studio terrain, replacement, failed edit, gameplay isolation and reopen");
    }

    private static int downsHeight(StudioPreviewSession session, String revision) throws Exception {
        // Seed and chunk from AuramEngineSmoke. Count solid surface heights across the 16x16 patch.
        var terrain = session.generate(revision, 248, 248).get(120, TimeUnit.SECONDS);
        int sum = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = 319; y >= -64; y--) {
                    if ("minecraft:stone".equals(terrain.block(x, y, z))) {
                        sum += y;
                        break;
                    }
                }
            }
        }
        return sum;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
