package art.arcane.iris.auram.halls;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/** One ledger per vault. Only the generated config and completed claims survive a save. */
final class HallVaultClaims {
    private static final String CLAIMS = "irisworldgen:claimed";
    private final Set<UUID> claimed = new LinkedHashSet<>();
    private CompoundTag config;
    private boolean busy;

    enum Result { PASS, DUPLICATE, EMPTY, FULL, AWARDED }

    enum Tier {
        NORMAL("trial_key", "reward"),
        OMINOUS("ominous_trial_key", "reward_ominous");

        private final String key;
        private final String reward;
        final ResourceLocation table;

        Tier(String key, String reward) {
            this.key = key;
            this.reward = reward;
            this.table = new ResourceLocation("irisworldgen", "proving_halls/" + reward);
        }

        boolean accepts(CompoundTag config) {
            CompoundTag item = config.getCompound("key_item");
            // The tile bridge encodes JSON booleans as bytes and JSON numbers as longs or doubles.
            if (config.size() != 2 || item.size() != 2 || item.contains("count", Tag.TAG_BYTE)
                    || item.getDouble("count") != 1.0) return false;
            String id = item.getString("id");
            String loot = config.getString("loot_table");
            return (id.equals("irisworldgen:" + key) && loot.equals(table.toString()))
                    || (id.equals("minecraft:" + key) && loot.equals("minecraft:chests/trial_chambers/" + reward));
        }
    }

    static boolean materialized(CompoundTag forgeData, BlockPos pos) {
        CompoundTag stamp = forgeData.getCompound("irisworldgen:generated");
        return stamp.contains("pos", Tag.TAG_LONG) && stamp.getLong("pos") == pos.asLong()
                && "irisworldgen:vault".equals(stamp.getString("block")) && stamp.getBoolean("tile");
    }

    boolean applyGeneratedConfig(CompoundTag tag, Tier tier, Supplier<CompoundTag> readback) {
        if (busy || config != null || !claimed.isEmpty() || tag.contains(CLAIMS)) return false;
        CompoundTag candidate = tag.getCompound("config");
        if (tier == null || !tier.accepts(candidate)) return false;
        config = candidate.copy();
        boolean retained = false;
        try {
            retained = config.equals(readback.get().get("config"));
            return retained;
        } finally {
            if (!retained) config = null;
        }
    }

    void load(CompoundTag tag, Tier tier, BlockPos pos) {
        CompoundTag candidate = tag.getCompound("config");
        config = null;
        if (tier == null || !tier.accepts(candidate)) return;
        // A deferred tile retry has no saved list. It must never clear a live claim.
        if (tag.contains(CLAIMS)) {
            if (!materialized(tag.getCompound("ForgeData"), pos)
                    || !(tag.get(CLAIMS) instanceof ListTag saved)) return;
            for (Tag entry : saved) {
                if (!(entry instanceof IntArrayTag id) || id.size() != 4) return;
                claimed.add(NbtUtils.loadUUID(id));
            }
        }
        config = candidate.copy();
    }

    boolean configured(Tier tier) {
        return tier != null && config != null && tier.accepts(config);
    }

    void save(CompoundTag tag) {
        if (config != null) tag.put("config", config.copy());
        if (!claimed.isEmpty()) {
            ListTag saved = new ListTag();
            for (UUID id : claimed) saved.add(NbtUtils.createUUID(id));
            tag.put(CLAIMS, saved);
        }
    }

    Result claim(UUID id, ItemStack held, Item required, NonNullList<ItemStack> slots,
                 BooleanSupplier live, Supplier<List<ItemStack>> draw) {
        if (busy || config == null || !held.is(required)) return Result.PASS;
        busy = true;
        try {
            if (!live.getAsBoolean()) return Result.PASS;
            if (claimed.contains(id)) return Result.DUPLICATE;
            int keyCount = held.getCount();
            List<ItemStack> rewards = new ArrayList<>();
            for (ItemStack stack : draw.get()) {
                if (stack.isEmpty()) continue;
                int limit = Math.min(64, stack.getMaxStackSize());
                if (limit <= 0) return Result.EMPTY;
                for (int left = stack.getCount(); left > 0; left -= limit) {
                    if (rewards.size() == slots.size()) return Result.FULL;
                    ItemStack copy = stack.copyWithCount(Math.min(left, limit));
                    if (copy.isEmpty()) return Result.EMPTY;
                    rewards.add(copy);
                }
            }
            if (rewards.isEmpty()) return Result.EMPTY;

            // Forge loot modifiers and item capability copies can synchronously change the world.
            if (!live.getAsBoolean() || !held.is(required) || held.getCount() != keyCount
                    || claimed.contains(id)) return Result.PASS;
            int[] destinations = new int[rewards.size()];
            int found = 0;
            for (int i = 0; i < slots.size() && found < destinations.length; i++) {
                if (slots.get(i).isEmpty()) destinations[found++] = i;
            }
            if (found < destinations.length) return Result.FULL;

            // No callbacks between receipt and delivery. Inventory.add can discard excess in
            // creative, and a cancelled item spawn would lose a dropped remainder.
            claimed.add(id);
            held.shrink(1);
            for (int i = 0; i < destinations.length; i++) slots.set(destinations[i], rewards.get(i));
            return Result.AWARDED;
        } finally {
            busy = false;
        }
    }
}
