package art.arcane.iris.auram.survey;

import com.google.gson.JsonParser;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Standalone Java 17 test using vanilla registries and noise, without a level or chunk source. */
public final class BiomeSurveySmoke {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BiomeSurvey.register(); // Inert without opt-in, even outside a Forge runtime.
        checkFingerprints();
        var points = new HashSet<ChunkPos>();
        for (int i = 1; i <= 16384; i++) {
            ChunkPos pos = SurveyRun.point(i);
            require(pos.x >= -2048 && pos.x < 2048 && pos.z >= -2048 && pos.z < 2048, "range");
            require(points.add(pos), "duplicate survey point");
        }
        require(SurveyRun.point(2).equals(new ChunkPos(-1024, 682)), "signed sequence");

        long seed = 104729L;
        var lookup = VanillaRegistries.createLookup();
        var sets = lookup.lookupOrThrow(Registries.STRUCTURE_SET);
        var villages = sets.getOrThrow(BuiltinStructureSets.VILLAGES);
        var rings = sets.getOrThrow(BuiltinStructureSets.STRONGHOLDS);
        var source = overworld(lookup, villages.value());
        var sampler = RandomState.create(lookup.asGetterLookup(), NoiseGeneratorSettings.OVERWORLD, seed).sampler();

        var time = new AtomicLong();
        var delayed = new SurveyRun(seed, source, sampler, List.of(), 100, 60, time::get);
        time.set(TimeUnit.SECONDS.toNanos(135));
        require(!delayed.tick() && delayed.columns == 32, "startup consumed the survey timeout");
        time.addAndGet(TimeUnit.SECONDS.toNanos(60));
        require(delayed.tick() && delayed.columns == 32, "first tick must start a single deadline");
        require(delayed.result("timeout").get("elapsedMillis").getAsLong() == 60_000, "startup counted as sampling");

        var stopped = new SurveyRun(seed, source, sampler, List.of(), 100, 60, time::get);
        time.addAndGet(TimeUnit.SECONDS.toNanos(135));
        var early = stopped.result("stopping");
        require(early.get("elapsedMillis").getAsLong() == 0, "no sampling ticks");
        require(early.getAsJsonObject("assignments").getAsJsonArray("rows").isEmpty(), "rows before first tick");

        time.set(0);
        var partial = new SurveyRun(seed, source, sampler, List.of(rings), 20000, 0, time::get);
        require(partial.limit == 16384 && !partial.tick() && partial.columns == 32, "tick cap");
        time.set(1_000_000_000L);
        require(partial.tick() && partial.columns == 32, "timeout");
        var timeout = partial.result("timeout");
        require(timeout.get("randomSpreadAttempts").getAsInt() == 0, "ring placement");
        var prefix = timeout.getAsJsonObject("assignments");
        require(prefix.getAsJsonArray("rows").size() == 32 && prefix.get("all").equals(prefix.get("lattice")),
                "timed out prefix");
        var capped = new SurveyRun(seed, source, sampler, List.of(), 100, Integer.MAX_VALUE, time::get);
        require(capped.report.get("timeoutSeconds").getAsInt() == 1200 && !capped.tick(), "timeout cap");
        time.addAndGet(TimeUnit.SECONDS.toNanos(1199));
        require(!capped.tick() && capped.columns == 64, "long survey timed out early");
        time.addAndGet(TimeUnit.SECONDS.toNanos(1));
        require(capped.tick() && capped.columns == 64, "long survey exceeded deadline");

        var soft = new SurveyRun(seed, source, sampler, List.of(), 100, 999, () -> time.getAndAdd(500_000));
        require(!soft.tick() && soft.columns == 3 && soft.report.get("timeoutSeconds").getAsInt() == 999, "time slice");
        var single = new SurveyRun(seed, source, sampler, List.of(), -1, 60, time::get);
        require(single.tick() && single.columns == 1, "lower bound");

