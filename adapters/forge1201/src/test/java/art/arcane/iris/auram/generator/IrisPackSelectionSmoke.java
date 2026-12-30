package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.command.StudioLifecycleSmoke;
import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.OverworldPack;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.history.GenerationPackFingerprint;
import art.arcane.iris.world.history.GenerationPackRepository;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

/** Exercise the shipped preset, its physical biome resources and the native bake without starting a world. */
public final class IrisPackSelectionSmoke {
    private IrisPackSelectionSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        run(VanillaRegistries.createLookup(), List.of(args).contains("--studio-4024"));
    }

    static void run(HolderLookup.Provider vanilla) throws Exception {
        run(vanilla, false);
    }

    private static void run(HolderLookup.Provider vanilla, boolean fullPack) throws Exception {
        var dimensions = json("data/irisworldgen/worldgen/world_preset/auram.json").getAsJsonObject("dimensions");
        var marker = dimensions.getAsJsonObject("minecraft:overworld").getAsJsonObject("generator");
        require(marker.get("type").getAsString().equals("irisworldgen:iris")
                && marker.get("auram_pack").getAsString().equals("overworld") && !marker.has("habitat_version"),
                "wrong Iris preset selection");

        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        vanilla.lookupOrThrow(Registries.BIOME).listElements()
                .forEach(holder -> biomes.register(holder.key(), holder.value(), Lifecycle.stable()));
        var rows = json("data/irisworldgen/auram/overworld-biomes.json").getAsJsonArray("biomes");
        require(rows.size() > 0, "missing Iris biome roster");
        var authored = new ArrayList<Holder<Biome>>();
        var vanillaOps = RegistryOps.create(JsonOps.INSTANCE, vanilla);
        for (var entry : rows) {
            var row = entry.getAsJsonObject();
            var id = ResourceLocation.tryParse(row.get("physical_key").getAsString());
            var data = json(row.get("resource").getAsString());
            var biome = Biome.DIRECT_CODEC.parse(vanillaOps, data).getOrThrow(false, error -> {
                throw new AssertionError("Invalid biome " + id + " " + error);
            });
            authored.add(biomes.register(ResourceKey.create(Registries.BIOME, id), biome, Lifecycle.stable()));
        }
        biomes.freeze();
        var settings = vanilla.lookupOrThrow(Registries.NOISE_SETTINGS);
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(), settings,
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)));
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var saved = new CompoundTag();
        saved.putString("dimension", "auram");
        saved.putString("auram_pack", "overworld");
        var bad = saved.copy();
        for (String key : List.of("", "auram", "../overworld")) {
            bad.putString("auram_pack", key);
            require(codec.parse(ops, bad).error().isPresent(), "accepted pack " + key);
        }
        bad.putInt("auram_pack", 42);
        require(codec.parse(ops, bad).error().isPresent(), "treated a non-string pack as absent");
        bad = saved.copy();
        bad.putInt("habitat_version", 2);
        require(codec.parse(ops, bad).error().isPresent(), "mixed pack and pilot");

        var plains = biomes.asLookup().getOrThrow(Biomes.PLAINS);
        var base = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains),
                settings.getOrThrow(NoiseGeneratorSettings.OVERWORLD));
        try (var preset = codec.parse(RegistryOps.create(JsonOps.INSTANCE, registries), marker).result().orElseThrow();
             var live = preset.apply(base)) {
            require(preset.irisPackSelected() && preset.apply(1L) == preset.getBiomeSource()
                    && codec.encodeStart(ops, preset).result().orElseThrow().equals(saved), "changed decoded preset");
            require(live.irisPackSelected() && live.getBiomeSource() == base.getBiomeSource()
                    && live.generatorSettings() == base.generatorSettings(), "lost baked inputs");
            require(!live.irisHabitatsEnabled() && live.irisHabitatVersion() == 0
                    && live.planCamp(1, 2, 3L, (x, y, z) -> true).isEmpty(), "enabled pilot route");
            for (var kind : RelicPlanner.Kind.values()) {
                require(live.planRelic(kind, 1, 2, 3L, (x, y, z) -> true).isEmpty(), "enabled relic " + kind);
            }
            var source = (IrisBiomeSource) live.apply(104729L);
            require(source == live.apply(104729L) && source.delegate() == base.getBiomeSource()
                    && source.possibleBiomes().contains(plains) && source.possibleBiomes().containsAll(authored),
                    "lost final provider or pack roster");
            require(source.getNoiseBiome(-1, -16, 3, Climate.empty()) == plains, "sampled before engine bind");
            var encoded = codec.encodeStart(ops, live).result().orElseThrow();
            require(encoded.equals(saved), "lost baked selection");
            try (var decoded = codec.parse(ops, encoded).result().orElseThrow(); var reopened = decoded.apply(base)) {
                require(reopened.irisPackSelected() && !reopened.irisHabitatsEnabled()
                        && reopened.apply(104729L) != source
                        && reopened.apply(104729L).possibleBiomes().equals(source.possibleBiomes()), "lost reopened roster");
            }

            IrisStudioPinChecks.run(registries, preset, base, fullPack);
            if (fullPack) reentry(registries, biomes, authored.get(0), base, saved);
            checkStages(live, biomes);
        }
        System.out.println("PASS Iris preset, Studio codec, native bake, authorized startup, reopen, stage ownership and vein hosts");
    }

    private static void reentry(HolderLookup.Provider lookup, MappedRegistry<Biome> biomes, Holder<Biome> authored,
                                NoiseBasedChunkGenerator base, CompoundTag bundled) throws Exception {
        var entries = new ArrayList<Registry<?>>();
        AuramEngineSmoke.vanillaRegistries().registries().filter(entry -> !entry.key().equals(Registries.BIOME))
                .forEach(entry -> entries.add(entry.value()));
        entries.add(biomes);
        var access = new RegistryAccess.ImmutableRegistryAccess(entries).freeze();
        var ops = RegistryOps.create(NbtOps.INSTANCE, lookup);
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var root = Files.createTempDirectory("iris-studio-reentry-").toRealPath();
        try {
            long seed = 104729L;
            var world = Files.createDirectory(root.resolve("bundled"));
            var pack = OverworldPack.pack(world.resolve("iris"), seed);
            String fingerprint = GenerationPackFingerprint.compute(pack.directory(), 2);
            try (var decoded = codec.parse(ops, bundled).result().orElseThrow(); var generator = decoded.apply(base)) {
                StudioLifecycleSmoke.overlap(root, generator, base, () -> {
                    var owner = Thread.currentThread();
                    AuramGenerators.prepareIris(generator, world, seed, access, owner);
                    require(!IrisPlatforms.isBound(), "bundled startup inherited the previous platform");
                    try (var engine = AuramEngine.openPack(world.resolve("iris/runtime/overworld"), pack, null,
                            access, owner)) {
                        var key = authored.unwrapKey().orElseThrow().location().toString();
                        require(fingerprint.equals(engine.generationPackFingerprint())
                                && IrisPlatforms.get().registries().biome(key).nativeHandle() == authored.value(),
                                "bundled restart used the wrong pack or registry");
                    }
                });
            }

            var pinned = Files.createDirectory(root.resolve("pinned"));
            new GenerationPackRepository(pinned).publish(fingerprint, fingerprint, 2, pack.directory());
            var saved = bundled.copy();
            saved.putString("auram_pack", "studio-v2-" + fingerprint);
            try (var decoded = codec.parse(ops, saved).result().orElseThrow(); var generator = decoded.apply(base)) {
                require(generator.studioFingerprint().orElseThrow().equals(fingerprint), "lost saved pin");
                StudioLifecycleSmoke.overlap(root, generator, base,
                        () -> AuramGenerators.prepareIris(generator, pinned, seed, access, Thread.currentThread()));
                require(fingerprint.equals(GenerationPackFingerprint.compute(
                        AuramGenerators.requirePin(pinned, fingerprint, seed).directory(), 2)), "changed save-local pin");
            }
            System.out.println("PASS Studio retirement before bundled engine bind and saved pin projection");
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    // Supply just a completed Iris snapshot. Exercise the real NOISE writer without opening a server or engine.
    @SuppressWarnings("unchecked")
    private static void checkStages(IrisChunkGenerator live, MappedRegistry<Biome> biomes) throws Exception {
        var bounds = LevelHeightAccessor.create(live.getMinY(), live.getGenDepth());
        var pos = new ChunkPos(-1, 3);
        var chunk = new ProtoChunk(pos, UpgradeData.EMPTY, bounds, biomes, null);
        var deep = Blocks.DEEPSLATE.defaultBlockState();
        var ore = Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState();
        var air = Blocks.CAVE_AIR.defaultBlockState();
        var data = new BlockState[bounds.getHeight() * 256];
        Arrays.fill(data, Blocks.AIR.defaultBlockState());
        int i = (-12 - bounds.getMinBuildHeight()) * 256 + 15;
        for (var state : List.of(deep, deep, ore, air, Blocks.STONE.defaultBlockState())) {
            data[i] = state;
            i += 256;
        }
        var constructor = IrisTerrain.Snapshot.class.getDeclaredConstructor(int.class, BlockState[].class);
        constructor.setAccessible(true);
        var snapshot = constructor.newInstance(bounds.getMinBuildHeight(), data);
        var terrain = field(live, "terrain").get(live);
        field(terrain, "capacity").setInt(terrain, 1);
        var chunks = (Map<Long, IrisTerrain.Snapshot>) field(terrain, "chunks").get(terrain);
        chunks.put(ChunkPos.asLong(pos.x, pos.z), snapshot);
        live.accept((random, key) -> point -> {
            require(point.blockX() == -1 && point.blockZ() == 48, "incorrect signed vein coordinates");
            return point.blockY() == -11 ? null : Blocks.RAW_IRON_BLOCK.defaultBlockState();
        });
        live.fillFromNoise(Runnable::run, null, null, null, chunk).join();
        // Neither surface overload nor either carving step may access any native generation inputs.
        live.buildSurface(null, null, null, chunk);
        live.buildSurface(chunk, null, null, null, null, biomes, null);
        for (var step : GenerationStep.Carving.values()) {
            live.applyCarvers(null, 104729L, null, null, null, chunk, step);
        }
        var section = chunk.getSection(chunk.getSectionIndex(-12));
        require(section.getBlockState(15, 4, 0).is(Blocks.RAW_IRON_BLOCK)
                && section.getBlockState(15, 5, 0) == deep && section.getBlockState(15, 6, 0) == ore
                && section.getBlockState(15, 7, 0) == air && section.getBlockState(15, 8, 0).is(Blocks.RAW_IRON_BLOCK),
                "incorrect authored vein hosts or fallback");
        require(chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, 15, 0) == -8
                && chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, 15, 0) == -8, "incorrect NOISE heights");
        // An unbound generator cannot answer base queries, even with a matching final snapshot.
        try {
            live.getBaseColumn(-1, 48, bounds, null);
            throw new AssertionError("used final content as a natural column");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Overworld lifetime"), "unexpected column failure");
        }
    }

    private static java.lang.reflect.Field field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static JsonObject json(String path) throws IOException {
        try (var input = IrisPackSelectionSmoke.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Missing resource " + path);
            return JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
