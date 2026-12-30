package art.arcane.iris.auram.halls;

import art.arcane.iris.auram.halls.HallVaultClaims.Result;
import art.arcane.iris.auram.halls.HallVaultClaims.Tier;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** Exercise the production ledger on the offline adapter smoke classpath, without registering a mod. */
public final class HallVaultSmoke {
    private static final UUID FIRST = new UUID(123, 456);
    private static final UUID SECOND = new UUID(123, 457);

    private HallVaultSmoke() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPos pos = new BlockPos(-31, -45, 62);
        CompoundTag forge = new CompoundTag();
        CompoundTag stamp = new CompoundTag();
        forge.put("irisworldgen:generated", stamp);
        stamp.putLong("pos", pos.asLong());
        stamp.putString("block", "irisworldgen:vault");
        require(!HallVaultClaims.materialized(forge, pos), "pending tile");
        stamp.putBoolean("tile", true);
        require(HallVaultClaims.materialized(forge, pos), "completed tile");
        require(!HallVaultClaims.materialized(forge, pos.above()), "copied stamp");
        stamp.putString("block", "irisworldgen:trial_spawner");
        require(!HallVaultClaims.materialized(forge, pos), "wrong stamp");
        stamp.putString("block", "irisworldgen:vault");

        for (Tier tier : Tier.values()) {
            checkConfig(tier);
            checkRetention(tier);
            // Stand-ins for the two item identities, which only exist under a mod loader.
            Item key = tier == Tier.NORMAL ? Items.STICK : Items.BLAZE_ROD;
            checkPayout(tier, key, pos, forge);
        }
        System.out.println("PASS vault configuration, receipts, payout, re-entry and reload");
    }

    private static CompoundTag config(Tier tier, boolean original) {
        String key = tier == Tier.NORMAL ? "trial_key" : "ominous_trial_key";
        String reward = tier == Tier.NORMAL ? "reward" : "reward_ominous";
        CompoundTag item = new CompoundTag();
        item.putString("id", (original ? "minecraft:" : "irisworldgen:") + key);
        item.putLong("count", 1);
        CompoundTag config = new CompoundTag();
        config.put("key_item", item);
        config.putString("loot_table", (original ? "minecraft:chests/trial_chambers/"
                : "irisworldgen:proving_halls/") + reward);
        return config;
    }

    private static void checkConfig(Tier tier) {
        CompoundTag local = config(tier, false);
        CompoundTag original = config(tier, true);
        require(tier.accepts(local) && tier.accepts(original), "paired aliases");
        require(!tier.accepts(config(tier == Tier.NORMAL ? Tier.OMINOUS : Tier.NORMAL, false)), "other tier");
        local.putString("loot_table", original.getString("loot_table"));
        require(!tier.accepts(local), "mixed pair");
        local.putString("loot_table", "minecraft:chests/end_city_treasure");
        require(!tier.accepts(local), "arbitrary table");
        CompoundTag key = original.getCompound("key_item");
        key.remove("count");
        require(!tier.accepts(original), "missing count");
        key.putBoolean("count", true);
        require(!tier.accepts(original), "boolean count");
        key.putDouble("count", 1.2);
        require(!tier.accepts(original), "fractional count");
        key.putDouble("count", 1);
        require(tier.accepts(original), "double count");
        key.putString("tag", "ignored?");
        require(!tier.accepts(original), "extra key fields");
        local = config(tier, false);
        local.putString("other", "ignored?");
        require(!tier.accepts(local), "extra config fields");
    }

    private static void checkRetention(Tier tier) {
        // Use a vanilla carrier and its boolean property on the offline classpath.
        var pos = new BlockPos(-581, 44, -1058);
        var state = Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.OPEN, tier == Tier.OMINOUS);
        var entity = new HallVaultEntity(BlockEntityType.BARREL, pos, state, BarrelBlock.OPEN);
        var stamp = new CompoundTag();
        stamp.putString("block", "irisworldgen:vault");
        stamp.putLong("pos", pos.asLong());
        var data = new CompoundTag();
        data.put("irisworldgen:generated", stamp);
        var foreign = new CompoundTag();
        foreign.put("ForgeData", data);
        foreign.put("ForgeCaps", new CompoundTag());
        var tooltip = new CompoundTag();
        tooltip.putBoolean("worldspace", false);
        foreign.put("tooltipData", tooltip);
        entity.load(foreign.copy());
        var blank = entity.saveWithoutMetadata();
        var expectedDisk = foreign.copy();
        entity.saveAdditional(expectedDisk);
        var payload = new CompoundTag();
        payload.put("config", config(tier == Tier.NORMAL ? Tier.OMINOUS : Tier.NORMAL, false));
        require(!entity.applyGeneratedConfig(payload), "wrong tier accepted");
        payload.put("config", config(tier, false));
        var injected = payload.copy();
        var ids = new ListTag();
        ids.add(NbtUtils.createUUID(FIRST));
        injected.put("irisworldgen:claimed", ids);
        injected.put("ForgeData", data.copy());
        injected.getCompound("ForgeData").getCompound("irisworldgen:generated").putBoolean("tile", true);
        require(!entity.applyGeneratedConfig(injected) && blank.equals(entity.saveWithoutMetadata()),
                "tile injected claims or left partial data");

        var ledger = new HallVaultClaims();
        require(!ledger.applyGeneratedConfig(payload, tier, CompoundTag::new) && !ledger.configured(tier),
                "missing save readback accepted");
        var replacement = new CompoundTag();
        replacement.putBoolean("worldspace", true);
        payload.put("ForgeData", replacement.copy());
        payload.put("ForgeCaps", replacement.copy());
        payload.put("tooltipData", replacement);
        require(entity.applyGeneratedConfig(payload), "valid vault retry rejected");
        payload.getCompound("config").remove("loot_table");
        var saved = entity.saveWithoutMetadata();
        var expected = blank.copy();
        expected.put("config", config(tier, false));
        require(expected.equals(saved), "vault fields lost, aliased or injected");

        // Vanilla's superclass does not write the mod fields. Supply the already
        // serialized envelope and check the hall writer only contributes config.
        var disk = foreign.copy();
        entity.saveAdditional(disk);
        expectedDisk.put("config", config(tier, false));
        require(expectedDisk.equals(disk), "foreign save fields overwritten");
        disk.getCompound("ForgeData").getCompound("irisworldgen:generated").putBoolean("tile", true);
        disk.put("irisworldgen:claimed", ids.copy());
        var restored = new HallVaultEntity(BlockEntityType.BARREL, pos, state, BarrelBlock.OPEN);
        restored.load(disk);
        require(!restored.applyGeneratedConfig(expected), "replaced a claimed vault");
        var reloaded = restored.saveWithoutMetadata();
        require(config(tier, false).equals(reloaded.get("config")) && ids.equals(reloaded.get("irisworldgen:claimed")),
                "vault config or genuine claims lost on reload");
    }

    private static void checkPayout(Tier tier, Item key, BlockPos pos, CompoundTag forge) {
        HallVaultClaims vault = new HallVaultClaims();
        CompoundTag blank = new CompoundTag();
        vault.save(blank);
        require(blank.isEmpty(), "pristine before materialization");
        NonNullList<ItemStack> slots = NonNullList.withSize(3, ItemStack.EMPTY);
        ItemStack held = new ItemStack(key, 3);
        slots.set(0, held);
        require(vault.claim(FIRST, held, key, slots, () -> true, HallVaultSmoke::unexpected) == Result.PASS,
                "unconfigured vault");
        CompoundTag payload = new CompoundTag();
        payload.put("config", config(tier, false));
        vault.load(payload, tier, pos);
        require(vault.configured(tier), "authored tile");
        Item wrong = key == Items.STICK ? Items.BLAZE_ROD : Items.STICK;
        require(vault.claim(FIRST, new ItemStack(wrong), key, slots, () -> true, HallVaultSmoke::unexpected)
                == Result.PASS, "wrong key");
        require(vault.claim(FIRST, held, key, slots, () -> false, HallVaultSmoke::unexpected)
                == Result.PASS, "not live");
        require(vault.claim(FIRST, held, key, slots, () -> true, () -> List.of(ItemStack.EMPTY))
                == Result.EMPTY, "empty loot");
        AtomicBoolean present = new AtomicBoolean(true);
        ItemStack prize = new ItemStack(Items.EMERALD, 65);
        require(vault.claim(FIRST, held, key, slots, present::get, () -> {
            present.set(false);
            return List.of(prize);
        }) == Result.PASS, "player or vault removed during draw");
        ItemStack changed = new ItemStack(key, 2);
        require(vault.claim(FIRST, changed, key, slots, () -> true, () -> {
            changed.shrink(1);
            return List.of(prize);
        }) == Result.PASS && changed.getCount() == 1, "second spend after a loot hook changed the key");
        try {
            vault.claim(FIRST, held, key, slots, () -> true, () -> { throw new IllegalStateException("draw"); });
            throw new AssertionError("draw exception swallowed");
        } catch (IllegalStateException expected) {
            require("draw".equals(expected.getMessage()), "unexpected exception");
        }
        slots.set(2, new ItemStack(Items.IRON_INGOT));
        require(vault.claim(FIRST, held, key, slots, () -> true, () -> List.of(prize)) == Result.FULL,
                "partial payout");
        require(held.getCount() == 3 && slots.get(1).isEmpty() && slots.get(2).is(Items.IRON_INGOT),
                "failed use mutated inventory");
        slots.set(2, ItemStack.EMPTY);
        require(vault.claim(FIRST, held, key, slots, () -> true, () -> {
            require(vault.claim(FIRST, held, key, slots, () -> true, HallVaultSmoke::unexpected)
                    == Result.PASS, "nested use");
            return List.of(prize);
        }) == Result.AWARDED, "first claim");
        require(held.getCount() == 2 && slots.get(1).getCount() == 64 && slots.get(2).getCount() == 1
                && slots.get(1).is(Items.EMERALD) && slots.get(2).is(Items.EMERALD) && prize.getCount() == 65,
                "complete split payout");
        vault.load(payload, tier, pos);
        require(vault.claim(FIRST, held, key, slots, () -> true, HallVaultSmoke::unexpected)
                == Result.DUPLICATE, "tile retry reset receipt");
        CompoundTag save = new CompoundTag();
        save.put("ForgeData", forge.copy());
        vault.save(save);
        HallVaultClaims restored = new HallVaultClaims();
        restored.load(save, tier, pos);
        require(restored.claim(FIRST, held, key, slots, () -> true, HallVaultSmoke::unexpected)
                == Result.DUPLICATE, "claim lost after reload");
        NonNullList<ItemStack> other = NonNullList.withSize(1, ItemStack.EMPTY);
        ItemStack secondKey = new ItemStack(key);
        require(restored.claim(SECOND, secondKey, key, other, () -> true, () -> List.of(new ItemStack(Items.DIAMOND)))
                == Result.AWARDED && secondKey.isEmpty() && other.get(0).is(Items.DIAMOND) && held.getCount() == 2,
                "independent player with offhand key");
        save.remove("ForgeData");
        HallVaultClaims forged = new HallVaultClaims();
        forged.load(save, tier, pos);
        require(!forged.configured(tier), "authored runtime receipts");
    }

    private static List<ItemStack> unexpected() {
        throw new AssertionError("unexpected loot draw");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
