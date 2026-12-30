package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.validation.CompatAction;
import art.arcane.iris.pack.validation.CompatFinding;
import art.arcane.iris.pack.validation.CompatRegistry;
import art.arcane.iris.pack.validation.CompatStatus;
import art.arcane.iris.pack.validation.ContentGate;
import art.arcane.iris.pack.validation.KeyStatus;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.loot.IrisLoot;
import art.arcane.iris.world.loot.IrisLootTable;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.iris.world.loot.MinecraftLootTable;
import art.arcane.volmlib.util.math.RNG;
import com.google.gson.InstanceCreator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.EnchantedBookItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/** The pack's own tables need not have a datapack equivalent. Use the original Iris draw and slot RNG. */
final class ForgeIrisLoot {
    private ForgeIrisLoot() {}

    // ResourceLoader runs the compatibility walker before caching a table. Give only this
    // gameplay snapshot's loot tables a chance to validate supported equivalents first.
    static void install(IrisData data) {
        InstanceCreator<IrisLootTable> tables = type -> new GameplayTable();
        data.setGson(data.getGson().newBuilder().registerTypeAdapter(IrisLootTable.class, tables)
                .registerTypeAdapter(IrisEntity.class, (InstanceCreator<IrisEntity>) type -> new ForgeMarkerDefinition()).create());
    }

    private static final class GameplayTable extends IrisLootTable {
        @Override
        public CompatStatus evaluateCompat(ContentGate gate) {
            var originals = new IdentityHashMap<IrisLoot, String>();
            var substitutions = new ArrayList<CompatFinding>();
            try {
                for (var entry : getLoot()) {
                    if (entry == null) continue;
                    var key = key(entry.getTypeKey());
                    if (key == null || gate.item(key.toString()) != KeyStatus.MISSING) continue;
                    var replacement = select(key, BuiltInRegistries.ITEM::containsKey);
                    if (replacement == null || replacement.equals(key)
                            || gate.item(replacement.toString()) != KeyStatus.PRESENT) continue;
                    originals.put(entry, entry.getTypeKey());
                    entry.setType(replacement.toString());
                    substitutions.add(new CompatFinding(CompatRegistry.ITEM, key.toString(), CompatAction.SUBSTITUTED,
                            "loot", getLoadKey(), description(key, replacement)));
                }
                var result = super.evaluateCompat(gate);
                if (substitutions.isEmpty()) return result;
                gate.report().recordAll(substitutions);
                substitutions.addAll(result.reasons());
                return new CompatStatus(result.excluded(), substitutions);
            } finally {
                // Keep the authored key for normal live lookup, including mod registrations.
                originals.forEach(IrisLoot::setType);
            }
        }
    }

    // A closed list of absent vanilla names in the halls-adapted 4024 loot. Never translate
    // by path alone, look up another mod's namespace or choose a generic missing-item reward.
    static ResourceLocation select(ResourceLocation requested, Predicate<ResourceLocation> present) {
        if (requested == null || present.test(requested)) return requested;
        if (!"minecraft".equals(requested.getNamespace())) return null;
        String equivalent = switch (requested.getPath()) {
            case "turtle_scute", "armadillo_scute" -> "scute";
            case "iron_chain" -> "chain";
            case "ice_ball" -> "snowball";
            case "closed_eyeblossom" -> "oxeye_daisy";
            case "creaking_heart" -> "dark_oak_log";
            case "poplar_boat" -> "birch_boat";
            case "copper_lantern" -> "lantern";
            case "red_cushion" -> "red_carpet";
            case "white_cushion" -> "white_carpet";
            case "white_harness" -> "saddle";
            case "wolf_armor", "copper_nautilus_armor" -> "leather_horse_armor";
            case "iron_nautilus_armor" -> "iron_horse_armor";
            case "copper_boots" -> "chainmail_boots";
            case "copper_helmet" -> "chainmail_helmet";
            case "copper_leggings" -> "chainmail_leggings";
            case "copper_chestplate" -> "chainmail_chestplate";
            case "copper_pickaxe" -> "stone_pickaxe";
            case "copper_axe" -> "stone_axe";
            case "copper_shovel" -> "stone_shovel";
            case "copper_sword", "copper_spear", "stone_spear" -> "stone_sword";
            case "wooden_spear" -> "wooden_sword";
            case "iron_spear" -> "iron_sword";
            case "golden_spear" -> "golden_sword";
            case "diamond_spear" -> "diamond_sword";
            case "heavy_core" -> "iron_block";
            case "mace" -> "trident";
            case "bolt_armor_trim_smithing_template" -> "sentry_armor_trim_smithing_template";
            case "flow_armor_trim_smithing_template" -> "tide_armor_trim_smithing_template";
            case "music_disc_flurry" -> "music_disc_strad";
            case "ominous_bottle" -> "potion";
            default -> null;
        };
        if (equivalent == null) return null;
        var fallback = new ResourceLocation("minecraft", equivalent);
        return present.test(fallback) ? fallback : null;
    }

