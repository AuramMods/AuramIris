package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine.HabitatSample;
import art.arcane.iris.auram.engine.TerrainColumn;
import com.mojang.serialization.Codec;
import java.util.List;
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
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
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
    public record Habitats(Holder<Biome> plains, Holder<Biome> osaka, Holder<Biome> calcite) {
        public static Habitats resolve(HolderGetter<Biome> biomes) {
            return new Habitats(biomes.getOrThrow(key("temperate_plains")),
                    biomes.getOrThrow(key("osaka_violet_forest")), biomes.getOrThrow(key("calcite_peaks")));
        }

        private static ResourceKey<Biome> key(String path) {
            return ResourceKey.create(Registries.BIOME, Objects.requireNonNull(ResourceLocation.tryBuild("irisworldgen", path)));
        }

        private Holder<Biome> select(Holder<Biome> host, HabitatSample land, int ground) {
            double rank = land.rank();
            if (land.region().equals("tidewater")) {
                boolean downs = land.profile().equals("downs");
                boolean hills = land.profile().equals("foothills");
                if (host.is(Biomes.PLAINS) && ground <= 96
                        && ((downs && rank <= 0.175) || (hills && rank > 0.5 && rank <= 0.675))) {
                    return plains;
                }
                if (host.is(Biomes.FOREST) && ground <= 105
                        && ((downs && rank > 0.20 && rank <= 0.375) || (hills && rank > 0.80))) {
                    return osaka;
                }
            } else if (host.is(Biomes.STONY_PEAKS) && ground >= 86 && land.region().equals("highlands")
                    && land.profile().equals("summits") && rank > 0.5 && rank <= 0.80) {
                return calcite;
            }
            return host;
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
        return Stream.concat(delegate.possibleBiomes().stream(),
                Stream.of(habitats.plains(), habitats.osaka(), habitats.calcite()));
    }

    private static final int MIN_GROUND = 66;
    private static final int BELOW_SURFACE_QUARTS = 2;

    @Override
    public Holder<Biome> getNoiseBiome(int qx, int qy, int qz, Climate.Sampler sampler) {
        Holder<Biome> host = delegate.getNoiseBiome(qx, qy, qz, sampler);
        if (qy < QuartPos.fromBlock(MIN_GROUND) - BELOW_SURFACE_QUARTS
                || !(host.is(Biomes.PLAINS) || host.is(Biomes.FOREST) || host.is(Biomes.STONY_PEAKS))) {
            return host;
        }
        SurfaceCache active = surface;
        if (active == null) return host;
        HabitatSample land = active.get(QuartPos.toBlock(qx), QuartPos.toBlock(qz));
        if (land == null || TerrainColumn.channel(land.column())) return host;
        int ground = TerrainColumn.groundY(land.column());
        int qGround = QuartPos.fromBlock(ground);
        if (ground < MIN_GROUND || qy < qGround - BELOW_SURFACE_QUARTS) return host;

        Holder<Biome> selected = habitats.select(host, land, ground);
        // Keep sky searches over the same host. Never advertise an island above a different ground winner.
        if (selected != host && qy != qGround && delegate.getNoiseBiome(qx, qGround, qz, sampler) != host) {
            return host;
        }
        return selected;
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