        var full = new SurveyRun(seed, source, sampler, List.of(rings, villages), 513, 60, time::get);
        for (int i = 0; i < 16; i++) require(!full.tick(), "premature completion");
        require(full.tick() && full.columns == 513, "final partial tick");
        var report = full.result("complete");
        require(report.get("randomSpreadAttempts").getAsInt() == 64, "placement budget");
        var observed = new HashSet<String>();
        for (int y : new int[] {64, -32}) {
            var rows = report.getAsJsonObject("atY" + y);
            observed.addAll(rows.keySet());
            String first = source.getNoiseBiome(2, y / 4, -2730, sampler).unwrapKey().orElseThrow().location().toString();
            require(rows.getAsJsonObject(first).get("chunkX").getAsInt() == 0
                    && rows.getAsJsonObject(first).get("chunkZ").getAsInt() == -683, "first example");
            int sum = 0;
            for (var entry : rows.entrySet()) {
                var row = entry.getValue().getAsJsonObject();
                sum += row.get("count").getAsInt();
                int x = row.get("chunkX").getAsInt() * 4 + 2;
                int z = row.get("chunkZ").getAsInt() * 4 + 2;
                var actual = source.getNoiseBiome(x, y / 4, z, sampler).unwrapKey().orElseThrow();
                require(actual.location().toString().equals(entry.getKey()), "wrong example");
            }
            require(sum == 513 && rows.size() > 1, "counts");
        }
        require(observed.size() == report.get("sampledBiomeCount").getAsInt(), "distinct samples");
        require(source.possibleBiomes().size() == report.get("possibleBiomeCount").getAsInt(), "possible count");
        var hint = report.getAsJsonObject("randomSpreadCandidates").getAsJsonObject("minecraft:villages");
        require(hint != null, "expected eligible village candidate");
        var pos = new ChunkPos(hint.get("chunkX").getAsInt(), hint.get("chunkZ").getAsInt());
        var spread = (RandomSpreadStructurePlacement) villages.value().placement();
        require(pos.equals(spread.getPotentialStructureChunk(seed, pos.x, pos.z)), "random spread");
        var trace = report.getAsJsonObject("assignments");
        var palette = trace.getAsJsonArray("palette");
        var rows = trace.getAsJsonArray("rows");
        require(rows.size() == 513 && palette.size() == observed.size(), "assignment count");
        int attempts = 0;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i).getAsJsonArray();
            ChunkPos expected;
            if (i % 8 == 7) {
                require(row.size() == 5 && row.get(4).getAsInt() == 0, "village set index");
                var anchor = SurveyRun.point(++attempts);
                expected = spread.getPotentialStructureChunk(seed, anchor.x >> 3, anchor.z >> 3);
            } else {
                require(row.size() == 4, "lattice row");
                expected = SurveyRun.point(i - attempts + 1);
            }
            require(row.get(0).getAsInt() == expected.x && row.get(1).getAsInt() == expected.z, "traversal");
            for (int j = 2; j <= 3; j++) {
                var actual = source.getNoiseBiome(expected.x * 4 + 2, j == 2 ? 16 : -8, expected.z * 4 + 2, sampler);
                String decoded = palette.get(row.get(j).getAsInt()).getAsString();
                require(decoded.equals(actual.unwrapKey().orElseThrow().location().toString()), "decoded biome");
            }
        }
        require(trace.getAsJsonObject("randomSpread").get("columns").getAsInt() == attempts, "spread count");
        var plain = new SurveyRun(seed, source, sampler, List.of(), 513 - attempts, 60, time::get);
        var same = new SurveyRun(seed, source, sampler, List.of(villages, rings), 513, 60, time::get);
        for (int i = 0; i < 17; i++) {
            plain.tick();
            same.tick();
        }
        require(trace.get("lattice").equals(plain.result("complete").getAsJsonObject("assignments").get("all")),
                "independent lattice");
        require(trace.equals(same.result("complete").get("assignments")), "repeat traversal");
        System.out.println("PASS ordered assignments " + trace.get("all"));

        var biome = source.getNoiseBiome(pos.x * 4 + 2, 16, pos.z * 4 + 2, sampler);
        require(villages.value().structures().stream().anyMatch(entry -> entry.structure().value().biomes().contains(biome)
                && entry.structure().is(ResourceLocation.tryParse(hint.get("eligibleMember").getAsString()))), "eligibility");

        var longer = new SurveyRun(seed, source, sampler, List.of(villages), 2080, 60, time::get);
        for (int i = 0; i < 65; i++) longer.tick();
        var repeat = longer.result("complete");
        require(repeat.get("randomSpreadAttempts").getAsInt() == 256, "placement cap");
        require(repeat.get("randomSpreadCandidates").equals(report.get("randomSpreadCandidates")), "repeatability");

        var dir = Files.createTempDirectory("survey-test-");
        var file = dir.resolve("report.json");
        try {
            BiomeSurvey.write(file, timeout);
            BiomeSurvey.write(file, report);
            require(JsonParser.parseString(Files.readString(file)).equals(report), "report replacement");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS points=" + points.size() + " sampled=" + observed.size() + " possible="
                + source.possibleBiomes().size() + " village candidate=" + hint);
    }

    private static void checkFingerprints() {
        // Same counts and first examples, but swap the final two surface assignments.
        var original = new SurveyAssignments();
        var swapped = new SurveyAssignments();
        var reversed = new SurveyAssignments();
        for (var trace : List.of(original, swapped, reversed)) {
            trace.add(-1024, 682, "a:one", "c:deep", -1);
            trace.add(1536, 227, "b:two", "c:deep", -1);
        }
        original.add(-4, -9, "a:one", "c:deep", 0);
        original.add(5, 10, "b:two", "c:deep", 0);
        swapped.add(-4, -9, "b:two", "c:deep", 0);
        swapped.add(5, 10, "a:one", "c:deep", 0);
        reversed.add(5, 10, "b:two", "c:deep", 0);
        reversed.add(-4, -9, "a:one", "c:deep", 0);
        var first = original.finish();
        var second = swapped.finish();
        var third = reversed.finish();
        var all = first.getAsJsonObject("all");
        require(all.get("atY64Sha256").getAsString().equals(
                "e9da1d142eb943d4a058197eed84db998c9061a80d219092185095cbfb54c64a"), "surface encoding");
        require(all.get("atY-32Sha256").getAsString().equals(
                "fcc82f06e04c3151c35731877605137d6af811c8ec7c11534f857f4d22ec35f2"), "deep encoding");
        require(!all.get("atY64Sha256").equals(second.getAsJsonObject("all").get("atY64Sha256")), "swapped IDs");
        require(all.get("atY-32Sha256").equals(second.getAsJsonObject("all").get("atY-32Sha256")), "height isolation");
        require(first.get("lattice").equals(second.get("lattice"))
                && !first.get("randomSpread").equals(second.get("randomSpread")), "spread isolation");
        require(!all.get("atY-32Sha256").equals(third.getAsJsonObject("all").get("atY-32Sha256")), "ordered coordinates");
    }

    // RegistrySetBuilder leaves tags empty. The smoke classpath puts the mod ahead of
    // vanilla and includes two copies of vanilla data. Apply direct village IDs low to high.
    private static List<Holder<Biome>> villageMembers(MappedRegistry<Biome> registry, TagKey<Biome> tag) throws Exception {
        var loader = BiomeSurveySmoke.class.getClassLoader();
        var path = "data/minecraft/tags/worldgen/biome/" + tag.location().getPath() + ".json";
        var resources = Collections.list(loader.getResources(path));
        Collections.reverse(resources);
        var members = new LinkedHashSet<Holder<Biome>>();
        for (var resource : resources) {
            try (var reader = new InputStreamReader(resource.openStream(), StandardCharsets.UTF_8)) {
                var file = JsonParser.parseReader(reader).getAsJsonObject();
                if (file.has("replace") && file.get("replace").getAsBoolean()) members.clear();
                for (var value : file.getAsJsonArray("values")) {
                    var id = ResourceLocation.tryParse(value.getAsString());
                    require(id != null, "invalid biome in " + resource + ": " + value);
                    if (id.getNamespace().equals("irisworldgen")) {
                        // VanillaRegistries has no datapack biomes. Still verify the referenced file exists.
                        require(loader.getResource("data/irisworldgen/worldgen/biome/" + id.getPath() + ".json") != null,
                                "missing Iris biome " + id);
                    } else {
                        members.add(registry.getHolderOrThrow(ResourceKey.create(Registries.BIOME, id)));
                    }
                }
            }
        }
        require(!members.isEmpty(), "missing vanilla village biomes for " + tag);
        if (tag.equals(BiomeTags.HAS_VILLAGE_PLAINS)) {
            require(members.contains(registry.getHolderOrThrow(Biomes.PLAINS))
                    && members.contains(registry.getHolderOrThrow(Biomes.MEADOW)), "incomplete village_plains tag");
        }
        return List.copyOf(members);
    }

    private static MultiNoiseBiomeSource overworld(HolderLookup.Provider lookup, StructureSet villages) throws Exception {
        var registry = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        lookup.lookupOrThrow(Registries.BIOME).listElements().forEach(biome ->
                registry.register(biome.key(), biome.value(), Lifecycle.stable()));
        registry.freeze();
        var tags = new HashMap<TagKey<Biome>, List<Holder<Biome>>>();
        for (var entry : villages.structures()) {
            var tag = entry.structure().value().biomes().unwrapKey().orElseThrow();
            tags.put(tag, villageMembers(registry, tag));
        }
        registry.bindTags(tags);
        return MultiNoiseBiomeSource.createFromList(new MultiNoiseBiomeSourceParameterList(
                MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD, registry.asLookup()).parameters());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
