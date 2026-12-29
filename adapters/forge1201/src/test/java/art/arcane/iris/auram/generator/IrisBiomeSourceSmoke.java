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
        var habitats = IrisBiomeSource.Habitats.resolve(getter);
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
        expected.addAll(List.of(habitats.plains(), habitats.osaka(), habitats.calcite()));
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
        checkCodec(habitats);
        System.out.println("PASS Iris habitat holder order, signed queries, native winners, depth, cache, locate and codec");
    }

    private static HabitatSample sample(String region, String profile, double rank, int y) {
        return new HabitatSample(region, profile, rank, TerrainColumn.pack(y, y < 62));
    }

    private static void check(IrisBiomeSource.Habitats habitats, Holder<Biome> host, String region,
                              String profile, double rank, int y, Holder<Biome> expected) {
        try (var source = new IrisBiomeSource(new FixedBiomeSource(host), habitats,
                (x, z) -> sample(region, profile, rank, y))) {
            var climate = Climate.empty();
            require(source.getNoiseBiome(0, y >> 2, 0, climate) == expected, "rank " + rank + " ground " + y);
            var located = source.findBiomeHorizontal(0, y, 0, 0, b -> b == expected, RandomSource.create(1), climate);
            require(located != null && located.getSecond() == expected, "point and search disagree");
        }
    }

    private static void checkCodec(IrisBiomeSource.Habitats habitats) {
        var registries = VanillaRegistries.createLookup();
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var plains = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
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
