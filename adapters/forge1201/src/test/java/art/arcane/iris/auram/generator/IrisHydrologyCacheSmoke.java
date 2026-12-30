package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.generation.stream.ProvisionalSampling;
import com.mojang.serialization.Lifecycle;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongBinaryOperator;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/** Paired standalone smoke. Supply AuramTerrain's mapped IrisClimate on the Java 17 runtime classpath. */
public final class IrisHydrologyCacheSmoke {
    private IrisHydrologyCacheSmoke() {}

    private record Site(int qx, int qz) {
        int x() { return qx << 2; }
        int z() { return qz << 2; }

        Climate.TargetPoint read(Climate.Sampler climate) {
            return climate.sample(qx, 16, qz);
        }

        int slot() {
            int hash = ChunkPos.hash(x(), z());
            return (hash ^ (hash >>> 16)) & 8191;
        }

        Site eviction() {
            // A multiple of four quarts preserves the climate slot. Also collide in the shared cache.
            for (int offset = 4; offset <= 1 << 18; offset += 4) {
                var other = new Site(qx + offset, qz);
                if (other.slot() == slot()) return other;
            }
            throw new AssertionError("No signed eviction witness for " + this);
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var vanilla = VanillaRegistries.createLookup();
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        // Predeclare the packaged roster. No biome values are sampled by this fixture.
        IrisBiomeSource.PackBiomes.resolve(biomes.createRegistrationLookup());
        var registries = HolderLookup.Provider.create(Stream.of(biomes.asLookup(),
                vanilla.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                vanilla.lookupOrThrow(Registries.NOISE_SETTINGS)));
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var selection = new CompoundTag();
        selection.putString("dimension", "auram");
        selection.putString("auram_pack", "overworld");
        var worker = Executors.newSingleThreadExecutor();
        try (var preset = codec.parse(ops, selection).result().orElseThrow()) {
            var base = new NoiseBasedChunkGenerator(preset.getBiomeSource(), preset.generatorSettings());
            // Quart origins straddling X=0 and the block Z=-17/-16 boundary.
            for (var site : List.of(new Site(-1, -4), new Site(0, -4), new Site(-1, -5), new Site(0, -5))) {
                Climate.TargetPoint planned;
                var saved = codec.encodeStart(ops, preset).result().orElseThrow();
                try (var live = preset.apply(base)) {
                    planned = transition(live, site, worker, false);
                }
                try (var decoded = codec.parse(ops, saved).result().orElseThrow(); var reopened = decoded.apply(base)) {
                    require(transition(reopened, site, worker, true).equals(planned), "worker-first reopen " + site);
                }
                try (var racing = preset.apply(base)) {
                    concurrentPublication(racing, site, worker, planned);
                }
            }
            legacy();
        } finally {
            worker.shutdownNow();
        }
        System.out.println("PASS Iris hydrology shared and climate caches, 68 -> 60, signed seams, race, eviction and reopen");
    }

