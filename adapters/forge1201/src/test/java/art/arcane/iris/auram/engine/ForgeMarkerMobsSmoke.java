package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.pack.validation.CompatAction;
import art.arcane.iris.world.entity.EntitySpawnSeed;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.loot.IrisLoot;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Standalone mapped smoke using the shipped 4024 pack, with no server or event registration. */
public final class ForgeMarkerMobsSmoke {
    private ForgeMarkerMobsSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var root = Files.createTempDirectory("iris-marker-mobs-");
        try (var platform = ForgePlatform.bind(root.resolve("iris"), AuramEngineSmoke.vanillaRegistries(),
                Thread.currentThread())) {
            var data = IrisData.openRuntime(OverworldPack.install(platform.packsFolder().toPath()).toFile());
            try {
                var original = data.getGson();
                ForgeIrisLoot.install(data);
                check(original.fromJson("{}", IrisEntity.class).getClass() == IrisEntity.class, "shared Gson changed");
                roster(data);
                settings(data);
            } finally {
                data.close();
            }
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeMarkerMobsSmoke");
    }

    private static void roster(IrisData data) {
        var keys = new HashSet<String>();
        var markers = data.getMarkerLoader().getPossibleKeys();
        int initial = 0;
        int repeat = 0;
        for (String key : markers) {
            var marker = data.getMarkerLoader().load(key);
            check(marker != null && !marker.isCompatExcluded(), key);
            for (String id : marker.getSpawners()) {
                var spawner = data.getSpawnerLoader().load(id);
                check(spawner != null && !spawner.isCompatExcluded(), id);
                initial += spawner.getInitialSpawns().size();
                repeat += spawner.getSpawns().size();
                spawner.getInitialSpawns().forEach(entry -> keys.add(entry.getEntity()));
                spawner.getSpawns().forEach(entry -> keys.add(entry.getEntity()));
            }
        }
        check(markers.length == 78 && initial == 100 && repeat == 7 && keys.size() == 96, "marker pools");
        var types = new HashSet<EntityType<?>>();
        var names = new HashMap<String, String>();
        int persistent = 0, babies = 0, water = 0, slots = 0, rewards = 0;
        for (String key : keys) {
            var mob = data.getEntityLoader().load(key);
            check(mob instanceof ForgeMarkerDefinition && !mob.isCompatExcluded(), key);
            var type = ForgeMarkerMobs.type(mob.getType());
            check(type != null && type.canSerialize(), mob.getType());
            check(ForgeMarkerMobs.reason(mob.getReason()) == MobSpawnType.NATURAL, key);
            types.add(type);
            if (mob.isKeepEntity()) persistent++;
            if (mob.isBaby()) babies++;
            if (mob.getSurface().isFluid()) water++;
            var name = ForgeMarkerMobs.authoredName(mob.getCustomName());
            if (name != null) names.put(key, name.getString());
            if (!mob.getLoot().getTables().isEmpty()) rewards++;
            for (var slot : new IrisLoot[]{mob.getHelmet(), mob.getChestplate(), mob.getLeggings(),
                    mob.getBoots(), mob.getMainHand(), mob.getOffHand()}) {
                if (slot == null) continue;
                slots++;
                var stack = ForgeIrisLoot.stack(slot, EntitySpawnSeed.entity(104729L, 0));
                check(stack != null && !stack.isEmpty(), key + " / " + slot.getTypeKey());
            }
        }
        check(types.size() == 35 && persistent == 93 && babies == 3 && water == 4, "mob defaults");
        check(slots == 56 && rewards == 3, "equipment or loot lost");
        check(names.equals(Map.of(
                "deep/catacomb-organist", "The Organist",
                "deep/clay-emperor", "The Clay Emperor",
                "deep/goblin-chief", "The Goblin Chief",
                "deep/mushroom-king", "The Mushroom King",
                "deep/sultan", "The Drowned Sultan",
                "deep/troll", "The Troll",
                "mansion/master", "Master of the House",
                "pyramids/king", "The Buried King",
                "raiders/captain", "Raider Captain")), "unexpected marker names " + names);
    }

