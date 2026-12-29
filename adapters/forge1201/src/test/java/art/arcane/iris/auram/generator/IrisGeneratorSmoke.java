package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.TerrainColumn;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

/** Standalone smoke with Forge's non-final NoiseBasedChunkGenerator and official-name vanilla registries. */
public final class IrisGeneratorSmoke {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createLookup();
        var ops = RegistryOps.create(NbtOps.INSTANCE, registries);
        var marker = new CompoundTag();
        marker.putString("dimension", "auram");
        var codec = IrisChunkGenerator.IRIS_CODEC;
        var selected = codec.parse(ops, marker).result().orElseThrow();
        require(selected.codec() == codec, "lost Iris codec");
        require(selected.generatorSettings().is(NoiseGeneratorSettings.OVERWORLD), "wrong fallback settings");
        require(selected.getBiomeSource() instanceof MultiNoiseBiomeSource source
                && source.stable(MultiNoiseBiomeSourceParameterLists.OVERWORLD), "wrong fallback biomes");
        checkHeights(selected);
        checkUnbound(selected);

        var nativeSource = MultiNoiseBiomeSource.createFromList(
                registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                        .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD).value().parameters());
        var settings = selected.generatorSettings().value();
        var tall = Holder.direct(new NoiseGeneratorSettings(NoiseSettings.create(-64, 1088, 1, 1),
                settings.defaultBlock(), settings.defaultFluid(), settings.noiseRouter(), settings.surfaceRule(),
                settings.spawnTarget(), settings.seaLevel(), settings.disableMobGeneration(),
                settings.isAquifersEnabled(), settings.oreVeinsEnabled(), settings.useLegacyRandomSource()));
        var base = new NoiseBasedChunkGenerator(nativeSource, tall);
        UnaryOperator<NoiseBasedChunkGenerator> adapt = selected;
        var live = (IrisChunkGenerator) adapt.apply(base);
        require(live != selected && live != adapt.apply(base), "reused a generator");
        require(live.getBiomeSource() == nativeSource && live.generatorSettings() == tall, "lost native inputs");
        require(live.getGenDepth() == 1088 && selected.getGenDepth() == 384, "incorrect generation bounds");
        checkHeights(live);
        var noise = registries.lookupOrThrow(Registries.NOISE);
        checkColumnVeins(live, RandomState.create(tall.value(), noise, 104729L),
                RandomState.create(tall.value(), noise, 104730L));
        var saved = codec.encodeStart(ops, live).result().orElseThrow();
        require(saved.equals(marker), "saved mutable runtime settings or source");
        var restart = codec.parse(ops, saved).result().orElseThrow().apply(base);
        require(restart != live && restart.generatorSettings() == tall && restart.getBiomeSource() == nativeSource,
                "failed reopen");
        marker.putString("dimension", "unknown");
        require(codec.parse(ops, marker).error().isPresent(), "accepted unknown dimension");
        live.close();
        checkUnbound(live);
        checkColumns();
        checkCache();
        CaveColumnsSmoke.run(selected, base, noise);
        System.out.println("Iris generator codec, native inputs, scalar cache and clipped heights passed");
    }

    private static void checkColumnVeins(IrisChunkGenerator live, RandomState first, RandomState second) {
        var builds = new AtomicInteger();
        live.accept((random, pos) -> {
            builds.incrementAndGet();
            var busy = new AtomicBoolean();
            return point -> {
                require(busy.compareAndSet(false, true), "concurrent use of one vein filler");
                try {
                    require(point.blockX() >> 4 == pos.x && point.blockZ() >> 4 == pos.z, "wrong chunk");
                    int y = point.blockY();
                    require((y >= -60 && y <= -8) || (y >= 0 && y <= 50), "outside vein bands");
                    require(y != 0 && y != -28, "sampled water or cave air");
                    if (y != -39) return null;
                    return (random == first ? Blocks.RAW_IRON_BLOCK : Blocks.TUFF).defaultBlockState();
                } finally {
                    busy.set(false);
                }
            };
        });
        var raw = new BlockState[128];
        Arrays.fill(raw, Blocks.STONE.defaultBlockState());
        raw[64] = Blocks.WATER.defaultBlockState();
        raw[64 - 28] = Blocks.CAVE_AIR.defaultBlockState();
        IntStream.range(0, 256).parallel().forEach(i -> {
            var column = new NoiseColumn(-64, raw.clone());
            live.applyColumnVeins(column, -16432 + (i & 15), -16512 + (i >> 4), -64, 64, first);
            require(column.getBlock(-39).is(Blocks.RAW_IRON_BLOCK), "missing column vein");
            require(column.getBlock(-28).is(Blocks.CAVE_AIR), "filled a cave with ore");
            require(column.getBlock(-38).is(Blocks.STONE) && column.getBlock(0).is(Blocks.WATER), "lost raw material");
        });
        require(builds.get() == 1, "rebuilt one chunk's vein grids");
        var column = new NoiseColumn(-64, raw.clone());
        live.applyColumnVeins(column, -16428, -16503, -64, 64, second);
        require(builds.get() == 2 && column.getBlock(-39).is(Blocks.TUFF), "reused a different random state");
        live.applyColumnVeins(column, 0, 0, -7, 0, second);
        require(builds.get() == 2, "built grids for a disjoint range");
    }

    private static void checkHeights(IrisChunkGenerator generator) {
        int min = generator.getMinY();
        int max = min + generator.getGenDepth();
        var stone = Blocks.STONE.defaultBlockState();
        var water = Blocks.WATER.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        for (var bounds : List.of(LevelHeightAccessor.create(min, generator.getGenDepth()),
                LevelHeightAccessor.create(-128, 128), LevelHeightAccessor.create(48, 16),
                LevelHeightAccessor.create(80, 112), LevelHeightAccessor.create(max, 16),
                LevelHeightAccessor.create(min - 16, 16), LevelHeightAccessor.create(62, 1))) {
            int bottom = Math.max(min, bounds.getMinBuildHeight());
            int top = Math.min(max, bounds.getMaxBuildHeight());
            for (int ground = min; ground < max; ground++) {
                long sample = TerrainColumn.pack(ground, ground < 62);
                NoiseColumn column = IrisChunkGenerator.rawColumn(sample, bounds, bottom, top);
                for (int y = bounds.getMinBuildHeight(); y < bounds.getMaxBuildHeight(); y++) {
                    BlockState expected = y < bottom || y >= top ? air : y <= ground ? stone : y <= 62 ? water : air;
                    if (column.getBlock(y) != expected) {
                        throw new AssertionError("Clipped column at Y " + y + " with ground " + ground);
                    }
                }
                for (var type : Heightmap.Types.values()) {
                    int expected = bounds.getMinBuildHeight();
                    for (int y = top - 1; y >= bottom; y--) {
                        if (type.isOpaque().test(column.getBlock(y))) {
                            expected = y + 1;
                            break;
                        }
                    }
                    if (generator.firstFreeY(sample, type, bounds) != expected) {
                        throw new AssertionError(type + " at Y " + ground + " expected " + expected);
                    }
                }
            }
        }
    }

    private static void checkUnbound(IrisChunkGenerator generator) {
        require(generator.dimensionLabel() == null && generator.inspect(-1, 0) == null,
                "Inactive generator exposed a terrain sample");
        expectUnbound(() -> generator.applyAsInt(-1, 0));
        expectUnbound(() -> generator.applyAsLong(-1L, 0L));
    }

    private static void expectUnbound(Runnable query) {
        try {
            query.run();
            throw new AssertionError("sampled without an open world");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Overworld lifetime"), "unexpected lifecycle error");
        }
    }

    private static void checkColumns() {
        require(TerrainColumn.pack(-41, false) == 0x0100003e003effd7L, "signed ocean encoding");
        require(TerrainColumn.pack(54, true) == 0x0101003e003e0036L, "channel encoding");
        require(TerrainColumn.pack(1023, true) == 0x010003ff03ff03ffL, "dry summit encoding");
        for (int ground = Short.MIN_VALUE; ground <= Short.MAX_VALUE; ground++) {
            long sample = TerrainColumn.pack(ground, true);
            require(TerrainColumn.groundY(sample) == ground, "lost signed ground");
            require(TerrainColumn.waterY(sample) == Math.max(ground, 62), "wrong water level");
            require(TerrainColumn.topY(sample) == Math.max(ground, 62), "wrong occupied top");
            require(TerrainColumn.channel(sample) == (ground < 62), "dry channel");
            require(!TerrainColumn.channel(TerrainColumn.pack(ground, false)), "unexpected channel");
        }
    }

    private static void checkCache() {
        int[] calls = {0};
        var cache = new IrisTerrain.ColumnCache((x, z) -> {
            calls[0]++;
            return TerrainColumn.pack(x - z, false);
        });
        long expected = TerrainColumn.pack(-25, false);
        require(cache.get(-17, 8) == expected && cache.get(-17, 8) == expected && calls[0] == 1, "lost signed height");
        var parallel = new IrisTerrain.ColumnCache((x, z) -> TerrainColumn.pack((short) (x * 31 + z), x < 0));
        IntStream.range(-65536, 65536).parallel().forEach(x -> {
            int z = x >> 2;
            long column = TerrainColumn.pack((short) (x * 31 + z), x < 0);
            require(parallel.get(x, z) == column, "crossed cache entries");
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
