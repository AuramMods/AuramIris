package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine.HabitatSample;
import art.arcane.iris.auram.engine.TerrainColumn;
import com.mojang.serialization.Codec;
import com.mojang.serialization.Lifecycle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;

/** Standalone after bootstrap. Unbound registry references must suffice for source construction. */
public final class IrisBiomeSourceSmoke {
    private IrisBiomeSourceSmoke() {}

    public static void run() {
        var getter = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable()).createRegistrationLookup();
        var original = IrisBiomeSource.Habitats.resolve(getter, 1);
        var habitats = IrisBiomeSource.Habitats.resolve(getter);
        require(original.version() == 1 && habitats.version() == 2, "wrong habitat versions");
        var roster = List.of("temperate_plains", "osaka_violet_forest", "calcite_peaks", "umbrella_savanna",
                "skyreach_pines", "cambian_drift", "tropical_plains", "mesa_hoodoos", "autumn_tundra");
        require(habitats.ordered().size() == roster.size()
                && original.ordered().equals(habitats.ordered().subList(0, 3)), "changed habitat roster");
        for (int i = 0; i < roster.size(); i++) {
            var holder = habitats.ordered().get(i);
            require(!holder.isBound() && holder.is(ResourceLocation.tryBuild("irisworldgen", roster.get(i))),
                    "wrong or prematurely resolved holder " + roster.get(i));
        }
        var plains = getter.getOrThrow(Biomes.PLAINS);
        var forest = getter.getOrThrow(Biomes.FOREST);
        var peaks = getter.getOrThrow(Biomes.STONY_PEAKS);
        var modded = getter.getOrThrow(ResourceKey.create(Registries.BIOME, ResourceLocation.tryParse("example:plains")));
        var river = getter.getOrThrow(Biomes.RIVER);
        var cave = getter.getOrThrow(Biomes.DRIPSTONE_CAVES);
        var climate = Climate.empty();
        var nativeSource = new Provider(List.of(modded, forest, peaks, plains, river, cave));
        var samples = new AtomicInteger();
        var source = new IrisBiomeSource(nativeSource, habitats, (x, z) -> {
            require(x == -4 && z == 8, "changed signed quart origins");
            if (samples.incrementAndGet() == 1) return null;
            return sample("tidewater", "downs", 0.175, 81);
        });
        var expected = new ArrayList<>(nativeSource.possibleBiomes());
        expected.addAll(habitats.ordered());
        require(source.delegate() == nativeSource && List.copyOf(source.possibleBiomes()).equals(expected),
                "lost or reordered possible holders");
        require(!habitats.plains().isBound() && samples.get() == 0, "premature resolution");
        require(habitats.plains().is(ResourceLocation.tryParse("irisworldgen:temperate_plains"))
                && habitats.osaka().is(ResourceLocation.tryParse("irisworldgen:osaka_violet_forest"))
                && habitats.calcite().is(ResourceLocation.tryParse("irisworldgen:calcite_peaks")), "wrong keys");

        nativeSource.sampler = climate;
        for (var other : List.of(modded, river, cave)) {
            nativeSource.winner = other;
            require(source.getNoiseBiome(-1, 20, 2, climate) == other, "overrode a foreign winner");
        }
        nativeSource.winner = plains;
        nativeSource.ground = plains;
        require(source.getNoiseBiome(-1, 13, 2, climate) == plains && samples.get() == 0, "sampled a deep column");
        require(source.getNoiseBiome(-1, 20, 2, climate) == plains, "unbound terrain was active");
        nativeSource.calls.clear();
        require(source.getNoiseBiome(-1, 20, 2, climate) == habitats.plains()
                && nativeSource.calls.equals(List.of(20)), "unbound miss cached or double ground query");
        require(source.getNoiseBiome(-1, 17, 2, climate) == plains, "deep repaint");
        require(source.getNoiseBiome(-1, 18, 2, climate) == habitats.plains(), "surface thickness");
        nativeSource.ground = modded;
        nativeSource.calls.clear();
        require(source.getNoiseBiome(-1, 50, 2, climate) == plains && nativeSource.calls.equals(List.of(50, 20)),
                "sky-only destination");
        nativeSource.ground = forest;
        require(source.getNoiseBiome(-1, 18, 2, climate) == plains, "repainted above a different native host");
        nativeSource.sampler = Climate.empty();
        nativeSource.ground = plains;
        require(source.getNoiseBiome(-1, 50, 2, nativeSource.sampler) == habitats.plains(), "cached delegate result");
        nativeSource.winner = cave;
        require(source.getNoiseBiome(-1, 19, 2, nativeSource.sampler) == cave, "cached a winner across Y");
        require(samples.get() == 2, "repeated terrain sample");
        var debug = new ArrayList<String>();
        source.addDebugInfo(debug, BlockPos.ZERO, nativeSource.sampler);
        require(debug.equals(List.of("provider")), "lost native debug");
        source.close();
        nativeSource.sampler = climate;
        nativeSource.winner = plains;
        require(source.getNoiseBiome(-1, 20, 2, climate) == plains && samples.get() == 2, "used closed cache");

