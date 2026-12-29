package art.arcane.iris.auram.probe;

import com.google.gson.JsonObject;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.HugeMushroomBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraftforge.common.IPlantable;
import net.minecraftforge.common.Tags;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Optional observations made during the existing bottom-up scan of non-air blocks. */
final class ChunkContent {
    private final Map<BlockState, Material> palette = new IdentityHashMap<>();
    private final Map<String, Integer> ores = new TreeMap<>();
    private final Map<String, Integer> moddedBlocks = new TreeMap<>();
    private final Map<String, Integer> moddedVegetation = new TreeMap<>();
    private final String[] top = new String[256];
    private final String[] ground = new String[256];
    private final Surface[] kind = new Surface[256];
    private final int[] surfaceY = new int[256];

    enum Surface {
        GROUND("ground"), WATER("water"), OTHER_FLUID("otherFluid"), SKIP("none");

        final String key;

        Surface(String key) {
            this.key = key;
        }
    }

    record Material(String id, boolean ore, boolean vegetation, Surface surface) {
        static Material from(BlockState state) {
            String id = state.getBlockHolder().unwrapKey().orElseThrow().location().toString();
            var block = state.getBlock();
            boolean vegetation = state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)
                    || state.is(BlockTags.SAPLINGS) || state.is(BlockTags.FLOWERS) || state.is(BlockTags.CROPS)
                    || block instanceof IPlantable || block instanceof GrowingPlantBlock
                    || block instanceof LeavesBlock || block instanceof VineBlock || block instanceof HugeMushroomBlock;
            var fluid = state.getFluidState();
            boolean solid = Heightmap.Types.OCEAN_FLOOR.isOpaque().test(state);
            return new Material(id, state.is(Tags.Blocks.ORES), vegetation,
                    classify(solid, vegetation, !fluid.isEmpty(), fluid.is(FluidTags.WATER)));
        }

        static Surface classify(boolean solid, boolean vegetation, boolean fluid, boolean water) {
            // Solid waterlogged blocks take precedence over their contained fluid.
            if (solid) {
                return vegetation ? Surface.SKIP : Surface.GROUND;
            }
            if (!fluid) {
                return Surface.SKIP;
            }
            return water ? Surface.WATER : Surface.OTHER_FLUID;
        }
    }

    void block(int x, int y, int z, BlockState state) {
        block(x, y, z, palette.computeIfAbsent(state, Material::from));
    }

    void block(int x, int y, int z, Material material) {
        String id = material.id();
        if (material.ore()) {
            ores.merge(id, 1, Integer::sum);
        }
        if (!id.startsWith("minecraft:")) {
            moddedBlocks.merge(id, 1, Integer::sum);
            if (material.vegetation()) {
                moddedVegetation.merge(id, 1, Integer::sum);
            }
        }

        int column = z * 16 + x;
        top[column] = id;
        if (material.surface() == Surface.SKIP) {
            return;
        }
        if (material.surface() == Surface.GROUND) {
            ground[column] = id;
        }
        kind[column] = material.surface();
        surfaceY[column] = y;
    }

    JsonObject report(LevelChunk chunk) {
        JsonObject result = summarize(chunk.getPos(), (x, y, z) ->
                chunk.getNoiseBiome(x, y, z).unwrapKey().orElseThrow().location().toString());
        var registry = chunk.getLevel().registryAccess().registryOrThrow(Registries.STRUCTURE);
        Map<String, Integer> starts = new TreeMap<>();
        Map<String, Integer> references = new TreeMap<>();
        chunk.getAllStarts().forEach((structure, start) -> {
            if (start.isValid()) {
                starts.put(registry.getResourceKey(structure).orElseThrow().location().toString(), 1);
            }
        });
        chunk.getAllReferences().forEach((structure, origins) -> {
            if (!origins.isEmpty()) {
                references.put(registry.getResourceKey(structure).orElseThrow().location().toString(), origins.size());
            }
        });
        result.add("validStructureStarts", histogram(starts));
        result.add("structureReferences", histogram(references));
        return result;
    }

    @FunctionalInterface
    interface QuartLookup {
        String biome(int x, int y, int z);
    }

    JsonObject summarize(ChunkPos pos, QuartLookup lookup) {
        Map<String, Integer> surfaceBiomes = new TreeMap<>();
        Map<String, Integer> topBlocks = new TreeMap<>();
        Map<String, Integer> groundBlocks = new TreeMap<>();
        Map<String, Integer> underwaterGroundBlocks = new TreeMap<>();
        Map<String, Integer> kinds = new TreeMap<>();
        for (int i = 0; i < top.length; i++) {
            if (top[i] != null) {
                topBlocks.merge(top[i], 1, Integer::sum);
            }
            if (ground[i] != null) {
                groundBlocks.merge(ground[i], 1, Integer::sum);
                if (kind[i] == Surface.WATER) {
                    underwaterGroundBlocks.merge(ground[i], 1, Integer::sum);
                }
            }
            if (kind[i] == null) {
                kinds.merge(Surface.SKIP.key, 1, Integer::sum);
                continue;
            }
            kinds.merge(kind[i].key, 1, Integer::sum);
            int x = QuartPos.fromSection(pos.x) + QuartPos.fromBlock(i % 16);
            int z = QuartPos.fromSection(pos.z) + QuartPos.fromBlock(i / 16);
            String biome = lookup.biome(x, QuartPos.fromBlock(surfaceY[i]), z);
            surfaceBiomes.merge(biome, 1, Integer::sum);
        }

        JsonObject result = new JsonObject();
        result.add("surfaceBiomes", histogram(surfaceBiomes));
        result.add("surfaceKinds", histogram(kinds));
        result.add("topBlocks", histogram(topBlocks));
        result.add("groundBlocks", histogram(groundBlocks));
        result.add("underwaterGroundBlocks", histogram(underwaterGroundBlocks));
        result.add("ores", histogram(ores));
        result.add("moddedBlocks", histogram(moddedBlocks));
        result.add("moddedVegetation", histogram(moddedVegetation));
        return result;
    }

    private static JsonObject histogram(Map<String, Integer> counts) {
        JsonObject result = new JsonObject();
        counts.forEach(result::addProperty);
        return result;
    }
}