    private static void settings(IrisData data) {
        check(ForgeMarkerMobs.authoredName(null) == null && ForgeMarkerMobs.authoredName("") == null
                && ForgeMarkerMobs.authoredName(" \t\n\u2003") == null, "blank custom name");
        check(" \u00a7aKeeper ".equals(ForgeMarkerMobs.authoredName(" &AKeeper ").getString()), "colored name");
        check(ForgeMarkerMobs.type(" VINDICATOR ") == EntityType.VINDICATOR, "vanilla normalization");
        check(ForgeMarkerMobs.type("fixture:vindicator") == null, "cross-namespace fallback");
        check(ForgeMarkerMobs.type("bad key") == null, "invalid type");
        check(ForgeMarkerMobs.allowedInPeaceful(EntityType.CAT)
                && !ForgeMarkerMobs.allowedInPeaceful(EntityType.VINDICATOR), "peaceful");
        check(ForgeMarkerMobs.reason("CHUNK_GEN") == MobSpawnType.CHUNK_GENERATION
                && ForgeMarkerMobs.reason("command") == MobSpawnType.COMMAND, "spawn reason");
        check(ForgeMarkerMobs.attribute("minecraft:max_health") == Attributes.MAX_HEALTH, "max health alias");
        check(ForgeMarkerMobs.attribute("fixture:max_health") == null, "foreign health alias");
        check(ForgeMarkerMobs.attribute("minecraft:scale") == null, "invented vanilla scale");

        var captain = data.getEntityLoader().load("raiders/captain");
        check("Raider Captain".equals(captain.getCustomName()), "captain name");
        gear(captain.getHelmet(), "black_banner", Items.BLACK_BANNER);
        gear(captain.getMainHand(), "iron_axe", Items.IRON_AXE);
        gear(data.getEntityLoader().load("deep/clay-soldier").getMainHand(), "iron_spear", Items.IRON_SWORD);
        gear(data.getEntityLoader().load("jungle-pyramids/guard").getMainHand(), "wooden_spear", Items.WOODEN_SWORD);
        var guard = data.getEntityLoader().load("sunken-ruins/drowned-guard");
        var armor = guard.getChestplate();
        check(armor != null && armor.getRarity() == 2, "lost copper armor rarity");
        gear(armor, "copper_chestplate", Items.CHAINMAIL_CHESTPLATE);
        check(guard.getCompat().reasons().stream().anyMatch(f -> f.action() == CompatAction.SUBSTITUTED
                && f.key().equals("minecraft:copper_chestplate")), "unreported substitution");

        var missing = data.getGson().fromJson("""
                {"type":"minecraft:husk","mainHand":{"type":"fixture:iron_spear"}}
                """, IrisEntity.class);
        missing.setLoader(data);
        missing.setLoadKey("fixture/unsupported");
        data.preprocessObject(missing);
        check(!missing.isCompatExcluded() && missing.getMainHand() == null, "bypassed normal equipment gate");
    }

    private static void gear(IrisLoot gear, String name, Item fallback) {
        check(gear != null && name.equals(gear.getTypeKey()), "lost authored " + name);
        var item = BuiltInRegistries.ITEM.getOptional(new ResourceLocation("minecraft", name)).orElse(fallback);
        int hits = 0;
        for (int ordinal = 0; ordinal < 32; ordinal++) {
            var expected = EntitySpawnSeed.entity(104729L, ordinal);
            boolean selected = gear.getRarity() == 1 || expected.nextInt(gear.getRarity()) == 0;
            var stack = ForgeMarkerMobs.equipment(gear, EntitySpawnSeed.entity(104729L, ordinal));
            check(selected ? stack != null && stack.is(item) : stack == null, "rarity or item mismatch " + name);
            if (selected) hits++;
        }
        check(hits > 0 && (gear.getRarity() == 1 || hits < 32), "missing rarity branch " + name);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
