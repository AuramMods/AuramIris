package art.arcane.iris.auram.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.random.WeightedRandomList;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings.SpawnerData;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** Offline Java 17 mapped test. Decode the shipped 4024 dataset alongside clean vanilla registries. */
public final class IrisNativeSpawnSmoke {
    private static final BlockPos POS = new BlockPos(-31, -12, 74);

    private IrisNativeSpawnSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var vanilla = VanillaRegistries.createLookup();
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        vanilla.lookupOrThrow(Registries.BIOME).listElements()
                .forEach(h -> biomes.register(h.key(), h.value(), Lifecycle.stable()));
        var rows = json("data/irisworldgen/auram/overworld-biomes.json").getAsJsonArray("biomes");
        var vanillaOps = RegistryOps.create(JsonOps.INSTANCE, vanilla);
        for (var element : rows) {
            var row = element.getAsJsonObject();
            var id = ResourceLocation.tryParse(row.get("physical_key").getAsString());
            var biome = Biome.DIRECT_CODEC.parse(vanillaOps, json(row.get("resource").getAsString()))
                    .getOrThrow(false, error -> { throw new AssertionError(id + " " + error); });
            biomes.register(ResourceKey.create(Registries.BIOME, id), biome, Lifecycle.stable());
        }
        biomes.freeze();
        var roster = IrisBiomeSource.PackBiomes.resolve(biomes.asLookup());
        var settings = vanilla.lookupOrThrow(Registries.NOISE_SETTINGS);
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(), settings,
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)));
        var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
        var preset = json("data/irisworldgen/worldgen/world_preset/auram.json").getAsJsonObject("dimensions")
                .getAsJsonObject("minecraft:overworld").getAsJsonObject("generator");
        var plains = biomes.asLookup().getOrThrow(Biomes.PLAINS);
        var base = new NoiseBasedChunkGenerator(new FixedBiomeSource(plains),
                settings.getOrThrow(NoiseGeneratorSettings.OVERWORLD));
        var hut = vanilla.lookupOrThrow(Registries.STRUCTURE).getOrThrow(BuiltinStructures.SWAMP_HUT).value();
        var pilot = preset.deepCopy();
        pilot.remove("auram_pack");
        try (var decoded = IrisChunkGenerator.IRIS_CODEC.parse(ops, preset).result().orElseThrow();
             var selected = decoded.apply(base);
             var legacy = IrisChunkGenerator.IRIS_CODEC.parse(ops, pilot).result().orElseThrow();
             var legacyLive = legacy.apply(base)) {
            var visible = roster.holder(roster.physicalKeys().get(0));
            var empty = new Structures(null);
            var explicit = mobs(visible, MobCategory.MONSTER);
            for (var generator : List.of(decoded, selected, legacy, legacyLive)) {
                require(generator.getMobsAt(visible, empty, MobCategory.MONSTER, POS) == explicit,
                        "changed an unbound or pilot generator");
            }
            // Supply only the bind-time registry mapping. No level, terrain, engine or tickets.
            var field = IrisChunkGenerator.class.getDeclaredField("spawnTables");
            field.setAccessible(true);
            var tables = roster.spawnTables();
            field.set(selected, tables);
            checkRoster(rows, roster, tables, selected, empty);
            require(selected.getMobsAt(visible, new Structures(hut), MobCategory.MONSTER, POS)
                    == hut.spawnOverrides().get(MobCategory.MONSTER).spawns(), "swamp hut override replaced");
            require(tables.initial(plains) == plains, "native initial winner changed");
            var foreign = Holder.direct(visible.value());
            for (var nativeWinner : List.of(plains, foreign)) {
                require(tables.initial(nativeWinner) == nativeWinner, "foreign holder matched a donor");
                require(selected.getMobsAt(nativeWinner, empty, MobCategory.MONSTER, POS)
                        == mobs(nativeWinner, MobCategory.MONSTER), "foreign natural list changed");
            }
            var suppression = WeightedRandomList.<SpawnerData>create();
            require(tables.natural(visible, MobCategory.MONSTER, suppression) == suppression, "empty override lost");
            require(selected.getBiomeSource() == base.getBiomeSource(), "spawn lookup replaced the biome source");
            selected.close();
            require(field.get(selected) == null, "spawn cache retained after close");
            require(selected.getMobsAt(visible, empty, MobCategory.MONSTER, POS) == explicit, "stale spawn lookup");
        }
        checkOverrides();
        checkGeneration();
        System.out.println("PASS native population: 435 holders, 112 explicit, 5882 merged, generation and native guards");
    }

    private static void checkRoster(JsonArray rows, IrisBiomeSource.PackBiomes roster, IrisSpawnTables tables,
                                    IrisChunkGenerator generator, StructureManager empty) {
        int explicitCount = 0, mergedCount = 0, replaced = 0, donorsWithCreatures = 0, customWithCreatures = 0;
        require(rows.size() == 435 && roster.physicalKeys().size() == rows.size(), "wrong 4024 roster");
        for (var element : rows) {
            var row = element.getAsJsonObject();
            String id = row.get("physical_key").getAsString();
            var visible = roster.holder(id);
            var donor = roster.holder(row.get("vanilla_derivative").getAsString());
            require(donor != null && tables.initial(visible) == donor, "wrong initial donor for " + id);
            if (!mobs(donor, MobCategory.CREATURE).isEmpty()) donorsWithCreatures++;
            if (!mobs(visible, MobCategory.CREATURE).isEmpty()) customWithCreatures++;
            for (var category : MobCategory.values()) {
                var inherited = mobs(donor, category);
                var explicit = mobs(visible, category);
                var expected = new ArrayList<SpawnerData>();
                for (var original : inherited.unwrap()) {
                    if (explicit.unwrap().stream().anyMatch(e -> e.type == original.type)) replaced++;
                    else expected.add(original);
                }
                expected.addAll(explicit.unwrap());
                var actual = generator.getMobsAt(visible, empty, category, POS);
                require(actual == generator.getMobsAt(visible, empty, category, POS), "unstable list for " + id);
                require(actual.unwrap().size() == expected.size(), "wrong size for " + id + " " + category);
                for (int i = 0; i < expected.size(); i++) {
                    require(actual.unwrap().get(i) == expected.get(i), "row identity/order changed for " + id);
                }
                explicitCount += explicit.unwrap().size();
                mergedCount += actual.unwrap().size();
            }
        }
        require(explicitCount == 112 && mergedCount == 5882 && replaced == 32,
                "unexpected explicit/merged/replaced: " + explicitCount + "/" + mergedCount + "/" + replaced);
        require(donorsWithCreatures == 289 && customWithCreatures == 25, "wrong initial creature coverage");
    }

    private static WeightedRandomList<SpawnerData> mobs(Holder<Biome> holder, MobCategory category) {
        return holder.value().getMobSettings().getMobs(category);
    }

    private static void checkOverrides() {
        var old = new SpawnerData(EntityType.SKELETON, 1, 1, 2);
        var untouched = new SpawnerData(EntityType.WITCH, 3, 1, 1);
        var first = new SpawnerData(EntityType.SKELETON, 4, 3, 5);
        var second = new SpawnerData(EntityType.SKELETON, 2, 1, 1);
        var donor = WeightedRandomList.create(old, untouched, old);
        var explicit = WeightedRandomList.create(first, second);
        var merged = IrisSpawnTables.combine(donor, explicit);
        require(merged.unwrap().equals(List.of(untouched, first, second)), "did not replace all donor duplicates");
        require(donor.unwrap().equals(List.of(old, untouched, old)) && explicit.unwrap().equals(List.of(first, second)),
                "mutated a source list");
    }

    private static void checkGeneration() {
        var rules = new GameRules();
        require(IrisSpawnTables.initialEnabled(false, rules), "default creature generation blocked");
        require(!IrisSpawnTables.initialEnabled(true, rules), "disabled noise settings ignored");
        rules.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, null);
        require(!IrisSpawnTables.initialEnabled(false, rules), "doMobSpawning ignored");
        for (var chunk : List.of(new ChunkPos(-8, 7), new ChunkPos(21, -19))) {
            long seed = -4937283401923L;
            var expected = new WorldgenRandom(new LegacyRandomSource(0L));
            expected.setDecorationSeed(seed, chunk.x * 16, chunk.z * 16);
            var actual = IrisSpawnTables.decorationRandom(seed, chunk);
            for (int i = 0; i < 8; i++) require(expected.nextLong() == actual.nextLong(), "decoration seed changed");
        }
    }

    /** Drive ChunkGenerator.getMobsAt itself with either no structure or an enclosing vanilla hut piece. */
    private static final class Structures extends StructureManager {
        private final Structure hut;

        private Structures(Structure hut) {
            super(null, null, null);
            this.hut = hut;
        }

        @Override public Map<Structure, LongSet> getAllStructuresAt(BlockPos pos) {
            return hut == null ? Map.of() : Map.of(hut, LongSets.EMPTY_SET);
        }

        @Override public void fillStartsForStructure(Structure structure, LongSet references, Consumer<StructureStart> sink) {
            sink.accept(StructureStart.INVALID_START);
        }

        @Override public boolean structureHasPieceAt(BlockPos pos, StructureStart start) {
            return POS.equals(pos);
        }
    }

    private static JsonObject json(String path) throws IOException {
        try (var input = IrisNativeSpawnSmoke.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Missing resource " + path);
            return JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
