package art.arcane.iris.auram.halls;

import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.ZipInputStream;

/** Standalone state-machine test. Supply a 4024 zip or use the packaged resource. */
public final class HallWaveSmoke {
    private static final UUID A = new UUID(1, 1);
    private static final UUID B = new UUID(2, 3);
    private static final UUID MOB = new UUID(3, 4);
    private static final UUID OTHER = new UUID(4, 5);

    private HallWaveSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Map<String, List<CompoundTag>> profiles = new HashMap<>();
        try (var input = args.length > 0 ? Files.newInputStream(Path.of(args[0]))
                : Objects.requireNonNull(HallWaveSmoke.class.getResourceAsStream("/META-INF/auramiris/overworld-4024.zip"));
             var zip = new ZipInputStream(input)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (!name.startsWith("snippet/object-block-replacer/proving-halls/") || !name.endsWith(".json")
                        || name.endsWith("vault.json")) continue;
                String key = name.substring(name.lastIndexOf('/') + 1, name.length() - 5);
                var snippet = JsonParser.parseString(new String(zip.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                for (var option : snippet.getAsJsonObject("replace").getAsJsonArray("palette")) {
                    var tile = TagParser.parseTag(option.getAsJsonObject().get("tileData").toString());
                    checkRetention(tile);
                    profiles.computeIfAbsent(key, ignored -> new ArrayList<>()).add(tile);
                    var normal = HallWaveConfig.read(tile.getCompound("normal_config"), false);
                    var hard = HallWaveConfig.read(tile.getCompound("ominous_config"), true);
                    check(normal.keys() == 1 && normal.supplies() == 1, key + " implicit ejection");
                    check(hard.keys() == 3 && hard.supplies() == 7, key + " ominous ejection");
                    check(normal.interval() == (key.endsWith("-slow") ? 160 : 20), key + " interval");
                    check(hard.interval() == normal.interval(), key + " hard interval");
                }
            }
        }
        check(profiles.size() == 17 && profiles.values().stream().mapToInt(List::size).sum() == 19, "4024 coverage");
        var slime = HallWaveConfig.read(profiles.get("overgrown-small").get(0).getCompound("ominous_config"), true);
        check(slime.weight() == 4 && slime.pick(0).slimeSize() == 2 && slime.pick(2).slimeSize() == 2
                && slime.pick(3).slimeSize() == 3 && slime.target(1) == 12, "3:1 slime sizes");
        var baby = HallWaveConfig.read(profiles.get("common-small").get(0).getCompound("ominous_config"), true);
        check(baby.pick(0).baby() && baby.pick(0).gear() == HallWaveConfig.Gear.MELEE
                && baby.pick(0).dropChance() == 0, "baby melee equipment");
        var slow = HallWaveConfig.read(profiles.get("overgrown-slow").get(0).getCompound("ominous_config"), true);
        check(slow.pick(0).kind() == HallWaveConfig.Kind.BOGGED && slow.pick(0).gear() == HallWaveConfig.Gear.RANGED
                && slow.target(2) == 8 && slow.capacity(2) == 6, "slow ranged scaling");
        var breeze = profiles.get("breeze").get(0);
        var normal = HallWaveConfig.read(breeze.getCompound("normal_config"), false);
        var hard = HallWaveConfig.read(breeze.getCompound("ominous_config"), true);
        check(normal.target(1) == 2 && normal.capacity(1) == 1 && normal.capacity(3) == 2
                && hard.target(1) == 4 && hard.target(2) == 5, "breeze scaling");
        progression(normal, hard);
        deathTiming(profiles.get("common-melee").get(0));
        invalidData(breeze, normal, hard);
        System.out.println("PASS HallWaveSmoke");
    }

