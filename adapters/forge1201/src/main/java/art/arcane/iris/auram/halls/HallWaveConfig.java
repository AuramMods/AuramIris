package art.arcane.iris.auram.halls;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.List;

/** The subset of the authored spawner format used by the four proving halls. */
record HallWaveConfig(double total, double extra, double simultaneous, double simultaneousExtra,
                      int interval, List<Choice> choices, int weight, int keys, int supplies) {
    enum Kind { ZOMBIE, HUSK, SKELETON, STRAY, SPIDER, CAVE_SPIDER, SILVERFISH, SLIME, BREEZE, BOGGED }
    enum Gear { NONE, MELEE, RANGED }
    record Choice(Kind kind, boolean baby, int slimeSize, Gear gear, float dropChance, int weight) {}

    static HallWaveConfig read(CompoundTag data, boolean ominous) {
        var options = data.getList("spawn_potentials", Tag.TAG_COMPOUND);
        if (options.isEmpty() || options.size() > 16) throw new IllegalArgumentException("spawn_potentials");
        var choices = new ArrayList<Choice>();
        int weight = 0;
        for (int i = 0; i < options.size(); i++) {
            CompoundTag option = options.getCompound(i);
            CompoundTag spawn = option.getCompound("data");
            CompoundTag entity = spawn.getCompound("entity");
            Kind kind = switch (entity.getString("id")) {
                case "minecraft:zombie" -> Kind.ZOMBIE;
                case "minecraft:husk" -> Kind.HUSK;
                case "minecraft:skeleton" -> Kind.SKELETON;
                case "minecraft:stray" -> Kind.STRAY;
                case "minecraft:spider" -> Kind.SPIDER;
                case "minecraft:cave_spider" -> Kind.CAVE_SPIDER;
                case "minecraft:silverfish" -> Kind.SILVERFISH;
                case "minecraft:slime" -> Kind.SLIME;
                case "minecraft:breeze" -> Kind.BREEZE;
                case "minecraft:bogged" -> Kind.BOGGED;
                default -> throw new IllegalArgumentException("spawn id");
            };
            Gear gear = Gear.NONE;
            float dropChance = 0;
            if (spawn.contains("equipment")) {
                var equipment = spawn.getCompound("equipment");
                gear = switch (equipment.getString("loot_table")) {
                    case "minecraft:equipment/trial_chamber_melee", "irisworldgen:proving_halls/melee" -> Gear.MELEE;
                    case "minecraft:equipment/trial_chamber_ranged", "irisworldgen:proving_halls/ranged" -> Gear.RANGED;
                    default -> throw new IllegalArgumentException("equipment");
                };
                dropChance = (float) number(equipment, "slot_drop_chances", 0, 0, 1);
            }
            int chance = integer(option, "weight", 1, 1, 10000);
            // Slime saves Size zero-based, while setSize expects the actual size.
            choices.add(new Choice(kind, integer(entity, "IsBaby", 0, 0, 1) == 1,
                    1 + integer(entity, "Size", 0, 0, 3), gear, dropChance, chance));
            weight += chance;
        }

        int keys = ominous ? 3 : 1;
        int supplies = ominous ? 7 : 1;
        if (data.contains("loot_tables_to_eject")) {
            var rewards = data.getList("loot_tables_to_eject", Tag.TAG_COMPOUND);
            if (rewards.isEmpty() || rewards.size() > 16) throw new IllegalArgumentException("loot_tables_to_eject");
            keys = supplies = 0;
            for (int i = 0; i < rewards.size(); i++) {
                var reward = rewards.getCompound(i);
                int chance = integer(reward, "weight", 1, 1, 10000);
                switch (reward.getString("data")) {
                    case "minecraft:spawners/ominous/trial_chamber/key", "irisworldgen:proving_halls/ominous_key" ->
                            keys += chance;
                    case "minecraft:spawners/ominous/trial_chamber/consumables",
                            "irisworldgen:proving_halls/ominous_consumables" -> supplies += chance;
                    default -> throw new IllegalArgumentException("ejection table");
                }
            }
        }
        return new HallWaveConfig(number(data, "total_mobs", 6, 1, 64),
                number(data, "total_mobs_added_per_player", 2, 0, 16),
                number(data, "simultaneous_mobs", 2, 1, 16),
                number(data, "simultaneous_mobs_added_per_player", 1, 0, 8),
                integer(data, "ticks_between_spawn", 40, 1, 1200),
                List.copyOf(choices), weight, keys, supplies);
    }

    int target(int players) {
        return (int) (total + extra * (players - 1));
    }

    int capacity(int players) {
        return Math.min(16, (int) (simultaneous + simultaneousExtra * (players - 1)));
    }

    Choice pick(int ticket) {
        for (Choice choice : choices) {
            ticket -= choice.weight();
            if (ticket < 0) return choice;
        }
        throw new IllegalArgumentException("spawn ticket");
    }

    private static int integer(CompoundTag tag, String key, int fallback, int min, int max) {
        double value = number(tag, key, fallback, min, max);
        if ((int) value != value) throw new IllegalArgumentException(key);
        return (int) value;
    }

    private static double number(CompoundTag tag, String key, double fallback, int min, int max) {
        if (!tag.contains(key)) return fallback;
        double value = tag.getDouble(key);
        if (!tag.contains(key, Tag.TAG_ANY_NUMERIC) || !Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException(key);
        }
        return value;
    }
}
