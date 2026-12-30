package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine.HabitatSample;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.auram.objects.Habitat;
import com.mojang.serialization.Codec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;

/** Runtime view of the completed Overworld provider for fresh Iris worlds. */
public final class IrisBiomeSource extends BiomeSource implements AutoCloseable {
    // The generator persists its own opt-in. Direct BiomeSource round trips recover the native source.
    private static final Codec<BiomeSource> RUNTIME_CODEC = BiomeSource.CODEC.fieldOf("delegate")
            .xmap(Function.identity(), source -> source instanceof IrisBiomeSource iris ? iris.delegate : source)
            .codec();

    public static void register(IEventBus bus) {
        DeferredRegister<Codec<? extends BiomeSource>> sources =
                DeferredRegister.create(Registries.BIOME_SOURCE, "irisworldgen");
        sources.register("habitats", () -> RUNTIME_CODEC);
        sources.register(bus);
    }

    /** Resolve references during registry decode, leaving biome values untouched until freeze. */
    public static final class Habitats {
        static final int LATEST_VERSION = 2;

        private record Bound(Habitat definition, Holder<Biome> target) {}

        private final int version;
        private final List<Holder<Biome>> ordered;
        private final Map<ResourceKey<Biome>, Bound> byHost;

        private Habitats(HolderGetter<Biome> biomes, int version) {
            if (version < 1 || version > LATEST_VERSION) {
                throw new IllegalArgumentException("Unsupported Iris habitat version: " + version);
            }
            this.version = version;
            var routes = new LinkedHashMap<ResourceKey<Biome>, Bound>();
            for (Habitat definition : Habitat.values()) {
                if (definition.sinceVersion() > version) continue;
                var bound = new Bound(definition, biomes.getOrThrow(definition.biome()));
                if (routes.putIfAbsent(definition.host(), bound) != null) {
                    throw new IllegalStateException("Duplicate habitat host: " + definition.host());
                }
            }
            ordered = routes.values().stream().map(Bound::target).toList();
            byHost = Map.copyOf(routes);
        }

        public static Habitats resolve(HolderGetter<Biome> biomes) {
            return resolve(biomes, LATEST_VERSION);
        }

        public static Habitats resolve(HolderGetter<Biome> biomes, int version) {
            return new Habitats(biomes, version);
        }

        public int version() { return version; }
        public List<Holder<Biome>> ordered() { return ordered; }

        public Holder<Biome> holder(Habitat definition) {
            Bound bound = byHost.get(definition.host());
            if (bound == null || bound.definition() != definition) {
                throw new IllegalArgumentException("Habitat unavailable in version " + version + ": " + definition);
            }
            return bound.target();
        }

        public Holder<Biome> plains() { return holder(Habitat.TEMPERATE_PLAINS); }
        public Holder<Biome> osaka() { return holder(Habitat.OSAKA_VIOLET_FOREST); }
        public Holder<Biome> calcite() { return holder(Habitat.CALCITE_PEAKS); }

        private Bound route(Holder<Biome> winner) {
            ResourceKey<Biome> key = winner.unwrapKey().orElse(null);
            return key == null ? null : byHost.get(key);
        }
    }

    @FunctionalInterface
    public interface SurfaceSampler {
        /** Signed block origins. An unbound generator returns null. */
        HabitatSample sample(int x, int z);
    }

    private final BiomeSource delegate;
    private final Habitats habitats;
    private volatile SurfaceCache surface;

    public IrisBiomeSource(BiomeSource delegate, Habitats habitats, SurfaceSampler sampler) {
        this.delegate = Objects.requireNonNull(delegate);
        this.habitats = Objects.requireNonNull(habitats);
        this.surface = new SurfaceCache(Objects.requireNonNull(sampler));
    }

    public BiomeSource delegate() {
        return delegate;
    }

    @Override
    protected Codec<BiomeSource> codec() {
        return RUNTIME_CODEC;
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        return Stream.concat(delegate.possibleBiomes().stream(), habitats.ordered().stream());
    }

    private static final int MIN_GROUND = 66;
    private static final int BELOW_SURFACE_QUARTS = 2;

    @Override
    public Holder<Biome> getNoiseBiome(int qx, int qy, int qz, Climate.Sampler sampler) {
        Holder<Biome> host = delegate.getNoiseBiome(qx, qy, qz, sampler);
        if (qy < QuartPos.fromBlock(MIN_GROUND) - BELOW_SURFACE_QUARTS) return host;
        SurfaceCache active = surface;
        if (active == null) return host;
        var route = habitats.route(host);
        if (route == null) return host;
        HabitatSample land = active.get(QuartPos.toBlock(qx), QuartPos.toBlock(qz));
        if (land == null || TerrainColumn.channel(land.column())) return host;
        int ground = TerrainColumn.groundY(land.column());
        int qGround = QuartPos.fromBlock(ground);
        if (ground < MIN_GROUND || qy < qGround - BELOW_SURFACE_QUARTS) return host;

        if (!route.definition().matches(land, ground)) return host;
        // Keep sky searches over the same host. Never advertise an island above a different ground winner.
        if (qy != qGround && delegate.getNoiseBiome(qx, qGround, qz, sampler) != host) {
            return host;
        }
        return route.target();
    }

    @Override
    public void addDebugInfo(List<String> lines, BlockPos pos, Climate.Sampler sampler) {
        delegate.addDebugInfo(lines, pos, sampler);
    }

    @Override
    public void close() {
        surface = null;
    }

    // Cache only immutable terrain. Dropping the instance detaches both the callback and racing writes.
    private static final class SurfaceCache {
        private record Entry(int x, int z, HabitatSample sample) {}

        private final SurfaceSampler sampler;
        private final AtomicReferenceArray<Entry> entries = new AtomicReferenceArray<>(8192);

        SurfaceCache(SurfaceSampler sampler) {
            this.sampler = sampler;
        }

        HabitatSample get(int x, int z) {
            int hash = ChunkPos.hash(x, z);
            int slot = (hash ^ (hash >>> 16)) & (entries.length() - 1);
            Entry entry = entries.get(slot);
            if (entry != null && entry.x == x && entry.z == z) return entry.sample;
            HabitatSample sample = sampler.sample(x, z);
            if (sample != null) entries.set(slot, new Entry(x, z, sample));
            return sample;
        }
    }
}
