package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.halls.ProvingHalls;
import art.arcane.iris.auram.halls.ProvingHalls.TrialSpawnerState;
import art.arcane.iris.auram.halls.ProvingHalls.VaultState;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.core.Direction;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline Studio metadata only. Use the hall enums and inlined namespace, never initialize
 * Forge's deferred registers or add blocks to Minecraft's frozen bootstrap registries.
 */
final class ForgeStudioHalls {
    private static final String PREFIX = ProvingHalls.MOD_ID + ":";
    private static final String SPAWNER = PREFIX + "trial_spawner";
    private static final String VAULT = PREFIX + "vault";

    private ForgeStudioHalls() {
    }

    static void append(JsonObject registries, JsonObject placed) {
        // The two keys use the normal 64 stack size, and neither block has a BlockItem.
        include(registries.getAsJsonArray("item"), PREFIX + "trial_key");
        include(registries.getAsJsonArray("item"), PREFIX + "ominous_trial_key");
        // The offline bootstrap reads only vanilla resources. Paired Studio uses the server's loot data.
        for (String table : List.of("corridor", "dispenser_chamber", "dispenser_corridor", "entrance",
                "intersection", "intersection_barrel", "pot_corridor", "reward", "reward_ominous", "supply")) {
            include(registries.getAsJsonArray("loot_table"), PREFIX + "proving_halls/" + table);
        }
        List<State> extra = new ArrayList<>();
        if (!registries.getAsJsonObject("block").has(SPAWNER)) {
            block(registries, placed, SPAWNER, "trial_spawner_state", TrialSpawnerState.values(),
                    TrialSpawnerState.WAITING_FOR_PLAYERS);
            for (var phase : TrialSpawnerState.values()) {
                for (boolean ominous : List.of(false, true)) {
                    extra.add(new State(phase, ominous, null));
                }
            }
        }
        if (!registries.getAsJsonObject("block").has(VAULT)) {
            block(registries, placed, VAULT, "vault_state", VaultState.values(), VaultState.INACTIVE);
            for (var phase : VaultState.values()) {
                for (boolean ominous : List.of(false, true)) {
                    for (Direction facing : Direction.Plane.HORIZONTAL) {
                        extra.add(new State(phase, ominous, facing));
                    }
                }
            }
        }

        // Existing indices remain vanilla IDs. Appended indices are local to the archive,
        // never IDs for packets, chunks, or a live Forge registry.
        JsonArray states = placed.getAsJsonArray("states");
        Map<State, Integer> indices = new HashMap<>();
        for (State state : extra) {
            indices.put(state, states.size());
            states.add(state.key());
        }
        for (State state : extra) {
            for (Rotation rotation : Rotation.values()) {
                placed.getAsJsonObject("rotations").getAsJsonArray(rotation.name())
                        .add(indices.get(state.rotate(rotation)));
            }
            for (Mirror mirror : Mirror.values()) {
                Rotation rotation = state.facing == null ? Rotation.NONE : mirror.getRotation(state.facing);
                placed.getAsJsonObject("mirrors").getAsJsonArray(mirror.name())
                        .add(indices.get(state.rotate(rotation)));
            }
        }
    }

    private static void block(JsonObject registries, JsonObject placed, String id, String property,
                              StringRepresentable[] phases, StringRepresentable initial) {
        JsonObject properties = new JsonObject();
        JsonObject defaults = new JsonObject();
        JsonArray phaseNames = new JsonArray();
        for (var phase : phases) {
            phaseNames.add(phase.getSerializedName());
        }
        properties.add(property, phaseNames);
        defaults.addProperty(property, initial.getSerializedName());
        JsonArray ominous = new JsonArray();
        ominous.add("false");
        ominous.add("true");
        properties.add("ominous", ominous);
        defaults.addProperty("ominous", "false");

        // WallBlocks leaves a full cube unchanged and points a horizontal facing away from its wall.
        JsonObject sides = new JsonObject();
        JsonArray facings = new JsonArray();
        for (Direction side : Direction.Plane.HORIZONTAL) {
            JsonObject forced = new JsonObject();
            if (id.equals(VAULT)) {
                facings.add(side.getSerializedName());
                forced.addProperty("facing", side.getOpposite().getSerializedName());
            }
            sides.add(side.getSerializedName(), forced);
        }
        if (id.equals(VAULT)) {
            properties.add("facing", facings);
            defaults.addProperty("facing", Direction.NORTH.getSerializedName());
        }
        registries.getAsJsonObject("block").add(id, properties);
        registries.getAsJsonObject("default_state").add(id, defaults);
        include(registries.getAsJsonArray("occluding_block"), id);
        for (JsonElement entry : placed.getAsJsonArray("walls")) {
            JsonObject group = entry.getAsJsonObject();
            if (!group.get("manySided").getAsBoolean() && sides.equals(group.get("sides"))) {
                include(group.getAsJsonArray("blocks"), id);
                return;
            }
        }
        throw new IllegalStateException("Missing Studio wall attachment for " + id);
    }

    private static void include(JsonArray ids, String id) {
        JsonPrimitive name = new JsonPrimitive(id);
        if (!ids.contains(name)) {
            ids.add(name);
        }
    }

    private record State(StringRepresentable phase, boolean ominous, Direction facing) {
        String key() {
            String value = phase.getSerializedName();
            return facing == null
                    ? SPAWNER + "[ominous=" + ominous + ",trial_spawner_state=" + value + "]"
                    : VAULT + "[facing=" + facing.getSerializedName() + ",ominous=" + ominous + ",vault_state=" + value + "]";
        }

        State rotate(Rotation rotation) {
            return facing == null ? this : new State(phase, ominous, rotation.rotate(facing));
        }
    }
}