    private static String description(ResourceLocation key, ResourceLocation replacement) {
        return replacement + ("ominous_bottle".equals(key.getPath()) ? " (Bad Omen I, 100 minutes)" : "");
    }

    static void fill(Container staged, List<IrisLootTable> tables, long seed, BlockPos pos) {
        if (tables.isEmpty()) return;
        var slots = new ItemStack[staged.getContainerSize()];
        int next = 0;
        for (var table : tables) {
            var items = LootDraw.draw(table, seed, pos.getX(), pos.getY(), pos.getZ(),
                    (entry, index, random) -> stack(entry, random));
            for (var item : items) {
                while (!item.isEmpty() && next < slots.length) {
                    slots[next++] = item.split(Math.min(item.getMaxStackSize(), staged.getMaxStackSize()));
                }
            }
        }
        LootDraw.spread(slots, LootDraw.containerRng(seed, pos.getX(), pos.getY(), pos.getZ()),
                new LootDraw.Stacks<ItemStack>() {
                    @Override public int amount(ItemStack stack) { return stack.getCount(); }
                    @Override public ItemStack take(ItemStack stack, int amount) { return stack.split(amount); }
                });
        for (int i = 0; i < slots.length; i++) if (slots[i] != null) staged.setItem(i, slots[i]);
    }

    static ItemStack stack(IrisLoot entry, RNG random) {
        var key = key(entry.getTypeKey());
        var selected = select(key, BuiltInRegistries.ITEM::containsKey);
        var item = selected == null ? null : BuiltInRegistries.ITEM.getOptional(selected).orElse(null);
        if (item == null || item == Items.AIR) {
            IrisLogging.warnOnce("auram-loot-item:" + entry.getTypeKey(), "Unknown Iris loot item " + entry.getTypeKey());
            return null;
        }
        var stack = new ItemStack(item, LootDraw.amount(entry, random));
        boolean replaced = !selected.equals(key);
        if (replaced) {
            IrisLogging.warnOnce("auram-loot-substitute:" + key,
                    "Iris loot item " + key + " unavailable, using " + description(key, selected));
            if ("ominous_bottle".equals(key.getPath())) {
                // Use 1.20.1 Raider's duration at its minimum amplifier, only on drinking.
                PotionUtils.setPotion(stack, Potions.MUNDANE);
                PotionUtils.setCustomEffects(stack, List.of(new MobEffectInstance(MobEffects.BAD_OMEN, 120000, 0)));
                stack.setHoverName(MobEffects.BAD_OMEN.getDisplayName());
            }
        }
        for (var enchant : entry.getEnchantments()) {
            var id = key(enchant.getEnchantment());
            var type = id == null ? null : BuiltInRegistries.ENCHANTMENT.getOptional(id).orElse(null);
            if (type == null) {
                IrisLogging.warnOnce("auram-loot-enchant:" + enchant.getEnchantment(),
                        "Unknown Iris enchantment " + enchant.getEnchantment());
            } else if (replaced && !type.canEnchant(stack)) {
                IrisLogging.warnOnce("auram-loot-incompatible:" + selected + "/" + id,
                        "Skipping incompatible Iris enchantment " + id + " on substitute " + selected);
            } else if (random.nextDouble() < enchant.getChance()) {
                int level = enchant.getLevel(random);
                if (item == Items.ENCHANTED_BOOK) {
                    EnchantedBookItem.addEnchantment(stack, new EnchantmentInstance(type, level));
                } else stack.enchant(type, level);
            }
        }
        if (stack.isDamageableItem()) {
            int max = stack.getMaxDamage();
            double durability = random.d(entry.getMinDurability(), entry.getMaxDurability());
            stack.setDamageValue((int) Math.round(Math.max(0, Math.min(max, (1 - durability) * max))));
        }
        if (entry.getDisplayName() != null) {
            stack.setHoverName(Component.literal(MinecraftLootTable.colored(entry.getDisplayName())));
        }
        if (!entry.getLore().isEmpty()) {
            var lines = new ListTag();
            for (String line : MinecraftLootTable.lore(entry.getLore())) {
                lines.add(StringTag.valueOf(Component.Serializer.toJson(Component.literal(line))));
            }
            stack.getOrCreateTagElement("display").put("Lore", lines);
        }
        return stack;
    }

    private static ResourceLocation key(String name) {
        return name == null ? null : ResourceLocation.tryParse(name.trim().toLowerCase(Locale.ROOT).replace(' ', '_'));
    }
}
