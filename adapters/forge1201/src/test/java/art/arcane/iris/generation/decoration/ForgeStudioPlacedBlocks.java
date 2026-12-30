// Adapted from Iris StudioPlacedBlocks (Arcane Arts, GPL-3.0-or-later) for the Forge 1.20.1 offline export.
package art.arcane.iris.generation.decoration;

import art.arcane.iris.generation.hydrology.underground.CavePolicyChecks;
import art.arcane.iris.structure.object.ForgeStudioSeatBlocks;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * What Iris does to the Minecraft blocks it places: the properties it sets on a cave wall, by the side of the wall, the
 * spikes it shapes along a stack, the plants two blocks high, the stems below a hanging or climbing tip, the blocks that
 * cannot hold a pool and the ones that seat an object on the rock.
 */
public final class ForgeStudioPlacedBlocks {
    private ForgeStudioPlacedBlocks() {
    }

    public static JsonObject export() {
        JsonObject placed = new JsonObject();
        placed.add("walls", walls());
        placed.add("spikes", blocks(IrisSpeleothems::isSpike));
        placed.add("doubles", blocks(state -> {
            String half = IrisProceduralBlocks.propertyValue(state, "half");
            return "upper".equals(half) || "lower".equals(half);
        }));
        JsonObject stems = new JsonObject();
        for (JsonElement block : blocks(state -> DecoratorCore.stackedVineKey(state, 1, 0) != null)) {
            stems.addProperty(block.getAsString(), DecoratorCore.stackedVineKey(IrisPlatforms.get().registries().block(block.getAsString()), 2, 0));
        }
        placed.add("stems", stems);
        placed.add("loose", loose());
        placed.add("flowing", blocks(CavePolicyChecks::flows));
        placed.add("seatRock", blocks(state -> ForgeStudioSeatBlocks.of(state) == ForgeStudioSeatBlocks.ROCK));
        placed.add("seatTrunks", blocks(state -> ForgeStudioSeatBlocks.of(state) == ForgeStudioSeatBlocks.TRUNK));
        placed.add("seatOthers", blocks(state -> ForgeStudioSeatBlocks.of(state) == ForgeStudioSeatBlocks.OTHER));
        JsonObject under = new JsonObject();
        for (JsonElement block : blocks(state -> !ForgeStudioSeatBlocks.under(state).equals(state))) {
            under.addProperty(block.getAsString(), ForgeStudioSeatBlocks.under(IrisPlatforms.get().registries().block(block.getAsString())).key());
        }
        placed.add("under", under);
        return placed;
    }

    /** The blocks that hold neither rock nor water in any state, and the property values that make the others give way. */
    private static JsonArray loose() {
        TreeSet<String> loose = new TreeSet<>();
        Set<String> holding = new HashSet<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            boolean held = block.defaultBlockState().isAir();
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                String key = BlockStateParser.serialize(state);
                boolean holds = CavePolicyChecks.holds(IrisPlatforms.get().registries().block(key));
                held |= holds;
                (holds ? holding : loose).addAll(values(key));
            }
            if (!held) {
                loose.add(BuiltInRegistries.BLOCK.getKey(block).toString());
            }
        }
        loose.removeAll(holding);
        JsonArray blocks = new JsonArray();
        loose.forEach(blocks::add);
        return blocks;
    }

    /** The properties of a state, each as it stands between the brackets. */
    static List<String> values(String key) {
        int bracket = key.indexOf('[');
        return bracket < 0 ? List.of() : Arrays.stream(key.substring(bracket + 1, key.length() - 1).split(",")).map(value -> '[' + value + ']').toList();
    }

    private static JsonArray blocks(Predicate<NativeBlockState> wanted) {
        TreeSet<String> ids = new TreeSet<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            if (wanted.test(IrisPlatforms.get().registries().block(id))) {
                ids.add(id);
            }
        }
        JsonArray blocks = new JsonArray();
        ids.forEach(blocks::add);
        return blocks;
    }

    private static JsonArray walls() {
        DecoratorPlatformHooks.Bindings hooks = DecoratorPlatformHooks.bind(null, (surface, upward) ->
                surface.nativeHandle() instanceof BlockState block && block.isFaceSturdy(
                        EmptyBlockGetter.INSTANCE, BlockPos.ZERO, upward ? Direction.UP : Direction.DOWN));
        try {
            Map<String, TreeSet<String>> blocksByTurn = new TreeMap<>();
            Map<String, JsonObject> turns = new TreeMap<>();
            for (Block block : BuiltInRegistries.BLOCK) {
                String id = BuiltInRegistries.BLOCK.getKey(block).toString();
                NativeBlockState state = IrisPlatforms.get().registries().block(id);
                if (block.defaultBlockState().isAir() || WallBlocks.attach(state, WallSide.NORTH.bit(), WallSide.NORTH) == null) {
                    continue;
                }
                JsonObject turn = turn(block, state);
                turns.put(turn.toString(), turn);
                blocksByTurn.computeIfAbsent(turn.toString(), key -> new TreeSet<>()).add(id);
            }
            JsonArray groups = new JsonArray();
            for (Map.Entry<String, JsonObject> turn : turns.entrySet()) {
                JsonArray blocks = new JsonArray();
                blocksByTurn.get(turn.getKey()).forEach(blocks::add);
                turn.getValue().add("blocks", blocks);
                groups.add(turn.getValue());
            }
            return groups;
        } finally {
            DecoratorPlatformHooks.restore(hooks);
        }
    }

    private static JsonObject turn(Block block, NativeBlockState state) {
        JsonObject sides = new JsonObject();
        for (WallSide side : WallSide.ALL) {
            JsonObject set = new JsonObject();
            for (Property<?> property : block.getStateDefinition().getProperties()) {
                String forced = forced(state, side, property);
                if (forced != null) {
                    set.addProperty(property.getName(), forced);
                }
            }
            sides.add(side.direction(), sorted(set));
        }
        JsonObject turn = new JsonObject();
        NativeBlockState onOne = WallBlocks.attach(state, WallSide.NORTH.bit(), WallSide.NORTH);
        NativeBlockState onTwo = WallBlocks.attach(state, WallSide.NORTH.bit() | WallSide.EAST.bit(), WallSide.NORTH);
        turn.addProperty("manySided", !onOne.equals(onTwo));
        turn.add("sides", sides);
        return turn;
    }

    /** The value a property gets on this wall whatever the pack says, or null when the wall leaves it alone. */
    private static <T extends Comparable<T>> String forced(NativeBlockState state, WallSide side, Property<T> property) {
        String set = null;
        boolean changed = false;
        for (T value : property.getPossibleValues()) {
            String given = property.getName(value);
            NativeBlockState hung = WallBlocks.attach(state.withProperty(property.getName(), given), side.bit(), side);
            if (hung != null) {
                set = IrisProceduralBlocks.propertyValue(hung, property.getName());
                changed |= !given.equals(set);
            }
        }
        return changed ? set : null;
    }

    private static JsonObject sorted(JsonObject values) {
        JsonObject sorted = new JsonObject();
        for (String name : new TreeSet<>(values.keySet())) {
            sorted.add(name, values.get(name));
        }
        return sorted;
    }
}
