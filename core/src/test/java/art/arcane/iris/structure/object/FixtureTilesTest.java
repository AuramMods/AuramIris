package art.arcane.iris.structure.object;

import art.arcane.iris.pack.datapack.DataVersion;
import art.arcane.volmlib.util.collection.KMap;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class FixtureTilesTest {
    private static final ObjectFixture BLAZES = ObjectFixture.of(List.of(), "minecraft:blaze", null, List.of());

    @Test
    public void signsEncodeFourLiteralComponentsForTheFlatComponentCodec() {
        var fixture = ObjectFixture.of(null, null, null, List.of("", "Goose Lane"));
        var padded = Map.of("messages", List.of("\"\"", "\"Goose Lane\"", "\"\"", "\"\""));
        var lines = List.of("He said \"hi\"", "a\\b\nc\t", "§aGreen§r", "{\"color\":\"red\",\"text\":\"Hi\"}");
        var escaped = Map.of("messages", List.of("\"He said \\\"hi\\\"\"", "\"a\\\\b\\nc\\t\"", "\"§aGreen§r\"",
                "\"{\\\"color\\\":\\\"red\\\",\\\"text\\\":\\\"Hi\\\"}\""));
        for (var version : List.of(DataVersion.forMinecraftVersion("1.20.1"), DataVersion.V1_21_1)) {
            assertEquals(padded, FixtureTiles.properties(fixture, null, 0, version, false).get("front_text"));
            assertEquals(escaped, FixtureTiles.properties(ObjectFixture.of(null, null, null, lines),
                    null, 0, version, false).get("front_text"));
        }
    }

    @Test
    public void modernSignsAndExportsKeepPlainLines() {
        var sign = ObjectFixture.of(null, null, null, List.of("Goose Lane", "\"Hi\"", "§aGreen", "a\\b", "extra"));
        var expected = Map.of("messages", List.of("Goose Lane", "\"Hi\"", "§aGreen", "a\\b"));
        for (var version : List.of(DataVersion.V26_1_2, DataVersion.V26_2, DataVersion.V26_3, DataVersion.V26_4)) {
            assertEquals(expected, FixtureTiles.properties(sign, null, 0, version, false).get("front_text"));
        }
        assertEquals(expected, FixtureTiles.exported(sign, null).get("front_text"));
    }

    /** Minecraft 1.21.1 lights a world with the same number that tells monsters whether it is dark. */
    @Test
    public void aSpawnerInAFullyLitWorldBringsItsOwnLightRuleOn1_21_1() {
        Map<String, Object> range = Map.of("min_inclusive", 0, "max_inclusive", 11);

        assertEquals(Map.of("block_light_limit", range, "sky_light_limit", range),
                spawnData(DataVersion.V1_21_1, true).get("custom_spawn_rules"));
    }

    @Test
    public void everyOtherSpawnerFollowsTheRulesOfItsMob() {
        Map<String, Object> plain = Map.of("entity", Map.of("id", "minecraft:blaze"));

        assertEquals(plain, spawnData(DataVersion.V1_20_1, true));
        assertEquals(plain, spawnData(DataVersion.V1_21_1, false));
        assertEquals(plain, spawnData(DataVersion.getLatest(), true));
    }

    private static Map<?, ?> spawnData(DataVersion version, boolean fullbright) {
        KMap<String, Object> properties = FixtureTiles.properties(BLAZES, null, 0, version, fullbright);
        return (Map<?, ?>) properties.get("SpawnData");
    }
}