        for (var version : List.of(original, habitats)) {
            checkOriginal(version, plains, forest, peaks);
            checkCodec(version);
        }
        checkBands(getter, original, habitats, Biomes.SAVANNA, "umbrella_savanna", 66, 104,
                new Band("tidewater", "downs", 0.00, 0.20), new Band("highlands", "foothills", 0.20, 0.50));
        checkBands(getter, original, habitats, Biomes.GROVE, "skyreach_pines", 76, 144,
                new Band("tidewater", "downs", 0.20, 0.50), new Band("tidewater", "foothills", 0.55, 0.95));
        checkBands(getter, original, habitats, Biomes.DARK_FOREST, "cambian_drift", 66, 93,
                new Band("tidewater", "downs", 0.15, 0.30), new Band("tidewater", "foothills", 0.80, 1.00));
        checkBands(getter, original, habitats, Biomes.JUNGLE, "tropical_plains", 66, 104,
                new Band("tidewater", "downs", 0.00, 0.25), new Band("tidewater", "downs", 0.40, 0.50));
        checkBands(getter, original, habitats, Biomes.BADLANDS, "mesa_hoodoos", 72, 220,
                new Band("tidewater", "foothills", 0.50, 0.80), new Band("highlands", "foothills", 0.00, 0.30));
        checkBands(getter, original, habitats, Biomes.TAIGA, "autumn_tundra", 68, 128,
                new Band("tidewater", "downs", 0.05, 0.35), new Band("highlands", "summits", 0.50, 0.80));
        System.out.println("PASS Iris v1/v2 holder order, rank boundaries, native winners, depth, cache, locate and codec");
    }

    private static void checkOriginal(IrisBiomeSource.Habitats habitats, Holder<Biome> plains,
                                      Holder<Biome> forest, Holder<Biome> peaks) {
        check(habitats, plains, "tidewater", "foothills", 0.675, 96, habitats.plains());
        check(habitats, plains, "tidewater", "foothills", 0.50, 88, plains);
        check(habitats, plains, "tidewater", "downs", 0.10, 97, plains);
        check(habitats, plains, "tidewater", "downs", 0.10, 65, plains);
        check(habitats, plains, "tidewater", "downs", 0.10, 59, plains);
        check(habitats, plains, "tidewater", "strand", 0.10, 68, plains);
        check(habitats, forest, "tidewater", "downs", 0.375, 66, habitats.osaka());
        check(habitats, forest, "tidewater", "downs", 0.20, 78, forest);
        check(habitats, forest, "tidewater", "foothills", 0.80, 79, forest);
        check(habitats, forest, "tidewater", "foothills", 0.84, 105, habitats.osaka());
        check(habitats, peaks, "highlands", "summits", 0.80, 86, habitats.calcite());
        check(habitats, peaks, "highlands", "summits", 0.50, 160, peaks);
        check(habitats, peaks, "highlands", "summits", 0.68, 85, peaks);
        check(habitats, peaks, "tidewater", "summits", 0.68, 160, peaks);
        check(habitats, plains, "tidewater", "downs", Math.nextUp(0.175), 81, plains);
        check(habitats, forest, "tidewater", "downs", Math.nextUp(0.375), 78, forest);
        check(habitats, peaks, "highlands", "summits", Math.nextUp(0.80), 160, peaks);
    }

    // Independent calibration fixtures. These limits deliberately do not come from Habitat.matches.
    private record Band(String region, String profile, double low, double high) {}

    private static void checkBands(HolderGetter<Biome> getter, IrisBiomeSource.Habitats original,
                                   IrisBiomeSource.Habitats current, ResourceKey<Biome> key, String path,
                                   int min, int max, Band... bands) {
        var host = getter.getOrThrow(key);
        var target = getter.getOrThrow(ResourceKey.create(Registries.BIOME,
                ResourceLocation.tryBuild("irisworldgen", path)));
        var foreign = getter.getOrThrow(ResourceKey.create(Registries.BIOME,
                ResourceLocation.tryBuild("example", key.location().getPath())));
        checkPassthrough(original, host);
        checkPassthrough(current, foreign);
        for (var band : bands) {
            String region = band.region();
            String profile = band.profile();
            double low = band.low();
            double high = band.high();
            check(current, host, region, profile, low, min, host);
            check(current, host, region, profile, Math.nextUp(low), min, target);
            check(current, host, region, profile, high, max, target);
            check(current, host, region, profile, Math.nextUp(high), max, host);
            check(current, host, region, profile, high, min - 1, host);
            check(current, host, region, profile, high, max + 1, host);
            check(current, host, "other", profile, high, min, host);
            check(current, host, region, "strand", high, min, host);
        }
    }

    private static void checkPassthrough(IrisBiomeSource.Habitats habitats, Holder<Biome> winner) {
        try (var source = new IrisBiomeSource(new FixedBiomeSource(winner), habitats, (x, z) -> {
            throw new AssertionError("sampled unsupported host " + winner.unwrapKey());
        })) {
            require(source.getNoiseBiome(-1, 20, 2, Climate.empty()) == winner, "replaced unsupported host");
        }
    }

    private static HabitatSample sample(String region, String profile, double rank, int y) {
        return new HabitatSample(region, profile, rank, TerrainColumn.pack(y, y < 62));
    }

    private static void check(IrisBiomeSource.Habitats habitats, Holder<Biome> host, String region,
                              String profile, double rank, int y, Holder<Biome> expected) {
        try (var source = new IrisBiomeSource(new FixedBiomeSource(host), habitats,
                (x, z) -> sample(region, profile, rank, y))) {
            var climate = Climate.empty();
            require(source.getNoiseBiome(0, y >> 2, 0, climate) == expected,
                    host.unwrapKey() + " " + region + "/" + profile + " rank " + rank + " ground " + y);
            var located = source.findBiomeHorizontal(0, y, 0, 0, b -> b == expected, RandomSource.create(1), climate);
            require(located != null && located.getSecond() == expected, "point and search disagree");
        }
    }

    private static void checkCodec(IrisBiomeSource.Habitats habitats) {
        var registries = VanillaRegistries.createLookup();
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var plains = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        checkPassthrough(habitats, Holder.direct(plains.value()));
        try (var source = new IrisBiomeSource(new FixedBiomeSource(plains), habitats, (x, z) -> null)) {
            var saved = source.codec().encodeStart(ops, source).result().orElseThrow();
            var decoded = source.codec().parse(ops, saved).result().orElseThrow();
            require(decoded instanceof FixedBiomeSource && decoded.getNoiseBiome(0, 0, 0, Climate.empty()) == plains,
                    "runtime view leaked into source round trip");
        }
    }

    private static final class Provider extends BiomeSource {
        private final List<Holder<Biome>> possible;
        private final List<Integer> calls = new ArrayList<>();
        private Climate.Sampler sampler;
        private Holder<Biome> winner;
        private Holder<Biome> ground;

        Provider(List<Holder<Biome>> possible) {
            this.possible = possible;
        }

        @Override
        protected Codec<? extends BiomeSource> codec() {
            throw new AssertionError("Unexpected provider serialization");
        }

        @Override
        protected Stream<Holder<Biome>> collectPossibleBiomes() {
            return possible.stream();
        }

        @Override
        public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
            require(x == -1 && z == 2 && climate == sampler, "altered query or sampler");
            calls.add(y);
            return y == 20 && ground != null ? ground : winner;
        }

        @Override
        public void addDebugInfo(List<String> lines, BlockPos pos, Climate.Sampler climate) {
            lines.add("provider");
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
