package art.arcane.iris.pack.datapack.v1201;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.terrain.IrisDimensionTypeOptions;
import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.iris.pack.datapack.IDataFixer;
import art.arcane.iris.pack.datapack.IDataFixer.Dimension;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

public class DataFixerV1201Test {
    private static final IDataFixer FIXER = DataVersion.V1_20_1.get();

    @Test
    public void dimensionLightProvidersKeepTheir1201Shape() {
        for (Dimension dimension : new Dimension[]{Dimension.OVERWORLD, Dimension.END}) {
            JsonObject type = dimension(dimension, -64, 1088, 1088);
            assertEquals(JsonParser.parseString("""
                    {"type":"minecraft:uniform","value":{"min_inclusive":0,"max_inclusive":7}}
                    """), type.get("monster_spawn_light_level"));
            assertFalse(type.has("cloud_height"));
            assertEquals(-64, type.get("min_y").getAsInt());
            assertEquals(1088, type.get("height").getAsInt());
        }
        assertEquals(7, dimension(Dimension.NETHER, 0, 256, 128).get("monster_spawn_light_level").getAsInt());
    }

    @Test
    public void ambientLightUsesFloatPrecisionWithoutRoundingCoordinateScale() {
        assertEquals("0.1", dimension(Dimension.NETHER, 0, 256, 128).get("ambient_light").toString());
        double scale = 1.0000000001;
        for (float light : new float[]{0.1f, Math.nextUp(0.1f), 0.33333334f}) {
            var options = new IrisDimensionTypeOptions().ambientLight(light).coordinateScale(scale);
            JsonObject type = JsonParser.parseString(FIXER.createDimension(
                    Dimension.OVERWORLD, -64, 384, 384, options).toString()).getAsJsonObject();
            var value = type.get("ambient_light");
            assertEquals(Float.toString(light), value.toString());
            assertEquals(Float.floatToIntBits(light), Float.floatToIntBits(value.getAsFloat()));
            assertEquals(scale, type.get("coordinate_scale").getAsDouble(), 0.0);
        }
    }

    @Test
    public void spawnRarityMapsToBoundedProbability() {
        assertFalse(biome("default", 0).has("creature_spawn_probability"));
        JsonObject custom = biome("fallen_clutching_ridge", 2);
        assertEquals(0.1, custom.get("creature_spawn_probability").getAsDouble(), 0.0);
        assertEquals(Set.of("carvers", "downfall", "effects", "features", "has_precipitation", "spawn_costs",
                "spawners", "temperature", "creature_spawn_probability"), custom.keySet());
        assertTrue(custom.get("carvers").isJsonObject());
        assertEquals(0.9999999, biome("maximum", 20).get("creature_spawn_probability").getAsDouble(), 0.0);
    }

    @Test
    public void lootUsesLegacyNamesLoreAndItemNbt() {
        JsonObject table = JsonParser.parseString("""
                {"type":"minecraft:chest","pools":[{"rolls":1,"entries":[
                  {"type":"minecraft:item","name":"minecraft:bow","modifier":[
                    {"type":"minecraft:set_name","name":"Bow","target":"custom_name"},
                    {"type":"minecraft:set_lore","lore":["A bow"],"mode":"replace_all"},
                    {"type":"minecraft:set_components","components":{"minecraft:unbreakable":{},
                      "minecraft:custom_model_data":{"floats":[7]}}},
                    {"type":"minecraft:set_enchantments","enchantments":{"minecraft:power":2},
                      "condition":{"type":"minecraft:random_chance","chance":0.5}}
                  ]},{"type":"minecraft:empty"}
                ]}]}
                """).getAsJsonObject();
        JsonArray functions = FIXER.fixLootTable(table).getAsJsonArray("pools").get(0).getAsJsonObject()
                .getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonArray("functions");
        assertEquals(JsonParser.parseString("""
                [{"function":"minecraft:set_name","name":"Bow"},
                 {"function":"minecraft:set_lore","lore":["A bow"],"replace":true},
                 {"function":"minecraft:set_nbt","tag":"{Unbreakable:1b,CustomModelData:7}"},
                 {"function":"minecraft:set_enchantments","enchantments":{"minecraft:power":2},
                  "conditions":[{"condition":"minecraft:random_chance","chance":0.5}]}]
                """), functions);
    }

    @Test
    public void matchesLocalMinecraft1201ClientWhenConfigured() throws IOException {
        String path = System.getenv("IRIS_TEST_CLIENT_1201");
        assumeNotNull(path);
        try (ZipFile client = new ZipFile(path)) {
            JsonObject version = read(client, "version.json");
            assertEquals("1.20.1", version.get("id").getAsString());
            assertEquals(DataVersion.V1_20_1.getWorldDataVersion(), version.get("world_version").getAsInt());
            assertEquals(DataVersion.V1_20_1.getPackFormat(), version.getAsJsonObject("pack_version").get("data").getAsInt());
            for (var entry : Map.of(Dimension.OVERWORLD, "overworld", Dimension.NETHER, "the_nether",
                    Dimension.END, "the_end").entrySet()) {
                JsonObject type = read(client, "data/minecraft/dimension_type/" + entry.getValue() + ".json");
                assertEquals(type, dimension(entry.getKey(), type.get("min_y").getAsInt(), type.get("height").getAsInt(),
                        type.get("logical_height").getAsInt()));
            }
            assertNotNull(client.getEntry("data/minecraft/" + FIXER.packLayout().lootDirectory + "/chests/simple_dungeon.json"));
        }
    }

    @Test
    public void convertsAllSixOverworld4024SpawnRaritiesWhenConfigured() throws IOException {
        String path = System.getenv("IRIS_TEST_OVERWORLD_4024");
        assumeNotNull(path);
        try (ZipFile pack = new ZipFile(path)) {
            for (String name : Set.of("clutching-ridge", "drowning-mire", "finger-karst", "knuckle-wood",
                    "rib-glades", "unmet-hills")) {
                JsonObject custom = read(pack, "biomes/fallen/" + name + ".json")
                        .getAsJsonArray("customDerivitives").get(0).getAsJsonObject();
                JsonObject generated = biome(custom.get("id").getAsString(), custom.get("spawnRarity").getAsInt());
                assertEquals(name, 0.1, generated.get("creature_spawn_probability").getAsDouble(), 0.0);
            }
        }
    }

    private static JsonObject read(ZipFile zip, String path) throws IOException {
        try (var stream = zip.getInputStream(zip.getEntry(path))) {
            return JsonParser.parseString(new String(stream.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static JsonObject dimension(Dimension base, int minY, int height, int logicalHeight) {
        return JsonParser.parseString(FIXER.createDimension(base, minY, height, logicalHeight, null).toString())
                .getAsJsonObject();
    }

    private static JsonObject biome(String id, int rarity) {
        IrisBiomeCustom biome = new IrisBiomeCustom().setId(id).setSpawnRarity(rarity);
        return JsonParser.parseString(biome.generateJson(FIXER)).getAsJsonObject();
    }
}
