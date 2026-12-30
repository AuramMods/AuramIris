package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/** Exercise the public encoder with an isolated engine, using the adapter's existing mapped pack fixture. */
public final class StudioChunkWireEngineSmoke {
    private StudioChunkWireEngineSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var access = AuramEngineSmoke.vanillaRegistries();
        long seed = 123456789L;
        int cx = -168, cz = -256;
        Path root = Files.createTempDirectory("studio-chunk-wire-");
        try {
            Path save = root.resolve("save");
            try (var gameplay = AuramEngineSmoke.open(save, access, seed, 384)) {
                Path project = StudioWorkspace.open(root.resolve("studio"), save.resolve("iris/packs/auram"));
                var pack = new AuramEngine.Pack(project, "auram", seed, -64, 384, 384, 62);
                try (var session = new StudioPreviewSession(pack, access, Thread.currentThread())) {
                    session.reload().get(120, TimeUnit.SECONDS);
                    var terrain = session.generate(session.revision(), cx, cz).get(120, TimeUnit.SECONDS);
                    byte[] raw = StudioChunkWire.encode(pack, cx, cz, terrain);
                    StudioChunkWireSmoke.verify(raw, pack, cx, cz, terrain::block, terrain::biome);
                    if (args.length > 0) Files.write(Path.of(args[0]), raw, StandardOpenOption.CREATE_NEW);
                    System.out.println("PASS StudioChunkWire preview of " + gameplay.dimensionLabel()
                            + " at " + cx + "," + cz + " bytes=" + raw.length);
                }
            }
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }
}
