package art.arcane.iris.auram.survey;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntBinaryOperator;

/** Optional second pass over the exact paired visits. Heights are signed block coordinates. */
final class SurveyProfile {
    private static final int[] CAVE_Y = {16, 0, -16, -48, -60};
    private final IntBinaryOperator ground;
    private final int seaLevel;
    private final Map<String, Integer> indices = new LinkedHashMap<>();
    private final JsonArray rows = new JsonArray();

    SurveyProfile(IntBinaryOperator ground, int seaLevel) {
        this.ground = ground;
        this.seaLevel = seaLevel;
    }

    int size() {
        return rows.size();
    }

    void sample(ChunkPos pos, BiomeSource source, Climate.Sampler sampler) {
        int x = QuartPos.fromBlock(pos.getMiddleBlockX());
        int z = QuartPos.fromBlock(pos.getMiddleBlockZ());
        int blockX = QuartPos.toBlock(x);
        int blockZ = QuartPos.toBlock(z);
        int groundY = ground.applyAsInt(blockX, blockZ);

        // Only append a row or extend the palette after every query succeeds.
        String[] ids = new String[2 + CAVE_Y.length];
        for (int i = 0; i < ids.length; i++) {
            int y = switch (i) {
                case 0 -> groundY;
                case 1 -> seaLevel;
                default -> CAVE_Y[i - 2];
            };
            ids[i] = SurveyRun.id(source.getNoiseBiome(x, QuartPos.fromBlock(y), z, sampler));
        }
        var row = new JsonArray(3 + ids.length);
        row.add(blockX);
        row.add(blockZ);
        row.add(groundY);
        for (String id : ids) {
            row.add(indices.computeIfAbsent(id, key -> indices.size()));
        }
        rows.add(row);
    }

    JsonObject result() {
        var result = new JsonObject();
        result.addProperty("seaLevelY", seaLevel);
        var caveY = new JsonArray();
        for (int y : CAVE_Y) caveY.add(y);
        result.add("caveY", caveY);
        var palette = new JsonArray();
        indices.keySet().forEach(palette::add);
        result.add("palette", palette);
        result.add("rows", rows);
        return result;
    }
}
