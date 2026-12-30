package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.mode.ModeOverworld;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Standalone on the engineSmoke17 classpath. The only change between revisions is one layer block. */
public final class PackEngineSmoke {
    private static final long SEED = 104729L;
    private static final int CX = -2, CZ = 1;
    private static final int MIN = -64, HEIGHT = 384, LOGICAL = 320, WATER = 50;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        RegistryAccess access = AuramEngineSmoke.vanillaRegistries();
        Thread server = Thread.currentThread();
        Path root = Files.createTempDirectory("auram-pack-engine-");
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Path input = root.resolve("authored");
            writePack(input);
            var pack = new AuramEngine.Pack(input, "orchard", SEED, MIN, HEIGHT, LOGICAL, WATER);
            Path storage = root.resolve("game");
            Path scratch = root.resolve("preview");
            String fingerprint = GenerationPackFingerprint.compute(input, 2);
            try (var game = AuramEngine.openPack(storage, pack, null, access, server)) {
                var original = generate(game, worker);
                require(game.modeType() == ModeOverworld.class, "wrong generation mode");
                require("orchard v4".equals(game.dimensionLabel()), "wrong dimension");
                var info = game.inspect(CX << 4, CZ << 4);
                require("valley".equals(info.region()) && "grove".equals(info.profile()), "wrong Iris keys");
                require(game.habitat(0, 0, info.column()) == null, "pilot habitat enabled by version");
                require(game.planCamp(0, 0, SEED, (x, z) -> 0, (x, y, z) -> true).isEmpty(), "pilot camp");
                require(game.planRelic(RelicPlanner.Kind.OLD_BURROW, 0, 0, SEED,
                        (x, z) -> 0, (x, y, z) -> true).isEmpty(), "pilot relic");
                try (var old = AuramEngine.openPreview(scratch, pack, access, server)) {
                    writeLayer(input, "andesite");
                    require(fingerprint.equals(old.generationPackFingerprint())
                            && fingerprint.equals(game.generationPackFingerprint()), "rehash of mutable source");
                    try (var edited = AuramEngine.openPreview(scratch, pack, access, server)) {
                        require(!fingerprint.equals(edited.generationPackFingerprint()), "stale preview fingerprint");
                        require(edited.modeType() == ModeOverworld.class, "wrong preview mode");
                        compare(original, generate(old, worker), generate(edited, worker));
                    }
                    require(IrisPlatforms.getOrNull() != null, "preview closed shared services");
                }
                require(Files.notExists(storage.resolve("iris/packs/auram")), "pilot pack installed");
                require(Files.notExists(input.resolve("iris")), "engine data leaked into authored pack");
                require(count(generate(game, worker), "minecraft:granite") > 0, "game lost original layer");
            }
            require(Files.isRegularFile(storage.resolve("iris/engine-data/orchard.json")), "runtime data missing");
            require(IrisPlatforms.getOrNull() == null, "runtime remained bound");
            // Simulate a save-local replacement between repository verification and the engine's copy.
            Path pinned = root.resolve("pinned");
            try (var unexpected = AuramEngine.openPack(pinned, pack, null, access, server, Optional.of(fingerprint))) {
                throw new AssertionError("accepted changed pin " + unexpected.dimensionLabel());
            } catch (UncheckedIOException expected) {
                require(expected.getCause().getMessage().contains("changed while capturing"), "wrong failure " + expected);
            }
            require(IrisPlatforms.getOrNull() == null, "failed pin leaked binding");
            String current = GenerationPackFingerprint.compute(input, 2);
            try (var exact = AuramEngine.openPack(pinned, pack, null, access, server, Optional.of(current))) {
                require(current.equals(exact.generationPackFingerprint()), "opened a different generation pack");
            }
            checkStandalone(scratch, pack, access, server, worker);
            try (var pilot = AuramEngineSmoke.open(root.resolve("pilot"), access, SEED, HEIGHT)) {
                require("auram v4".equals(pilot.dimensionLabel()), "pilot dimension changed");
                require("minecraft:plains".equals(generate(pilot, worker).biome(0, MIN, 0)), "pilot biome");
                require(pilot.habitat(0, 0, pilot.column(0, 0)) != null, "pilot habitat missing");
            }
            require(IrisPlatforms.getOrNull() == null, "pilot remained bound");
            System.out.println("PackEngineSmoke passed");
        } finally {
            worker.shutdownNow();
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static void checkStandalone(Path scratch, AuramEngine.Pack pack, RegistryAccess access,
                                        Thread server, ExecutorService worker) throws Exception {
        var mismatch = new AuramEngine.Pack(pack.directory(), "orchard", SEED, MIN, HEIGHT, LOGICAL, WATER + 1);
        try (var unexpected = AuramEngine.openPreview(scratch, mismatch, access, server)) {
            throw new AssertionError("accepted wrong water " + unexpected.dimensionLabel());
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("water Y 50"), "unexpected rejection " + expected);
        }
        require(IrisPlatforms.getOrNull() == null, "failed preview leaked binding");
        try (var first = AuramEngine.openPreview(scratch, pack, access, server);
             var next = AuramEngine.openPreview(scratch, pack, access, server)) {
            first.close();
            require(count(generate(next, worker), "minecraft:andesite") > 0, "reload lost standalone services");
        }
        require(IrisPlatforms.getOrNull() == null, "standalone preview remained bound");
        try (var files = Files.list(scratch)) {
            require(files.findAny().isEmpty(), "preview left world files behind");
        }
    }

    private static AuramEngine.Terrain generate(AuramEngine engine, ExecutorService worker) throws Exception {
        // Hydrology can wait for its real plan on a generation worker.
        return worker.submit(() -> engine.generate(CX, CZ)).get();
    }

    private static void compare(AuramEngine.Terrain game, AuramEngine.Terrain old, AuramEngine.Terrain edited) {
        int changed = 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = MIN; y < MIN + HEIGHT; y++) {
            require("minecraft:forest".equals(game.biome(x, y, z)), "missing authored biome");
            require("minecraft:forest".equals(old.biome(x, y, z)), "wrong snapshot biome");
            require("minecraft:forest".equals(edited.biome(x, y, z)), "wrong edited biome");
            String before = game.block(x, y, z);
            require(before.equals(old.block(x, y, z)), "preview diverged from runtime before edit");
            String after = edited.block(x, y, z);
            if (!before.equals(after)) {
                require(before.equals("minecraft:granite") && after.equals("minecraft:andesite"),
                        "unexpected change at " + x + "," + y + "," + z + " from " + before + " to " + after);
                changed++;
            }
        }
        require(changed > 0, "layer edit changed no blocks");
        System.out.println("ModeOverworld orchard v4 minecraft:forest layer replacements=" + changed);
    }

    private static int count(AuramEngine.Terrain terrain, String block) {
        int count = 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = MIN; y < MIN + HEIGHT; y++) {
            if (block.equals(terrain.block(x, y, z))) count++;
        }
        return count;
    }

    private static void writePack(Path root) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve("dimensions")).resolve("orchard.json"), """
                {
                  "name": "Orchard", "version": 4, "mode": {"type": "OVERWORLD"}, "environment": "NORMAL",
                  "dimensionHeight": {"min": -64, "max": 320}, "logicalHeight": 320, "fluidHeight": 50,
                  "regions": ["valley"], "carvingEnabled": false, "decorate": false, "postProcessing": false,
                  "importedFeatures": {"enabled": false, "mods": false},
                  "rockPalette": {"palette": [{"block": "minecraft:stone"}]},
                  "fluidPalette": {"palette": [{"block": "minecraft:water"}]}
                }
                """);
        Files.writeString(Files.createDirectories(root.resolve("regions")).resolve("valley.json"), """
                {
                  "name": "Valley", "landBiomes": ["grove"], "shoreBiomes": ["grove"],
                  "seaBiomes": ["grove"], "caveBiomes": ["grove"]
                }
                """);
        Files.writeString(Files.createDirectories(root.resolve("generators")).resolve("flat.json"), """
                {
                  "seed": 310, "interpolator": {"function": "NONE", "horizontalScale": 1},
                  "composite": [{"seed": 310, "style": {"style": "FLAT"}}]
                }
                """);
        writeLayer(root, "granite");
    }

    private static void writeLayer(Path root, String material) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve("biomes")).resolve("grove.json"), """
                {
                  "name": "Grove", "derivative": "minecraft:forest", "vanillaDerivative": "minecraft:forest",
                  "layers": [{"minHeight": 2, "maxHeight": 2, "palette": [{"block": "minecraft:%s"}]}],
                  "generators": [{"generator": "flat", "min": 32, "max": 32}]
                }
                """.formatted(material));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
