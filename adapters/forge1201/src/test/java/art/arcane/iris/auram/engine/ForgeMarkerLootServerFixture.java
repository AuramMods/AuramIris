package art.arcane.iris.auram.engine;

import art.arcane.iris.spi.IrisPlatforms;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.level.GameRules;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Explicit disposable-server check. Supply a real, loaded Iris marker captain after a save/reopen.
 * Kills that mob and observes the native drops. Use a fresh captain for each doMobLoot setting.
 */
public final class ForgeMarkerLootServerFixture {
    private ForgeMarkerLootServerFixture() {}

    public static void verify(ServerLevel level, Mob captain) {
        require(level.getServer().isSameThread() && level == level.getServer().overworld(), "server owner");
        var platform = (ForgePlatform) IrisPlatforms.getOrNull();
        var session = ((ForgeTasks) platform.scheduler()).markerLoot();
        require(session != null && session.current(level), "live session");
        var engine = session.engine();
        var ledger = MarkerLootClaims.forLevel(level);
        var receipt = captain.getPersistentData().getCompound("irisworldgen:marker_loot").copy();
        var type = EntityType.getKey(captain.getType());
        var pack = engine.getData().generationPackFingerprint();
        long seed = engine.getSeedManager().getLoot();
        var uuid = captain.getUUID();
        var claim = ledger.pending(uuid, type, receipt, pack, seed);
        require(claim != null && "raiders/captain".equals(claim.definition()) && captain.isAlive()
                && level.getEntity(uuid) == captain && captain.getType() == EntityType.VINDICATOR
                && "irisworldgen:entities/authored_marker".equals(captain.getLootTable().toString()),
                "expected a genuine unspent Iris captain");
        boolean enabled = level.getGameRules().getBoolean(GameRules.RULE_DOMOBLOOT);
        var observed = new ArrayList<List<ItemStack>>();
        Consumer<LivingDropsEvent> observer = event -> {
            if (event.getEntity() == captain) {
                observed.add(event.getDrops().stream().map(item -> item.getItem().copy()).toList());
            }
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, LivingDropsEvent.class, observer);
        try {
            captain.setHealth(0);
            captain.die(captain.damageSources().generic());
        } finally {
            MinecraftForge.EVENT_BUS.unregister(observer);
        }
        require(observed.size() == 1, "death cancelled or duplicate drop event");
        require((ledger.pending(uuid, type, receipt, pack, seed) == null) == enabled, "claim state");
        int count = observed.get(0).stream().filter(ForgeMarkerLootServerFixture::bottle)
                .mapToInt(ItemStack::getCount).sum();
        require(count == (enabled ? 1 : 0), "unexpected post-modifier captain drops " + observed);
    }

    private static boolean bottle(ItemStack stack) {
        var bottle = BuiltInRegistries.ITEM.getOptional(new ResourceLocation("minecraft", "ominous_bottle"));
        if (bottle.isPresent()) return stack.is(bottle.get());
        return stack.is(Items.POTION) && PotionUtils.getMobEffects(stack).stream().anyMatch(effect ->
                effect.getEffect() == MobEffects.BAD_OMEN && effect.getDuration() == 120000 && effect.getAmplifier() == 0);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
