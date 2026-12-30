package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.command.StudioCreationChecks;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.ForgeBiomeChunkSmoke;
import art.arcane.iris.auram.engine.OverworldPack;
import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.auram.studio.StudioWorkspace;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.studio.editor.StudioPreviewRevision;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import net.minecraft.world.level.storage.PrimaryLevelData;

/** Runs with the same real biome roster and winning native generator as IrisPackSelectionSmoke. */
final class IrisStudioPinChecks {
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID OTHER = new UUID(0, 2);
    private static final long SEED = 104729L;
    private static final Supplier<Path> NO_EXPORTS = () -> {
        throw new AssertionError("Resolved an owner path without an authorized request");
    };

    private IrisStudioPinChecks() {}

    static void run(HolderLookup.Provider registries, IrisChunkGenerator preset, NoiseBasedChunkGenerator base,
                    boolean fullPack) throws IOException {
        strictCodec(registries, base);
        Path root = Files.createTempDirectory("auram-studio-pin-").toRealPath();
        try {
            Path iris = root.resolve("iris");
            var saves = LevelStorageSource.createDefault(root.resolve("saves"));
            Path studio = iris.resolve("studio").resolve(OWNER.toString());
            Path project = fullPack ? editedOverworld(studio, root) : fixture(studio);
            String g = GenerationPackFingerprint.compute(project, 2);
            StudioExports.create(iris, OWNER, project, StudioPreviewRevision.read(project), g, SEED + 1);
            StudioCreationChecks.run(preset, base, LevelStorageSource.createDefault(root.resolve("fresh")),
                    iris, OWNER, g, SEED);
            deny(preset, base, saves, g, OTHER);
            deny(preset, base, saves, g, null);
            existing(preset, base, LevelStorageSource.createDefault(root.resolve("existing")), g);
            Path old = reproduceOldOrder(registries, preset, base,
                    LevelStorageSource.createDefault(root.resolve("legacy")), iris, g);
            byte[] prior = Files.readAllBytes(old);
            failedCreation(preset, base, saves, iris, g);
            checkStartup(registries, preset, base, saves, iris, g, fullPack);
            require(Arrays.equals(prior, Files.readAllBytes(old)), "retry modified the earlier save");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static Path fixture(Path studio) throws IOException {
        Path project = studio.resolve("packs/overworld");
        Files.createDirectories(project.resolve("dimensions"));
        Files.writeString(project.resolve("dimensions/overworld.json"), """
                {"mode":{"type":"OVERWORLD"},"version":4024,"environment":"NORMAL",
                 "dimensionHeight":{"min":-64,"max":1024},"logicalHeight":1088,"fluidHeight":62}
                """);
        return project;
    }

    private static Path editedOverworld(Path studio, Path root) throws IOException {
        Path project = StudioWorkspace.open(studio, OverworldPack.install(root.resolve("bundle")));
        String originalRevision = StudioPreviewRevision.read(project);
        Path file = project.resolve("biomes/ocean/dark-depth-ocean.json");
        var biome = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var link = biome.getAsJsonArray("generators").get(0).getAsJsonObject();
        link.addProperty("min", -48);
        link.addProperty("max", -38);
        Files.writeString(file, biome.toString());
        require(!originalRevision.equals(StudioPreviewRevision.read(project)), "Dark depths edit did not change revision");
        return project;
    }

    private static void strictCodec(HolderLookup.Provider registries, NoiseBasedChunkGenerator base) {
        var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        var codec = IrisChunkGenerator.IRIS_CODEC;
        JsonObject marker = new JsonObject();
        marker.addProperty("dimension", "auram");
        try (var pilot = codec.parse(ops, marker).result().orElseThrow(); var live = pilot.apply(base)) {
            require(!live.irisPackSelected() && live.auramPack().isEmpty() && live.irisHabitatVersion() == 0
                    && codec.encodeStart(ops, live).result().orElseThrow().equals(marker), "lost pilot default");
        }
        String prefix = "studio-v2-";
        String g = "ab09".repeat(16);
        for (String invalid : List.of(g, prefix, prefix + g.substring(1), prefix + g + "0", prefix + g.toUpperCase(),
                prefix + g + "\n", prefix + "../" + g, "studio-v1-" + g, "overworld ")) {
            marker.addProperty("auram_pack", invalid);
            require(codec.parse(ops, marker).error().isPresent(), "accepted pack " + invalid);
        }
        for (String invalid : List.of("null", "true", "0", "[]", "{}")) {
            marker.add("auram_pack", JsonParser.parseString(invalid));
            require(codec.parse(ops, marker).error().isPresent(), "ignored malformed pack " + invalid);
        }
        marker.addProperty("auram_pack", prefix + g);
        for (String invalid : List.of("null", "false", "1", "0.5", "4294967296", "\"0\"", "[]")) {
            marker.add("habitat_version", JsonParser.parseString(invalid));
            require(codec.parse(ops, marker).error().isPresent(), "accepted habitat " + invalid);
        }
        marker.remove("habitat_version");
        try (var decoded = codec.parse(ops, marker).result().orElseThrow()) {
            require(codec.encodeStart(ops, decoded).result().orElseThrow().equals(marker)
                    && !decoded.hasStudioRequest(OWNER), "JSON changed the key or granted a request");
        }
    }

    private static Exception rejected(LevelStorageAccess storage, IrisChunkGenerator selected, IrisChunkGenerator live,
                                      UUID owner, Supplier<Path> root) {
        var problem = new AtomicReference<Exception>();
        var result = StudioWorldPin.publish(Optional.of(storage), selected, live, owner, SEED, root, problem::set);
        require(result.isEmpty() && problem.get() != null, "failed publication would reach saveDataTag");
        return problem.get();
    }

    private static void deny(IrisChunkGenerator preset, NoiseBasedChunkGenerator base, LevelStorageSource saves,
                             String g, UUID owner) throws IOException {
        try (var selected = preset.withStudioExport(OWNER, g); var baked = selected.apply(base)) {
            var failure = rejected(saves.createAccess("denied"), selected, baked, owner, NO_EXPORTS);
            require(failure instanceof IllegalStateException && failure.getMessage().contains("selecting owner"),
                    "wrong denial " + failure);
            require(!selected.hasStudioRequest(OWNER), "authorization failure retained request");
        }
    }

    private static void existing(IrisChunkGenerator preset, NoiseBasedChunkGenerator base, LevelStorageSource saves,
                                 String g) throws IOException {
        for (var file : List.of(LevelResource.LEVEL_DATA_FILE, LevelResource.OLD_LEVEL_DATA_FILE)) {
            try (var selected = preset.withStudioExport(OWNER, g); var live = selected.apply(base)) {
                var storage = saves.createAccess(file.getId());
                Path existing = Files.writeString(storage.getLevelPath(file), "keep");
                var failure = rejected(storage, selected, live, OWNER, NO_EXPORTS);
                require(failure instanceof IOException && Files.readString(existing).equals("keep")
                        && !selected.hasStudioRequest(OWNER), "overwrote existing world");
            }
        }
    }

    // Negative control for the old save-first order. This test alone calls publication
    // after saveDataTag. Production must never try to repair this by importing on reopen.
    private static Path reproduceOldOrder(HolderLookup.Provider registries, IrisChunkGenerator preset,
                                          NoiseBasedChunkGenerator base, LevelStorageSource saves,
                                          Path iris, String g) throws IOException {
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        Path world = saves.getBaseDir().resolve("legacy");
        Path metadata;
        try (var storage = saves.createAccess("legacy"); var choice = preset.withStudioExport(OWNER, g);
             var live = choice.apply(base)) {
            metadata = storage.getLevelPath(LevelResource.LEVEL_DATA_FILE);
            writeSelection(storage, (CompoundTag) codec.encodeStart(ops, live).result().orElseThrow());
            require(!saves.findLevelCandidates().isEmpty(), "old save-first control did not write metadata");
            Files.writeString(world.resolve("iris"), "preserve");
            try {
                StudioExports.publish(world, iris, OWNER, choice.consumeStudioRequest(live, OWNER), SEED);
                throw new AssertionError("old order did not fail publication");
            } catch (IOException expected) {
                require(Files.readString(world.resolve("iris")).equals("preserve"), "replaced existing data");
            }
        }
        var payload = NbtIo.readCompressed(metadata.toFile()).getCompound("Data").getCompound("generator");
        try (var decoded = codec.parse(ops, payload).result().orElseThrow()) {
            require(!decoded.hasStudioRequest(OWNER), "old save restored import authority");
            missingPin(() -> AuramGenerators.requirePin(world, decoded.studioFingerprint().orElseThrow(), SEED));
        }
        return metadata;
    }

    private static void failedCreation(IrisChunkGenerator preset, NoiseBasedChunkGenerator base,
                                       LevelStorageSource saves, Path iris, String g) throws IOException {
        try (var storage = saves.createAccess("stock")) {
            var untouched = Optional.of(storage);
            require(StudioWorldPin.publish(untouched, preset, base, OWNER, SEED, NO_EXPORTS,
                    problem -> { throw new AssertionError(problem); }) == untouched, "intercepted stock creation");
        }
        try (var selected = preset.withStudioExport(OWNER, g); var unrelated = preset.withStudioExport(OWNER, g);
             var foreign = unrelated.apply(base)) {
            require(rejected(saves.createAccess("foreign"), selected, foreign, OWNER, NO_EXPORTS)
                    instanceof IllegalStateException, "accepted a different screen's matching digest");
        }
        try (var choice = preset.withStudioExport(OWNER, "0".repeat(64)); var missing = choice.apply(base)) {
            require(rejected(saves.createAccess("missing"), choice, missing, OWNER, () -> iris)
                    instanceof IOException, "accepted missing owner export");
            require(!missing.hasStudioRequest(OWNER), "failed publication retained authority");
            missingPin(() -> AuramGenerators.requirePin(saves.getBaseDir().resolve("missing"),
                    missing.studioFingerprint().orElseThrow(), SEED));
        }
        try (var choice = preset.withStudioExport(OWNER, g); var live = choice.apply(base)) {
            require(StudioWorldPin.publish(Optional.empty(), choice, live, OWNER, SEED, NO_EXPORTS,
                    problem -> { throw new AssertionError(problem); }).isEmpty() && choice.hasStudioRequest(OWNER),
                    "cancelled allocation consumed permission");
            // Real publication failure after allocation. Simulate an unwritable repository without
            // chmod or deleting anything. A later attempt must use a fresh screen confirmation.
            var storage = saves.createAccess("failed");
            Path world = storage.getLevelPath(LevelResource.ROOT).normalize();
            Files.writeString(world.resolve("iris"), "preserve");
            var failure = rejected(storage, choice, live, OWNER, () -> iris);
            require(failure instanceof IOException && !live.hasStudioRequest(OWNER), "publication did not fail");
            require(Files.readString(world.resolve("iris")).equals("preserve")
                    && saves.findLevelCandidates().isEmpty(), "failed attempt wrote selectable metadata");
            // Obtain the same lock again. The request must remain spent even on a second allocation.
            require(rejected(saves.createAccess("failed"), choice, live, OWNER, NO_EXPORTS)
                    instanceof IllegalStateException, "retry without re-selection");
        }
    }

    // The mapped smoke has no modded generator dispatch registry. Save the actual codec payload
    // through vanilla LevelStorageAccess and read the compressed result through NbtIo.
    private static void writeSelection(LevelStorageAccess storage, CompoundTag marker) {
        var settings = new LevelSettings("Studio pin", GameType.SURVIVAL, false, Difficulty.NORMAL, false,
                new GameRules(), WorldDataConfiguration.DEFAULT);
        var data = new PrimaryLevelData(settings, new WorldOptions(SEED, true, false),
                PrimaryLevelData.SpecialWorldProperty.NONE, Lifecycle.stable()) {
            @Override
            public CompoundTag createTag(RegistryAccess registries, CompoundTag player) {
                CompoundTag data = new CompoundTag();
                data.put("generator", marker);
                data.putBoolean("initialized", false);
                return data;
            }
        };
        storage.saveDataTag(RegistryAccess.EMPTY, data);
    }

    private static void checkStartup(HolderLookup.Provider registries, IrisChunkGenerator preset,
                                     NoiseBasedChunkGenerator base, LevelStorageSource saves, Path iris, String g,
                                     boolean fullPack) throws IOException {
        Path world = saves.getBaseDir().resolve("retry");
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var saved = new CompoundTag();
        saved.putString("dimension", "auram");
        saved.putString("auram_pack", "studio-v2-" + g);
        try (var selected = preset.withStudioExport(OWNER, g); var reset = selected.withBundledOverworld();
             var live = selected.apply(base); var second = selected.apply(base);
             var decoded = codec.parse(ops, saved).result().orElseThrow(); var reopen = decoded.apply(base)) {
            require(preset != selected && reset != selected && live != selected && second != live
                    && "overworld".equals(preset.auramPack().orElseThrow()) && preset.auramPack().equals(reset.auramPack())
                    && !reset.hasStudioRequest(OWNER) && !preset.hasStudioRequest(OWNER), "mutated preset or reset");
            require(selected.apply(SEED) == selected.getBiomeSource() && live.getBiomeSource() == base.getBiomeSource()
                    && live.generatorSettings() == base.generatorSettings() && live.apply(SEED) instanceof IrisBiomeSource
                    && !live.irisHabitatsEnabled() && live.irisPackSelected(), "lost native bake or pack roster");
            for (var generator : List.of(selected, live, decoded, reopen)) {
                require(saved.equals(codec.encodeStart(ops, generator).result().orElseThrow())
                        && generator.auramPack().equals(selected.auramPack()), "wrong NBT or serialized authority");
            }
            require(selected.hasStudioRequest(OWNER) && live.hasStudioRequest(OWNER)
                    && !live.hasStudioRequest(OTHER) && !reopen.hasStudioRequest(OWNER), "wrong request owner");
            // Even on the creation path, a codec round trip cannot bootstrap from an available export.
            require(rejected(saves.createAccess("retry"), decoded, reopen, OWNER, NO_EXPORTS)
                    instanceof IllegalStateException, "decoded key authorized import");
            missingPin(() -> AuramGenerators.requirePin(world, reopen.studioFingerprint().orElseThrow(), SEED));
            require(Files.notExists(world.resolve("iris")), "created a snapshot path on an unauthorized open");
            try (var storage = saves.createAccess("retry")) {
                var allocated = Optional.of(storage);
                require(StudioWorldPin.publish(allocated, selected, live, OWNER, SEED, () -> iris,
                        problem -> { throw new AssertionError(problem); }) == allocated, "lost allocated storage");
                require(!selected.hasStudioRequest(OWNER) && !second.hasStudioRequest(OWNER), "reusable import");
                require(saves.findLevelCandidates().isEmpty(), "unexpected early metadata");
                var exact = AuramGenerators.requirePin(world, g, SEED);
                require(exact.seed() == SEED && exact.directory().equals(world.resolve("iris/generation/epochs")
                        .resolve(g).resolve("pack")) && "overworld".equals(exact.dimensionKey()), "wrong pinned pack");
                writeSelection(storage, (CompoundTag) codec.encodeStart(ops, live).result().orElseThrow());
            }
            require(saves.findLevelCandidates().levels().size() == 1, "expected only the successful retry");
            Files.move(iris, iris.resolveSibling("offline"));
            var pack = AuramGenerators.requirePin(world, g, SEED);
            try (var storage = saves.createAccess("retry")) {
                var data = NbtIo.readCompressed(storage.getLevelPath(LevelResource.LEVEL_DATA_FILE).toFile())
                        .getCompound("Data");
                require(!data.getBoolean("initialized") && data.getCompound("generator").equals(saved),
                        "wrong initial level.dat");
                try (var loaded = codec.parse(ops, data.getCompound("generator")).result().orElseThrow();
                     var startup = loaded.apply(base)) {
                    require(!startup.hasStudioRequest(OWNER) && pack.equals(AuramGenerators.requirePin(world,
                            startup.studioFingerprint().orElseThrow(), SEED)), "reopen needs an owner export");
                }
            }
            require(pack.equals(AuramGenerators.requirePin(world, second.studioFingerprint().orElseThrow(), SEED))
                    && pack.equals(AuramGenerators.requirePin(world, reopen.studioFingerprint().orElseThrow(), SEED)),
                    "lost pinned copy on repeated startup");
            if (fullPack) {
                var access = AuramEngineSmoke.vanillaRegistries();
                AuramGenerators.validateStartup(pack, g, access, Thread.currentThread());
                require(!IrisPlatforms.isBound(), "startup lease leaked into engine bind");
                ForgeBiomeChunkSmoke.published(world, pack, g);
                System.out.println("PASS Studio 4024 edited world pin and startup projection " + g);
            }
            Files.writeString(pack.directory().resolve("dimensions/overworld.json"), "{}");
            missingPin(() -> AuramGenerators.requirePin(world, reopen.studioFingerprint().orElseThrow(), SEED));
            missingPin(() -> AuramGenerators.requirePin(world, g, SEED));
            AtomicDirectoryPublisher.deleteTree(pack.directory());
            missingPin(() -> AuramGenerators.requirePin(world, reopen.studioFingerprint().orElseThrow(), SEED));
        }
    }

    private static void missingPin(Runnable open) {
        try {
            open.run();
            throw new AssertionError("missing or stale Studio snapshot accepted");
        } catch (UncheckedIOException expected) {
            require(expected.getMessage().contains("snapshot"), "missing recovery message");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
