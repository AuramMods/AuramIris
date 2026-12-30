package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.validation.CompatAction;
import art.arcane.iris.world.entity.IrisEnchantment;
import art.arcane.iris.world.loot.IrisLoot;
import art.arcane.iris.world.loot.IrisLootTable;
import art.arcane.iris.world.loot.LootDraw;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;

import java.nio.file.Files;
import java.util.List;

/** Mapped 1.20.1 smoke main using the packaged halls-adapted 4024 resources. */
public final class ForgeLootCompatibilitySmoke {
    private ForgeLootCompatibilitySmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var root = Files.createTempDirectory("iris-loot-compat-");
        try (var platform = ForgePlatform.bind(root.resolve("iris"), AuramEngineSmoke.vanillaRegistries(),
                Thread.currentThread())) {
            var data = IrisData.openRuntime(OverworldPack.install(platform.packsFolder().toPath()).toFile());
            try {
                ForgeIrisLoot.install(data);
                registryWinners();
                verifyGate(data);
                verifyCaptain(data);
                verifyStacks();
            } finally {
                data.close();
            }
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeLootCompatibilitySmoke");
    }

    private static void registryWinners() {
        var nativeKey = new ResourceLocation("minecraft", "ominous_bottle");
        var custom = new ResourceLocation("fixture", "ominous_bottle");
        var key = new ResourceLocation("irisworldgen", "trial_key");
        require(nativeKey.equals(ForgeIrisLoot.select(nativeKey, id -> true)), "ignored live vanilla registration");
        require(custom.equals(ForgeIrisLoot.select(custom, id -> true)), "ignored live mod registration");
        require(key.equals(ForgeIrisLoot.select(key, id -> true)), "replaced a hall key");
        require(ForgeIrisLoot.select(nativeKey, id -> false) == null, "absent substitute");
        require(ForgeIrisLoot.select(custom, id -> !custom.equals(id)) == null, "cross-namespace substitution");
        require(ForgeIrisLoot.select(key, id -> !key.equals(id)) == null, "invented missing hall key");
        var unknown = new ResourceLocation("minecraft", "fixture_unknown");
        require(ForgeIrisLoot.select(unknown, id -> !unknown.equals(id)) == null, "invented unknown item");
    }

    private static void verifyGate(IrisData data) {
        var tools = data.getLootLoader().load("global-tools");
        require(tools != null && !tools.isCompatExcluded() && tools.getLoot().size() == 44, "filtered tool rows");
        require(tools.getLoot().stream().anyMatch(row -> "copper_spear".equals(row.getTypeKey())),
                "authored key lost during compatibility check");
        var unsupported = data.getGson().fromJson(
                "{\"loot\":[{\"type\":\"fixture:ice_ball\"}]}", IrisLootTable.class);
        unsupported.setLoader(data);
        unsupported.setLoadKey("fixture/unsupported");
        data.preprocessObject(unsupported);
        require(unsupported.isCompatExcluded() && unsupported.getLoot().isEmpty(), "bypassed normal compatibility");
    }

    private static void verifyCaptain(IrisData data) {
        var captain = data.getLootLoader().load("raiders/captain-drop");
        require(captain != null && !captain.isCompatExcluded() && captain.getLoot().size() == 1, "empty captain drop");
        require("ominous_bottle".equals(captain.getLoot().get(0).getTypeKey()), "captain source changed");
        var items = new SimpleContainer(27);
        ForgeIrisLoot.fill(items, List.of(captain), 104729L, new BlockPos(-33, 64, 16));
        var key = new ResourceLocation("minecraft", "ominous_bottle");
        var nativeBottle = BuiltInRegistries.ITEM.getOptional(key);
        int count = 0;
        for (int i = 0; i < items.getContainerSize(); i++) {
            var stack = items.getItem(i);
            if (stack.isEmpty()) continue;
            count += stack.getCount();
            if (nativeBottle.isPresent()) {
                require(stack.is(nativeBottle.get()), "native bottle lost");
                continue;
            }
            require(captain.getCompat().reasons().stream().anyMatch(f -> f.action() == CompatAction.SUBSTITUTED
                    && f.key().equals(key.toString())), "unreported captain substitution");
            var saved = ItemStack.of(stack.save(new CompoundTag()));
            var effects = PotionUtils.getMobEffects(saved);
            require(saved.is(Items.POTION) && effects.size() == 1 && effects.get(0).getEffect() == MobEffects.BAD_OMEN
                    && effects.get(0).getAmplifier() == 0 && effects.get(0).getDuration() == 120000,
                    "saved potion lost native Bad Omen I");
        }
        require(count == 1, "captain drop quantity");
    }

    private static void verifyStacks() {
        var random = LootDraw.containerRng(104729L, -1, 65, 16);
        var ice = ForgeIrisLoot.stack(new IrisLoot().setType("ice_ball").setMinAmount(8).setMaxAmount(8), random);
        var iceItem = BuiltInRegistries.ITEM.getOptional(new ResourceLocation("minecraft", "ice_ball"));
        require(ice != null && ice.is(iceItem.orElse(Items.SNOWBALL)) && ice.getCount() == 8, "lost amount");
        var tool = new IrisLoot().setType("minecraft:copper_pickaxe").setMinAmount(1).setMaxAmount(1);
        tool.getEnchantments().add(new IrisEnchantment().setEnchantment("unbreaking").setChance(1));
        tool.getEnchantments().add(new IrisEnchantment().setEnchantment("quick_charge").setChance(1));
        var result = ForgeIrisLoot.stack(tool, random);
        var toolItem = BuiltInRegistries.ITEM.getOptional(new ResourceLocation("minecraft", "copper_pickaxe"));
        require(result != null && result.is(toolItem.orElse(Items.STONE_PICKAXE)), "wrong tool");
        if (toolItem.isEmpty()) {
            require(EnchantmentHelper.getItemEnchantmentLevel(Enchantments.UNBREAKING, result) == 1
                    && EnchantmentHelper.getItemEnchantmentLevel(Enchantments.QUICK_CHARGE, result) == 0,
                    "substitute enchantment filter");
        }
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