    private static void checkRetention(CompoundTag tile) {
        // engineSmoke17 uses vanilla registries. Exercise the real hall entity with
        // an available carrier type, without initializing Forge deferred registers.
        var pos = new BlockPos(-583, 44, -1058);
        var state = Blocks.SPAWNER.defaultBlockState();
        var entity = new HallSpawnerEntity(BlockEntityType.MOB_SPAWNER, pos, state);
        var stamp = new CompoundTag();
        stamp.putString("block", "irisworldgen:trial_spawner");
        stamp.putLong("pos", pos.asLong());
        var data = new CompoundTag();
        data.put("irisworldgen:generated", stamp);
        var promotion = new CompoundTag();
        promotion.put("ForgeData", data);
        entity.load(promotion);
        var blank = entity.saveWithoutMetadata();
        var missing = tile.copy();
        missing.remove("normal_config");
        check(!entity.applyGeneratedConfig(missing), "missing normal profile");
        var malformed = tile.copy();
        malformed.getCompound("ominous_config").putInt("ticks_between_spawn", 0);
        check(!entity.applyGeneratedConfig(malformed), "rejected second profile");
        var injected = tile.copy();
        var normal = HallWaveConfig.read(tile.getCompound("normal_config"), false);
        injected.put("irisworldgen:wave", new HallWave(normal, false, 7, A, 0).save());
        injected.put("ForgeData", data.copy());
        injected.getCompound("ForgeData").getCompound("irisworldgen:generated").putBoolean("tile", true);
        check(!entity.applyGeneratedConfig(injected) && blank.equals(entity.saveWithoutMetadata()),
                "invalid tile left partial state");

        var payload = tile.copy();
        payload.putString("tooltipData", "foreign");
        payload.putString("ForgeData", "foreign");
        payload.putString("ForgeCaps", "foreign");
        check(entity.applyGeneratedConfig(payload), "valid spawner rejected after retry");
        payload.getCompound("normal_config").remove("spawn_potentials");
        var saved = entity.saveWithoutMetadata();
        var expected = blank.copy();
        expected.put("normal_config", tile.getCompound("normal_config").copy());
        expected.put("ominous_config", tile.getCompound("ominous_config").copy());
        check(expected.equals(saved), "spawner fields lost, aliased or injected");
        var restored = new HallSpawnerEntity(BlockEntityType.MOB_SPAWNER, pos, state);
        restored.load(saved);
        check(!restored.applyGeneratedConfig(tile) && expected.equals(restored.saveWithoutMetadata()),
                "spawner config lost or overwritten after reload");
    }

    private static void progression(HallWaveConfig normal, HallWaveConfig hard) {
        HallWave wave = new HallWave(normal, false, 0, A, 0);
        check(!wave.canSpawn(19) && wave.spawned(MOB, 20) && !wave.canSpawn(40), "delay and live cap");
        wave = HallWave.load(wave.save(), normal, hard);
        check(!wave.ominous && !wave.canSpawn(50) && !wave.killed(OTHER, A, 51)
                && !wave.killed(MOB, B, 52), "reopen and UUID isolation");
        for (int i = 0; i < HallWave.MISSING_POLLS - 1; i++) {
            check(!wave.reconcile(id -> false), "unload grace");
        }
        check(!wave.reconcile(MOB::equals) && !wave.canSpawn(300), "reappeared mob keeps its slot");
        for (int i = 0; i < HallWave.MISSING_POLLS; i++) wave.reconcile(id -> false);
        check(wave.canSpawn(500) && !wave.killed(MOB, A, 500) && !wave.complete(), "no despawn credit");
        check(wave.spawned(OTHER, 500) && wave.killed(OTHER, A, 501) && !wave.killed(OTHER, A, 502)
                && !wave.complete() && !wave.canSpawn(519), "only one kill and interval retained");
        check(wave.join(B) && !wave.join(B), "unique late join");
        check(wave.spawned(MOB, 520) && wave.killed(MOB, B, 521) && !wave.complete(), "extra player raises goal");
        check(!wave.eject(600, (id, key) -> true), "no early rewards");
        check(wave.spawned(OTHER, 600) && wave.killed(OTHER, B, 601) && wave.complete()
                && !wave.join(OTHER) && !wave.canSpawn(700), "roster locked");
        wave = HallWave.load(wave.save(), normal, hard);
        List<Boolean> rolls = new ArrayList<>();
        check(!wave.eject(640, (id, key) -> true), "ejection delay");
        check(!wave.eject(641, (id, key) -> { rolls.add(key); return false; }), "cancelled insertion");
        wave = HallWave.load(wave.save(), normal, hard);
        var delivering = wave;
        check(wave.eject(651, (id, key) -> {
            check(!delivering.eject(651, (other, reward) -> true), "nested ejection rejected");
            return A.equals(id) && rolls.get(0).equals(key);
        }), "same roll after retry");
        wave = HallWave.load(wave.save(), normal, hard);
        check(!wave.eject(652, (id, key) -> true) && wave.eject(671, (id, key) -> B.equals(id)), "resume at B");
        wave = HallWave.load(wave.save(), normal, hard);
        check(wave.cooling() && !wave.ready(670 + HallWave.COOLDOWN) && wave.ready(671 + HallWave.COOLDOWN)
                && !wave.eject(99999, (id, key) -> true), "paid receipt survives reopen");

        boolean keySeen = false;
        boolean suppliesSeen = false;
        for (int seed = 0; seed < 32; seed++) {
            var trial = new HallWave(hard, true, seed, A, 0);
            trial = HallWave.load(trial.save(), normal, hard);
            check(trial.ominous && trial.config == hard, "ominous preserved");
            for (int i = 1; i <= 4; i++) {
                UUID mob = new UUID(0, i);
                check(trial.spawned(mob, 20L * i) && trial.killed(mob, A, 20L * i + 1), "ominous progression");
            }
            List<Boolean> results = new ArrayList<>();
            check(trial.eject(121, (id, key) -> results.add(key)) && trial.cooling(), "ominous reward");
            keySeen |= results.get(0);
            suppliesSeen |= !results.get(0);
        }
        check(keySeen && suppliesSeen, "both weighted reward branches reachable");
    }