    private static Climate.TargetPoint transition(IrisChunkGenerator live, Site site, ExecutorService worker,
                                                   boolean workerFirst) throws Exception {
        require(live.irisPackSelected(), "lost pack selection");
        Thread owner = Thread.currentThread();
        var ready = new AtomicBoolean(workerFirst);
        var plannedReads = new AtomicInteger();
        Site eviction = site.eviction();
        var climate = bind(live, (x, z) -> {
            if (x == eviction.x() && z == eviction.z()) return TerrainColumn.pack(79, false);
            require(x == site.x() && z == site.z(), "wrong signed origin " + x + "," + z);
            if (!ready.get()) {
                require(Thread.currentThread() == owner, "unexpected cold worker");
                ProvisionalSampling.mark();
                return TerrainColumn.pack(68, false);
            }
            plannedReads.incrementAndGet();
            return TerrainColumn.pack(60, false);
        });
        if (!workerFirst) {
            require(site.read(climate).depth() == Climate.quantizeCoord(4 / 128f), "cold owner " + site);
            ready.set(true);
        }
        var planned = worker.submit(() -> site.read(climate)).get(10, TimeUnit.SECONDS);
        require(planned.depth() == Climate.quantizeCoord(-4 / 128f)
                && planned.continentalness() == Climate.quantizeCoord(-.36f - .007f * 2), "stale worker " + site);
        require(site.read(climate).equals(planned), "stale owner projection " + site);
        long packed = live.applyAsLong(site.x(), site.z());
        require(TerrainColumn.groundY(packed) == 60 && TerrainColumn.waterY(packed) - 60 == 2
                && !TerrainColumn.channel(packed) && plannedReads.get() == 1, "shared cache miss " + site);

        // Displace just the shared entry. Both thread-local stable projections must still be hits.
        live.applyAsLong(eviction.x(), eviction.z());
        require(site.read(climate).equals(planned)
                && worker.submit(() -> site.read(climate)).get(10, TimeUnit.SECONDS).equals(planned)
                && plannedReads.get() == 1, "stable climate entry lost " + site);
        // Displace both local projections. Exactly one new terrain read is needed across the threads.
        eviction.read(climate);
        worker.submit(() -> eviction.read(climate)).get(10, TimeUnit.SECONDS);
        require(site.read(climate).equals(planned)
                && worker.submit(() -> site.read(climate)).get(10, TimeUnit.SECONDS).equals(planned)
                && plannedReads.get() == 2, "eviction changed planned answer " + site);
        return planned;
    }

    private static void concurrentPublication(IrisChunkGenerator live, Site site, ExecutorService worker,
                                              Climate.TargetPoint planned) throws Exception {
        Thread owner = Thread.currentThread();
        var entered = new CountDownLatch(1);
        var published = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var climate = bind(live, (x, z) -> {
            require(x == site.x() && z == site.z(), "wrong racing origin");
            if (reads.incrementAndGet() == 1) {
                require(Thread.currentThread() == owner, "worker got first read");
                ProvisionalSampling.mark();
                entered.countDown();
                await(published); // Only the controlled test double pauses. No world or generation work.
                return TerrainColumn.pack(68, false);
            }
            return TerrainColumn.pack(60, false);
        });
        var result = worker.submit(() -> {
            await(entered);
            try {
                return site.read(climate);
            } finally {
                published.countDown();
            }
        });
        // Isolate one axis so a second lookup cannot mask the in-flight temporary result.
        double depth = climate.depth().compute(new DensityFunction.SinglePointContext(site.x(), 64, site.z()));
        require(depth == 4 / 128d && result.get(10, TimeUnit.SECONDS).equals(planned), "racing miss " + site);
        require(site.read(climate).equals(planned) && live.applyAsInt(site.x(), site.z()) == 60
                && reads.get() == 2, "late owner displaced stable worker result " + site);
    }

    private static void legacy() throws Exception {
        var calls = new AtomicInteger();
        var climate = adapt((x, z) -> {
            calls.incrementAndGet();
            return TerrainColumn.pack(60, true);
        });
        var first = climate.sample(-1, 16, -4);
        require(first.continentalness() == Climate.quantizeCoord(-.15f)
                && first.equals(climate.sample(-1, 16, -4)) && calls.get() == 1, "legacy v1 cache");
    }

    private static Climate.Sampler bind(IrisChunkGenerator live, IrisTerrain.ColumnCache.Sampler sample) throws Exception {
        var terrain = IrisChunkGenerator.class.getDeclaredField("terrain");
        terrain.setAccessible(true);
        var columns = IrisTerrain.class.getDeclaredField("columns");
        columns.setAccessible(true);
        columns.set(terrain.get(live), new IrisTerrain.ColumnCache(sample));
        return adapt(live);
    }

    private static Climate.Sampler adapt(LongBinaryOperator columns) throws Exception {
        // Keep both projects independently compilable. Exercise the real Terrain implementation at runtime.
        return (Climate.Sampler) Class.forName("art.arcane.auramterrain.IrisClimate")
                .getMethod("adapt", Climate.Sampler.class, LongBinaryOperator.class)
                .invoke(null, Climate.empty(), columns);
    }

    private static void await(CountDownLatch latch) {
        try {
            require(latch.await(10, TimeUnit.SECONDS), "timed out waiting for racing cache read");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
