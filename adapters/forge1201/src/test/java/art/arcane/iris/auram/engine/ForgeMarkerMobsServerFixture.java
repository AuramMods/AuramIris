package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.item.Items;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.MobSpawnEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Explicit fixture for an isolated non-peaceful Forge server with 3x3 loaded chunks at each site. */
public final class ForgeMarkerMobsServerFixture {
    private ForgeMarkerMobsServerFixture() {}

    public static void verify(ServerLevel level, IrisData gameplay, BlockPos land, BlockPos water) {
        villagerNames(level, gameplay, land);
        attempt(level, gameplay, "raiders/captain", land, Outcome.INSERT, mob -> {
            check(mob.getType() == EntityType.VINDICATOR, "captain type");
            check("Raider Captain".equals(mob.getCustomName().getString()), "captain name");
            check(mob.getMainHandItem().is(Items.IRON_AXE), "captain axe");
            check(mob.getItemBySlot(EquipmentSlot.HEAD).is(Items.BLACK_BANNER), "captain banner");
        });
        attempt(level, gameplay, "mansion/master", land, Outcome.VETO, mob -> {
            check(mob.getType() == EntityType.EVOKER, "master type");
            var health = mob.getAttribute(Attributes.MAX_HEALTH);
            check(health != null && health.getModifiers().stream().anyMatch(modifier ->
                    modifier.getName().equals("iris:age_2") && modifier.getAmount() == 36
                            && modifier.getOperation() == AttributeModifier.Operation.ADDITION), "master health");
        });
        attempt(level, gameplay, "pyramids/king", land, Outcome.CANCEL, mob -> {
            check(mob.getType() == EntityType.HUSK && mob.getMainHandItem().is(Items.GOLDEN_AXE), "king");
            check(mob.getItemBySlot(EquipmentSlot.CHEST).is(Items.GOLDEN_CHESTPLATE), "king armor");
        });
        attempt(level, gameplay, "buildings/child", land, Outcome.VETO, mob ->
                check(mob.getType() == EntityType.VILLAGER && mob.isBaby(), "child"));
        attempt(level, gameplay, "pagoda/koi", water, Outcome.VETO, mob ->
                check(mob.getType() == EntityType.TROPICAL_FISH, "koi"));
    }

    private static void villagerNames(ServerLevel level, IrisData gameplay, BlockPos land) {
        attempt(level, gameplay, "buildings/villager", land, Outcome.VETO, mob -> {
            var villager = (Villager) mob;
            check(!villager.hasCustomName(), "blank name replaced native title");
            villager.setVillagerData(villager.getVillagerData().setProfession(VillagerProfession.FARMER));
            check(villager.getName().getContents() instanceof TranslatableContents title
                    && "entity.minecraft.villager.farmer".equals(title.getKey()), "lost localized farmer title");
        });

        var listenerName = Component.literal("Market keeper");
        Consumer<MobSpawnEvent.FinalizeSpawn> listener = event -> {
            var mob = event.getEntity();
            if (event.getLevel() != level || !(mob instanceof Villager) || !land.equals(mob.blockPosition())) return;
            mob.setCustomName(listenerName);
            mob.setCustomNameVisible(true);
        };
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, MobSpawnEvent.FinalizeSpawn.class, listener);
        try {
            attempt(level, gameplay, "buildings/villager", land, Outcome.VETO, mob -> {
                check(listenerName.equals(mob.getCustomName()), "listener name overwritten");
                check(mob.isCustomNameVisible(), "listener visibility overwritten");
            });
        } finally {
            MinecraftForge.EVENT_BUS.unregister(listener);
        }
    }

    private enum Outcome { INSERT, VETO, CANCEL }

    private static void attempt(ServerLevel level, IrisData data, String key, BlockPos pos,
                                Outcome outcome, Consumer<Mob> inspect) {
        var definition = data.getEntityLoader().load(key);
        var seen = new AtomicReference<Mob>();
        try {
            boolean inserted = ForgeMarkerMobs.spawn(level, pos, definition, EntitySpawnSeed.entity(104729L, 0), mob -> {
                check(seen.compareAndSet(null, mob), "duplicate callback");
                check(!mob.isAddedToWorld() && level.getEntity(mob.getUUID()) == null, "already inserted");
                check(mob.getSpawnType() == MobSpawnType.NATURAL && mob.isPersistenceRequired(), "init or persistence");
                check(mob.getX() == pos.getX() + 0.5 && mob.getZ() == pos.getZ() + 0.5
                        && mob.getY() == pos.getY() + (definition.getSurface().isFluid() ? 0.5 : 0), "position");
                inspect.accept(mob);
                if (outcome == Outcome.CANCEL) mob.setSpawnCancelled(true);
                return outcome != Outcome.VETO;
            });
            Mob mob = seen.get();
            check(mob != null && inserted == (outcome == Outcome.INSERT), key + " result");
            check(mob.isAddedToWorld() == inserted, key + " native addition");
            check(level.getEntity(mob.getUUID()) == (inserted ? mob : null), key + " UUID");
        } finally {
            Mob mob = seen.get();
            if (mob != null && mob.isAddedToWorld()) mob.discard();
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