    // Replay the Forge 47.4.10 callback order without creating a world. Check which
    // event the actual subscriber observes so the old removal-only hook fails here.
    private static void deathTiming(CompoundTag tile) {
        var normal = HallWaveConfig.read(tile.getCompound("normal_config"), false);
        var hard = HallWaveConfig.read(tile.getCompound("ominous_config"), true);
        var copper = new HallWave(normal, false, 7, A, 0);
        for (int i = 1; i < normal.target(1); i++) {
            UUID zombie = new UUID(10, i);
            check(copper.spawned(zombie, 20L * i) && copper.killed(zombie, A, 20L * i + 1), "copper setup");
        }
        check(copper.spawned(MOB, 120), "final copper zombie");
        var before = copper.save();

        // Old behavior: a save before tickDeath removes the zombie leaves no
        // persisted attacker. At best the slot can be replaced after the grace period.
        var late = HallWave.load(before, normal, hard);
        for (int i = 0; i < HallWave.MISSING_POLLS; i++) late.reconcile(id -> false);
        check(!late.complete() && late.canSpawn(341), "removal-only credit lost on reopen");

        // LivingDeathEvent can still be canceled by another listener. A canceled
        // death never reaches LivingDropsEvent, even if health briefly reached zero.
        check(!observes(LivingDeathEvent.class, false), "credit before death confirmed");
        check(!copper.reconcile(MOB::equals) && !copper.complete() && !copper.eject(200, (id, key) -> true),
                "canceled death leaves the mob outstanding");

        for (boolean suppressDrops : new boolean[]{false, true}) {
            var wave = HallWave.load(before, normal, hard);
            // There is also an empty LivingDropsEvent when doMobLoot is false.
            if (observes(LivingDropsEvent.class, suppressDrops)) {
                check(wave.killed(MOB, A, 121), "confirmed death");
            }
            var duringAnimation = wave.save();
            check(duringAnimation.getInt("kills") == normal.target(1)
                    && duringAnimation.getList("mobs", Tag.TAG_INT_ARRAY).isEmpty(),
                    "kill must be durable before the first death tick");
            check(!wave.killed(MOB, A, 122), "duplicate drops event");
            var reopened = HallWave.load(duringAnimation, normal, hard);
            // Neither the attacker nor the corpse is available after restart.
            check(reopened.complete() && !reopened.canSpawn(341) && !reopened.killed(MOB, A, 141),
                    "no replacement or duplicate after reload");
            check(!reopened.eject(160, (id, key) -> true)
                    && reopened.eject(161, (id, key) -> A.equals(id))
                    && !reopened.eject(181, (id, key) -> true), "one award without a live killer at removal");
        }
        check(!observes(EntityLeaveLevelEvent.class, false), "despawn must never award credit");
    }

    private static boolean observes(Class<?> event, boolean canceled) {
        for (var method : HallSpawnerEntity.class.getDeclaredMethods()) {
            var listener = method.getAnnotation(SubscribeEvent.class);
            if (listener != null && method.getParameterCount() == 1 && method.getParameterTypes()[0] == event
                    && (!canceled || listener.receiveCanceled())) return true;
        }
        return false;
    }

    private static void invalidData(CompoundTag breeze, HallWaveConfig normal, HallWaveConfig hard) {
        var wave = new HallWave(normal, false, 0, A, 0);
        check(wave.spawned(MOB, 20), "fixture");
        var duplicate = wave.save();
        duplicate.getList("players", Tag.TAG_INT_ARRAY).add(NbtUtils.createUUID(A));
        reject(() -> HallWave.load(duplicate, normal, hard));
        var forged = wave.save();
        forged.putInt("paid", 1);
        reject(() -> HallWave.load(forged, normal, hard));
        var invalid = wave.save();
        invalid.putString("mobs", "unknown");
        reject(() -> HallWave.load(invalid, normal, hard));
        var profile = breeze.getCompound("normal_config").copy();
        profile.getList("spawn_potentials", Tag.TAG_COMPOUND).getCompound(0)
                .getCompound("data").getCompound("entity").putString("id", "minecraft:wither");
        reject(() -> HallWaveConfig.read(profile, false));
        reject(() -> HallWaveConfig.read(new CompoundTag(), true));
        var weighted = breeze.getCompound("ominous_config").copy();
        weighted.getList("loot_tables_to_eject", Tag.TAG_COMPOUND).getCompound(0).putInt("weight", 9);
        check(HallWaveConfig.read(weighted, true).keys() == 9, "authored weight wins");
    }

    private static void reject(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("invalid data accepted");
    }

    private static void check(boolean result, String detail) {
        if (!result) throw new AssertionError(detail);
    }
}
