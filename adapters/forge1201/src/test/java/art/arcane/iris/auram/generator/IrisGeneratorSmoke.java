package art.arcane.iris.auram.generator;

import java.util.List;
import java.util.function.IntBinaryOperator;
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
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;

/** Standalone smoke with Forge's non-final NoiseBasedChunkGenerator and official-name vanilla registries. */
public final class IrisGeneratorSmoke {
    public static void main(String[] args) {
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
        var saved = codec.encodeStart(ops, live).result().orElseThrow();
        require(saved.equals(marker), "saved mutable runtime settings or source");
        var restart = codec.parse(ops, saved).result().orElseThrow().apply(base);
        require(restart != live && restart.generatorSettings() == tall && restart.getBiomeSource() == nativeSource,
                "failed reopen");
        marker.putString("dimension", "unknown");
        require(codec.parse(ops, marker).error().isPresent(), "accepted unknown dimension");
        live.close();
        checkUnbound(live);
        checkCache();
        System.out.println("Iris generator codec, native inputs, scalar cache and clipped heights passed");
    }

    private static void checkHeights(IrisChunkGenerator generator) {
        int min = generator.getMinY();
        int max = min + generator.getGenDepth();
        var stone = Blocks.STONE.defaultBlockState();
        var water = Blocks.WATER.defaultBlockState();
        for (var bounds : List.of(LevelHeightAccessor.create(min, generator.getGenDepth()),
                LevelHeightAccessor.create(-128, 128), LevelHeightAccessor.create(48, 16),
                LevelHeightAccessor.create(80, 112), LevelHeightAccessor.create(max, 16))) {
            for (var type : Heightmap.Types.values()) {
                for (int ground = min; ground < max; ground++) {
                    int expected = bounds.getMinBuildHeight();
                    for (int y = Math.min(max, bounds.getMaxBuildHeight()) - 1; y >= Math.max(min, expected); y--) {
                        if (y <= ground ? type.isOpaque().test(stone) : y <= 62 && type.isOpaque().test(water)) {
                            expected = y + 1;
                            break;
                        }
                    }
                    if (generator.firstFreeY(ground, type, bounds) != expected) {
                        throw new AssertionError(type + " at Y " + ground + " expected " + expected);
                    }
                }
            }
        }
    }

    private static void checkUnbound(IntBinaryOperator sampler) {
        try {
            sampler.applyAsInt(-1, 0);
            throw new AssertionError("sampled without an open world");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Overworld lifetime"), "unexpected lifecycle error");
        }
    }

    private static void checkCache() {
        int[] calls = {0};
        var cache = new IrisTerrain.GroundCache((x, z) -> {
            calls[0]++;
            return x - z;
        });
        require(cache.get(-17, 8) == -25 && cache.get(-17, 8) == -25 && calls[0] == 1, "lost signed height");
        var parallel = new IrisTerrain.GroundCache((x, z) -> x * 31 + z);
        IntStream.range(-65536, 65536).parallel().forEach(x -> {
            int z = x >> 2;
            require(parallel.get(x, z) == x * 31 + z, "crossed cache entries");
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
