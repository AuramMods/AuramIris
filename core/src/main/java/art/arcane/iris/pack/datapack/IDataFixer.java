package art.arcane.iris.pack.datapack;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.terrain.IrisDimensionTypeOptions;
import art.arcane.volmlib.util.json.JSONObject;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

public interface IDataFixer {
    /** The same target controls pack.mcmeta and the resource directory, including offline compilation. */
    enum PackLayout {
        V1_20_1(DataVersion.V1_20_1, DataVersion.V1_20_1, "loot_tables"),
        RANGED(DataVersion.V1_21_1, DataVersion.getLatest(), "loot_table");

        public final int minFormat;
        public final int maxFormat;
        public final String lootDirectory;

        PackLayout(DataVersion oldest, DataVersion newest, String lootDirectory) {
            this.minFormat = oldest.getPackFormat();
            this.maxFormat = newest.getPackFormat();
            this.lootDirectory = lootDirectory;
        }
    }

    default PackLayout packLayout() {
        return PackLayout.RANGED;
    }

    default JSONObject fixCustomBiome(IrisBiomeCustom biome, JSONObject json) {
        return json;
    }

    /** A loot table in the form of 26.3 as this version reads it. */
    default JsonObject fixLootTable(JsonObject table) {
        return OlderLootTables.renamed(table);
    }

    JSONObject resolve(Dimension dimension, @Nullable IrisDimensionTypeOptions options);

    void fixDimension(Dimension dimension, JSONObject json);

    default JSONObject createDimension(Dimension base, int minY, int height, int logicalHeight, @Nullable IrisDimensionTypeOptions options) {
        JSONObject obj = resolve(base, options);
        obj.put("min_y", minY);
        obj.put("height", height);
        obj.put("logical_height", logicalHeight);
        fixDimension(base, obj);
        return obj;
    }

    enum Dimension {
        OVERWORLD,
        NETHER,
        END
    }
}
