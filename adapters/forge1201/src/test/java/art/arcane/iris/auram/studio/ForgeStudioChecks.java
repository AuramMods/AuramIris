package art.arcane.iris.auram.studio;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Check the actual tables before writing them, even when JVM assertions are disabled. */
final class ForgeStudioChecks {
    private ForgeStudioChecks() {
    }

    static void verify(JsonObject registries, JsonObject placed, JsonObject joins) {
        var blocks = registries.getAsJsonObject("block");
        require(blocks.size() == BuiltInRegistries.BLOCK.size() && blocks.has("minecraft:grass"), "1.20.1 block IDs");
        contains(blocks.getAsJsonObject("minecraft:oak_log"), "axis", "x");
        require("y".equals(registries.getAsJsonObject("default_state").getAsJsonObject("minecraft:oak_log")
                .get("axis").getAsString()), "default oak log axis");
        var sizes = registries.getAsJsonObject("stack_size");
        require(sizes.get("minecraft:oak_sign").getAsInt() == 16 && sizes.get("minecraft:diamond_sword").getAsInt() == 1
                && !sizes.has("minecraft:stone"), "item stack sizes");
        contains(registries, "occluding_block", "minecraft:stone");
        contains(registries, "loot_table", "minecraft:chests/simple_dungeon");
        contains(registries, "tags/block", "minecraft:wooden_fences");
        contains(registries, "tags/worldgen/biome", "minecraft:is_overworld");
        contains(registries, "worldgen/biome", "minecraft:plains");
        contains(registries, "worldgen/placed_feature", "minecraft:ore_diamond");
        contains(registries, "worldgen/feature", "minecraft:tree");
        contains(joins, "woodenFences", "minecraft:cherry_fence");
        contains(joins, "wallPostBlocks", "minecraft:torch");
        contains(joins, "wallPostBlocks", "minecraft:oak_sign");
        contains(joins, "chorusSoilBlocks", "minecraft:end_stone");
        require(joins.getAsJsonArray("wallSideBlocks").size() == 0, "1.20.1 wall side overrides");
        contains(placed, "spikes", "minecraft:pointed_dripstone");
        contains(placed, "doubles", "minecraft:sunflower");
        contains(placed, "flowing", "minecraft:water");
        contains(placed, "loose", "[waterlogged=true]");
        contains(placed, "seatRock", "minecraft:stone");
        contains(placed, "seatTrunks", "minecraft:oak_log");
        require("minecraft:dirt".equals(placed.getAsJsonObject("under").get("minecraft:grass_block").getAsString()),
                "grass block foundation");
        require("minecraft:weeping_vines_plant".equals(placed.getAsJsonObject("stems").get("minecraft:weeping_vines")
                .getAsString()), "weeping vine stem");
        var vine = wall(placed, "minecraft:vine");
        require(vine.get("manySided").getAsBoolean() && "true".equals(vine.getAsJsonObject("sides")
                .getAsJsonObject("north").get("north").getAsString()), "vine on north wall");
        verifyTransforms(placed);
    }

    private static void verifyTransforms(JsonObject placed) {
        var states = placed.getAsJsonArray("states");
        int count = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                int id = Block.getId(state);
                require(Block.stateById(id) == state && states.get(id).getAsString().equals(BlockStateParser.serialize(state)),
                        "native state " + id);
                count++;
            }
        }
        require(count == states.size(), "complete state table");
        var facing = BlockStateProperties.HORIZONTAL_FACING;
        var stairs = Blocks.OAK_STAIRS.defaultBlockState().setValue(facing, Direction.NORTH);
        int north = Block.getId(stairs);
        int east = Block.getId(stairs.setValue(facing, Direction.EAST));
        require(placed.getAsJsonObject("rotations").getAsJsonArray("CLOCKWISE_90").get(north).getAsInt() == east,
                "oak stairs rotated clockwise");
        require(placed.getAsJsonObject("mirrors").getAsJsonArray("LEFT_RIGHT").get(north).getAsInt()
                == Block.getId(stairs.setValue(facing, Direction.SOUTH)), "oak stairs mirrored north to south");
        require(placed.getAsJsonObject("mirrors").getAsJsonArray("FRONT_BACK").get(east).getAsInt()
                == Block.getId(stairs.setValue(facing, Direction.WEST)), "oak stairs mirrored east to west");
    }

    private static JsonObject wall(JsonObject placed, String id) {
        for (JsonElement group : placed.getAsJsonArray("walls")) {
            if (group.getAsJsonObject().getAsJsonArray("blocks").contains(new JsonPrimitive(id))) {
                return group.getAsJsonObject();
            }
        }
        throw new IllegalStateException("Missing wall attachment for " + id);
    }

    private static void contains(JsonObject data, String field, String value) {
        require(data.getAsJsonArray(field).contains(new JsonPrimitive(value)), field + " missing " + value);
    }

    private static void require(boolean condition, String check) {
        if (!condition) {
            throw new IllegalStateException("Studio 1.20.1 export failed verification of " + check);
        }
    }
}
