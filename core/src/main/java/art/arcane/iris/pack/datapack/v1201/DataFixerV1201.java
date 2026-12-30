package art.arcane.iris.pack.datapack.v1201;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.pack.datapack.OlderLootTables;
import art.arcane.iris.pack.datapack.v1192.DataFixerV1192;
import art.arcane.volmlib.util.json.JSONObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.StringJoiner;

public final class DataFixerV1201 extends DataFixerV1192 {
    @Override
    public PackLayout packLayout() {
        return PackLayout.V1_20_1;
    }

    @Override
    public void fixDimension(Dimension dimension, JSONObject json) {
        // The 1.20.1 uniform light provider still nests its bounds under "value".
        super.fixDimension(dimension, json);
        json.remove("cloud_height");
        // The 1.20.1 codec reads a float. Box it so put(String, double) cannot widen its JSON spelling.
        if (json.opt("ambient_light") instanceof Number light) {
            json.put("ambient_light", Float.valueOf(light.floatValue()));
        }
    }

    @Override
    public JSONObject fixCustomBiome(IrisBiomeCustom biome, JSONObject json) {
        json.remove("surface_builder");
        json.remove("depth");
        json.remove("scale");
        json.remove("precipitation");
        json.remove("starts");
        int rarity = biome.getSpawnRarity();
        if (rarity > 0) {
            json.put("creature_spawn_probability", Math.min(rarity / 20d, 0.9999999));
        } else {
            json.remove("creature_spawn_probability");
        }
        return json;
    }

    @Override
    public JsonObject fixLootTable(JsonObject table) {
        JsonObject result = OlderLootTables.withModelNumbers(super.fixLootTable(table));
        for (JsonElement pool : result.getAsJsonArray("pools")) {
            for (JsonElement entry : pool.getAsJsonObject().getAsJsonArray("entries")) {
                JsonArray functions = entry.getAsJsonObject().getAsJsonArray("functions");
                if (functions != null) {
                    functions.forEach(function -> fixFunction(function.getAsJsonObject()));
                }
            }
        }
        return result;
    }

    // MinecraftLootTable writes the modern item data format. 1.20.1 still uses item NBT.
    private static void fixFunction(JsonObject function) {
        switch (function.get("function").getAsString()) {
            case "minecraft:set_name" -> function.remove("target");
            case "minecraft:set_lore" -> {
                function.remove("mode");
                function.addProperty("replace", true);
            }
            case "minecraft:set_components" -> {
                JsonObject components = function.remove("components").getAsJsonObject();
                StringJoiner tag = new StringJoiner(",", "{", "}");
                if (components.has("minecraft:unbreakable")) {
                    tag.add("Unbreakable:1b");
                }
                if (components.has("minecraft:custom_model_data")) {
                    tag.add("CustomModelData:" + components.get("minecraft:custom_model_data").getAsInt());
                }
                function.addProperty("function", "minecraft:set_nbt");
                function.addProperty("tag", tag.toString());
            }
        }
    }
}
