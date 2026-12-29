package art.arcane.iris.auram.survey;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/** Record actual vanilla queries and check both passes without a level, chunk source or Forge runtime. */
public final class SurveyProfileSmoke {
    private static final int[] GROUND = {-61, -1, 0, 51, 62, 63, 64, 67, 128, 1023};
    private static final long SEED = 104729;

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkOptIn();
        var lookup = VanillaRegistries.createLookup();
        var preset = lookup.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD);
        var villages = lookup.lookupOrThrow(Registries.STRUCTURE_SET).getOrThrow(BuiltinStructureSets.VILLAGES);
        var source = new RecordingSource(MultiNoiseBiomeSource.createFromPreset(preset));
        var sampler = RandomState.create(lookup.asGetterLookup(), NoiseGeneratorSettings.OVERWORLD, SEED).sampler();
        var grounds = new ArrayList<Column>();
        var profile = new SurveyProfile((x, z) -> {
            grounds.add(new Column(x, z));
            return groundY(x, z);
        }, 63);
        var run = new SurveyRun(SEED, source, sampler, List.of(villages), 4096, 900, () -> 0L, profile);
        for (int i = 0; i < 128; i++) require(!run.tick(), "profile skipped");
        require(run.columns == 4096 && source.calls.size() == 8192 && grounds.isEmpty(), "paired pass changed");
        for (int i = 0; i < 127; i++) require(!run.tick(), "profile tick cap");
        require(run.tick() && run.complete(), "profile completion");
        var report = run.result("complete");
        var pairs = report.getAsJsonObject("assignments").getAsJsonArray("rows");
        var trace = report.getAsJsonObject("profile");
        var palette = trace.getAsJsonArray("palette");
        var rows = trace.getAsJsonArray("rows");
        require(trace.get("seaLevelY").getAsInt() == 63
                && trace.get("caveY").toString().equals("[16,0,-16,-48,-60]"), "height metadata");
        require(rows.size() == pairs.size() && grounds.size() == rows.size()
                && source.calls.size() == rows.size() * 9, "visit counts");
        for (int i = 0; i < rows.size(); i++) {
            var pair = pairs.get(i).getAsJsonArray();
            int x = pair.get(0).getAsInt() * 16 + 8;
            int z = pair.get(1).getAsInt() * 16 + 8;
            var row = rows.get(i).getAsJsonArray();
            require(grounds.get(i).equals(new Column(x, z)), "ground input");
            require(row.size() == 10 && row.get(0).getAsInt() == x && row.get(1).getAsInt() == z
                    && row.get(2).getAsInt() == groundY(x, z), "signed profile coordinates");
            int[] heights = {64, -32, groundY(x, z), 63, 16, 0, -16, -48, -60};
            for (int j = 0; j < heights.length; j++) {
                int index = j < 2 ? i * 2 + j : rows.size() * 2 + i * 7 + j - 2;
                var call = source.calls.get(index);
                require(call.x == x / 4 && call.z == z / 4 && call.y == Math.floorDiv(heights[j], 4),
                        "quart order at visit " + i);
                if (j >= 2) require(palette.get(row.get(j + 1).getAsInt()).getAsString().equals(call.id), "profile ID");
            }
        }
        require(run.result("complete").get("profile").equals(trace), "repeat result");
        checkLimits(source, sampler);
        System.out.println("PASS profile visits=" + rows.size() + " palette=" + palette.size());
    }

    private static void checkOptIn() {
        String key = "auramiris.survey.profile";
        String previous = System.clearProperty(key);
        try {
            require(!BiomeSurvey.profileEnabled("irisworldgen:iris"), "default opt-in");
            System.setProperty(key, "true");
            require(BiomeSurvey.profileEnabled("irisworldgen:iris")
                    && !BiomeSurvey.profileEnabled("minecraft:noise"), "Iris only");
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    private static void checkLimits(RecordingSource source, Climate.Sampler sampler) {
        var now = new AtomicLong();
        var profile = new SurveyProfile(SurveyProfileSmoke::groundY, 63);
        var run = new SurveyRun(SEED, source, sampler, List.of(), 30, 1, now::get, profile);
        require(!run.tick() && run.columns == 30 && profile.size() == 2, "shared tick cap");
        now.set(1_000_000_000L);
        require(run.tick() && !run.complete() && profile.size() == 2, "shared timeout");
        var partial = run.result("timeout");
        require(partial.getAsJsonObject("profile").getAsJsonArray("rows").size() == 2
                && partial.get("sampledColumns").getAsInt() == 30, "profile prefix");
        var soft = new SurveyRun(SEED, source, sampler, List.of(), 2, 1, () -> now.getAndAdd(500_000),
                new SurveyProfile(SurveyProfileSmoke::groundY, 63));
        require(!soft.tick() && soft.columns == 2 && soft.tick() && soft.complete(), "shared time slice");
    }

    private static int groundY(int x, int z) {
        return GROUND[Math.floorMod(31 * (x >> 4) + (z >> 4), GROUND.length)];
    }

    private record Column(int x, int z) {}
    private record Call(int x, int y, int z, String id) {}

    private static final class RecordingSource extends BiomeSource {
        private final BiomeSource delegate;
        private final List<Call> calls = new ArrayList<>();

        RecordingSource(BiomeSource delegate) {
            this.delegate = delegate;
        }

        @Override
        protected Codec<? extends BiomeSource> codec() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected Stream<Holder<Biome>> collectPossibleBiomes() {
            return delegate.possibleBiomes().stream();
        }

        @Override
        public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler sampler) {
            var holder = delegate.getNoiseBiome(x, y, z, sampler);
            calls.add(new Call(x, y, z, holder.unwrapKey().orElseThrow().location().toString()));
            return holder;
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
