package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.generator.IrisBiomeSource;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraftforge.eventbus.api.IEventBus;

/** Check both shipped relic registrations after vanilla bootstrap, without loading any chunks. */
public final class IrisRelicSmoke {
    private static final long SEED = 104729L;

    private IrisRelicSmoke() {}

    public static void run() throws Exception {
        MethodHandles.publicLookup().findStatic(IrisRelic.class, "register", MethodType.methodType(void.class, IEventBus.class));
        require(IrisRelic.TYPE.getId().equals(id("relic")) && IrisRelic.TYPE.getKey().isFor(Registries.STRUCTURE_TYPE),
                "wrong relic type");
        require(IrisRelic.PIECE.getId().equals(id("relic")) && IrisRelic.PIECE.getKey().isFor(Registries.STRUCTURE_PIECE),
                "wrong relic piece");

        var vanilla = VanillaRegistries.createLookup();
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        IrisBiomeSource.Habitats.resolve(biomes.createRegistrationLookup());
        var structures = new MappedRegistry<Structure>(Registries.STRUCTURE, Lifecycle.stable());
        var sets = new MappedRegistry<StructureSet>(Registries.STRUCTURE_SET, Lifecycle.stable());
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(), structures.asLookup(), sets.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS)));
        var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        var burrow = decode(ops, biomes, "old_burrow", RelicPlanner.Kind.OLD_BURROW, "plains", "temperate_plains");
        var circle = decode(ops, biomes, "plains_stone_circle", RelicPlanner.Kind.PLAINS_STONE_CIRCLE,
                "forest", "osaka_violet_forest");
        structures.register(ResourceKey.create(Registries.STRUCTURE, id("old_burrow")), burrow, Lifecycle.stable());
        structures.register(ResourceKey.create(Registries.STRUCTURE, id("plains_stone_circle")), circle, Lifecycle.stable());
        structures.createRegistrationLookup().getOrThrow(ResourceKey.create(Registries.STRUCTURE, id("plains_camp")));
        var camp = set(ops, "plains_camp");
        sets.register(ResourceKey.create(Registries.STRUCTURE_SET, id("plains_camp")), camp, Lifecycle.stable());
        sets.freeze(); // Vanilla binds the camp holder here, before exclusion checks read its value.

        var marker = new JsonObject();
        marker.addProperty("dimension", "auram");
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var plains = vanilla.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        try (var legacy = codec.parse(ops, marker).getOrThrow(false, System.err::println)) {
            var normal = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains), legacy.generatorSettings());
            var random = RandomState.create(normal.generatorSettings().value(), vanilla.lookupOrThrow(Registries.NOISE), SEED);
            var state = ChunkGeneratorStructureState.createForFlat(random, SEED, normal.getBiomeSource(), Stream.empty());
            checkPlacement(ops, state);
            marker.addProperty("habitat_version", 1);
            var fresh = marker.deepCopy();
            fresh.addProperty("habitat_version", 2);
            try (var disabled = legacy.apply(normal);
                 var old = codec.parse(ops, marker).getOrThrow(false, System.err::println);
                 var v1 = old.apply(normal);
                 var preset = codec.parse(ops, fresh).getOrThrow(false, System.err::println);
                 var unbound = preset.apply(normal)) {
                require(disabled.irisHabitatVersion() == 0 && v1.irisHabitatVersion() == 1
                        && preset.irisHabitatVersion() == 0 && unbound.irisHabitatVersion() == 2
                        && unbound.dimensionLabel() == null, "invalid guard fixtures");
                for (var generator : List.of(normal, disabled, v1, preset, unbound)) {
                    var context = new Structure.GenerationContext(RegistryAccess.EMPTY, generator,
                            generator.getBiomeSource(), random, null, SEED, new ChunkPos(-249, -64),
                            LevelHeightAccessor.create(-64, 384), biome -> {
                                throw new AssertionError("queried unbound habitat");
                            });
                    require(burrow.findValidGenerationPoint(context).isEmpty()
                            && circle.findValidGenerationPoint(context).isEmpty(), "unexpected relic start");
                }
            }
        }
        checkFootprint();
        System.out.println("PASS relic kinds, tags, settings, placement, camp exclusion, start guards and footprint");
    }

    private static IrisRelic decode(RegistryOps<JsonElement> ops, MappedRegistry<Biome> biomes, String name,
                                    RelicPlanner.Kind kind, String host, String child) throws Exception {
        var tag = biomes.getOrCreateTag(TagKey.create(Registries.BIOME, id("has_structure/" + name)));
        var members = data("tags/worldgen/biome/has_structure/" + name);
        var values = members.getAsJsonArray("values");
        require(!members.get("replace").getAsBoolean() && values.size() == 2
                && values.get(0).getAsString().equals("irisworldgen:" + child)
                && values.get(1).getAsString().equals("minecraft:" + host), "incorrect tag " + name);
        var json = data("worldgen/structure/" + name);
        require(json.get("type").getAsString().equals(IrisRelic.TYPE.getId().toString()), "unregistered type");
        var relic = IrisRelic.CODEC.parse(ops, json).getOrThrow(false, System.err::println);
        require(relic.kind() == kind && relic.biomes() == tag && relic.spawnOverrides().isEmpty()
                && relic.step() == GenerationStep.Decoration.SURFACE_STRUCTURES
                && relic.terrainAdaptation() == TerrainAdjustment.NONE, "incorrect settings " + name);
        var encoded = IrisRelic.CODEC.encodeStart(ops, relic).getOrThrow(false, System.err::println);
        require(IrisRelic.CODEC.parse(ops, encoded).getOrThrow(false, System.err::println).kind() == kind,
                "kind round trip");
        json.remove("kind");
        require(IrisRelic.CODEC.parse(ops, json).error().isPresent(), "accepted missing kind");
        json.addProperty("kind", "plains_camp");
        require(IrisRelic.CODEC.parse(ops, json).error().isPresent(), "accepted camp as relic");
        return relic;
    }

    private static StructureSet set(RegistryOps<JsonElement> ops, String name) throws Exception {
        var set = StructureSet.DIRECT_CODEC.parse(ops, data("worldgen/structure_set/" + name))
                .getOrThrow(false, System.err::println);
        require(set.structures().size() == 1 && set.structures().get(0).weight() == 1
                && set.structures().get(0).structure().is(id(name)), "wrong structure set " + name);
        return set;
    }

    private static void checkPlacement(RegistryOps<JsonElement> ops, ChunkGeneratorStructureState state) throws Exception {
        var burrow = (RandomSpreadStructurePlacement) set(ops, "old_burrow").placement();
        var circle = (RandomSpreadStructurePlacement) set(ops, "plains_stone_circle").placement();
        require(burrow.spacing() == 16 && burrow.separation() == 7 && burrow.spreadType() == RandomSpreadType.LINEAR
                && circle.spacing() == 42 && circle.separation() == 18 && circle.spreadType() == RandomSpreadType.LINEAR,
                "wrong spread");
        var historic = new ChunkPos(5, 127);
        require(circle.getPotentialStructureChunk(SEED, 5, 127).equals(historic)
                && circle.isStructureChunk(state, 5, 127) && circle.getLocatePos(historic).equals(new BlockPos(88, 0, 2040)),
                "circle grid or locate offset");
        require(burrow.getPotentialStructureChunk(SEED, 8, 134).equals(new ChunkPos(8, 134))
                && !burrow.isStructureChunk(state, 8, 134), "unprotected historic camp");
        require(burrow.getPotentialStructureChunk(SEED, -251, -29).equals(new ChunkPos(-251, -29))
                && !burrow.isStructureChunk(state, -251, -29) && burrow.isStructureChunk(state, -249, -64),
                "expected exclusion at nine chunks only");
        require(burrow.getLocatePos(new ChunkPos(-249, -64)).equals(new BlockPos(-3976, 0, -1016)),
                "burrow locate offset");
    }

    private static void checkFootprint() {
        var ground = new CampPlanner.Ground(-1, 2, 73, 75, 0, null);
        var stone = new CampPlanner.Cell(-1, 76, 2, Blocks.STONE.defaultBlockState(), null, 0);
        var air = new CampPlanner.Cell(1, 70, -2, Blocks.AIR.defaultBlockState(), null, 0);
        var roof = new CampPlanner.Cell(1, 78, -2, Blocks.STONE.defaultBlockState(), null, 0);
        var plan = new CampPlanner.Plan(List.of(ground), List.of(new CampPlanner.Piece("test", List.of(stone, air, roof))));
        var reads = new AtomicInteger();
        require(IrisRelic.fitsHabitat(plan, (x, y, z) -> x == -1 && z == 2 ? y == 73 : y == 71, (x, z) -> {
            require(x == 1 && z == -2, "resampled planned ground");
            reads.incrementAndGet();
            return 71;
        }) && reads.get() == 1, "wrong grade or repeated overhang");
        require(!IrisRelic.fitsHabitat(plan, (x, y, z) -> x == -1, (x, z) -> 71), "foreign overhang accepted");
        require(!IrisRelic.fitsHabitat(plan, (x, y, z) -> x == 1, (x, z) -> 71), "foreign ground accepted");
    }

    private static ResourceLocation id(String path) {
        return ResourceLocation.tryBuild("irisworldgen", path);
    }

    private static JsonObject data(String path) throws Exception {
        try (var input = IrisRelicSmoke.class.getResourceAsStream("/data/irisworldgen/" + path + ".json");
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
