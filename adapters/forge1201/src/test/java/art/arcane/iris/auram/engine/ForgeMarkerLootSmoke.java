package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.world.loot.LootDraw;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;

/** Mapped fixture for the real pack loader, saved ownership and base-table draw, without a running level. */
public final class ForgeMarkerLootSmoke {
    private static final long SEED = 0x5678abcd1234L;
    private static final ResourceLocation VINDICATOR = new ResourceLocation("minecraft", "vindicator");

    private ForgeMarkerLootSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var root = Files.createTempDirectory("iris-marker-loot-");
        try (var platform = ForgePlatform.bind(root.resolve("iris"), AuramEngineSmoke.vanillaRegistries(),
                Thread.currentThread())) {
            var data = IrisData.openRuntime(OverworldPack.install(platform.packsFolder().toPath()).toFile());
            try {
                ForgeIrisLoot.install(data);
                require(ForgeMarkerLoot.declared(data, "mansion/vindicator", VINDICATOR).isEmpty(),
                        "ordinary vindicator assigned death loot");
                require(ForgeMarkerLoot.declared(data, "mansion/master", VINDICATOR) == null,
                        "wrong entity accepted");
                checkClaims(data);
                checkDraws(data, "raiders/captain", VINDICATOR, "raiders/captain-drop");
                checkDraws(data, "mansion/master", new ResourceLocation("minecraft", "evoker"), "mansion/master");
                checkDraws(data, "pyramids/king", new ResourceLocation("minecraft", "husk"), "pyramids/king");
            } finally {
                data.close();
            }
        } finally {
            AtomicDirectoryPublisher.deleteTree(root);
        }
        System.out.println("PASS ForgeMarkerLootSmoke");
    }

    private static void checkClaims(IrisData data) throws IOException {
        String pack = data.generationPackFingerprint();
        var marker = new BlockPos(-97, -12, 31);
        var mob = UUID.randomUUID();
        var claim = captain(mob, marker, 0, pack);
        var ledger = new MarkerLootClaims();
        var receipt = ledger.reserve(claim);
        require(receipt != null && ledger.isDirty(), "reservation was not durable");
        require(ledger.reserve(captain(UUID.randomUUID(), marker, 0, pack)) == null, "duplicate site");
        require(ledger.reserve(captain(mob, marker.east(), 0, pack)) == null, "duplicate UUID");
        require(ledger.reserve(captain(UUID.randomUUID(), marker, 1, pack)) != null, "distinct group ordinal");
        var other = new MarkerLootClaims();
        require(other.reserve(claim) != null, "foreign save setup");
        require(ForgeMarkerLoot.redeem(data, SEED, other, mob, VINDICATOR, receipt).isEmpty(), "foreign save");

        var reloaded = reload(ledger);
        require(reloaded.reserve(captain(UUID.randomUUID(), marker, 0, pack)) == null, "lost site on reboot");
        var copy = roundTrip(receipt);
        copy.putLong("Spawn", BlockPos.ZERO.asLong());
        require(ForgeMarkerLoot.redeem(data, SEED, reloaded, mob, VINDICATOR, copy).isEmpty(), "edited spawn");
        copy = roundTrip(receipt);
        copy.remove("Ordinal");
        require(ForgeMarkerLoot.redeem(data, SEED, reloaded, mob, VINDICATOR, copy).isEmpty(), "missing ordinal");
        require(ForgeMarkerLoot.redeem(data, SEED, reloaded, UUID.randomUUID(), VINDICATOR, receipt).isEmpty(),
                "copied mob tag");
        require(ForgeMarkerLoot.redeem(data, SEED, reloaded, mob, new ResourceLocation("minecraft", "evoker"),
                receipt).isEmpty(), "wrong type");
        require(ForgeMarkerLoot.redeem(data, SEED + 1, reloaded, mob, VINDICATOR, receipt).isEmpty(), "wrong seed");
        require(reloaded.pending(mob, VINDICATOR, receipt, pack + "changed", SEED) == null, "wrong snapshot");
        require(!reloaded.isDirty(), "failed validation consumed a claim");
        verifyCaptain(ForgeMarkerLoot.redeem(data, SEED, reloaded, mob, VINDICATOR, roundTrip(receipt)));
        require(reloaded.isDirty(), "missing spent update");
        require(ForgeMarkerLoot.redeem(data, SEED, reloaded, mob, VINDICATOR, receipt).isEmpty(), "repeat payout");
        var rebooted = reload(reloaded);
        require(ForgeMarkerLoot.redeem(data, SEED, rebooted, mob, VINDICATOR, receipt).isEmpty(), "reboot payout");
        require(rebooted.reserve(captain(UUID.randomUUID(), marker, 0, pack)) == null, "reboot respawn");
        var stale = new MarkerLootClaims.Claim(UUID.randomUUID(), VINDICATOR, "raiders/captain", marker.west(),
                marker.above(), 0, pack, SEED, List.of("raiders/captain"));
        var chest = rebooted.reserve(stale);
        require(chest != null && ForgeMarkerLoot.redeem(data, SEED, rebooted, stale.mob(), VINDICATOR, chest)
                .isEmpty(), "chest substituted for death table");

        var broken = reloaded.save(new CompoundTag());
        broken.getList("Claims", Tag.TAG_COMPOUND).getCompound(0).remove("Spent");
        var disabled = MarkerLootClaims.load(broken);
        require(disabled.reserve(captain(UUID.randomUUID(), marker.west(), 0, pack)) == null,
                "damaged ledger replaced by empty data");
    }

    private static MarkerLootClaims.Claim captain(UUID mob, BlockPos marker, int ordinal, String pack) {
        return new MarkerLootClaims.Claim(mob, VINDICATOR, "raiders/captain", marker, marker.above(), ordinal,
                pack, SEED, List.of("raiders/captain-drop"));
    }

    private static void checkDraws(IrisData data, String definition, ResourceLocation type, String key) {
        var keys = ForgeMarkerLoot.declared(data, definition, type);
        require(List.of(key).equals(keys), "wrong pack binding " + definition);
        var table = data.getLootLoader().load(key);
        var ledger = new MarkerLootClaims();
        int produced = 0;
        for (int i = 0; i < 16; i++) {
            var mob = UUID.randomUUID();
            var marker = new BlockPos(-47 + i * 16, 64, 9);
            var spawn = marker.above().east();
            var claim = new MarkerLootClaims.Claim(mob, type, definition, marker, spawn, 0,
                    data.generationPackFingerprint(), SEED, keys);
            var receipt = ledger.reserve(claim);
            var actual = ForgeMarkerLoot.redeem(data, SEED, ledger, mob, type, receipt);
            var expected = LootDraw.draw(table, SEED, spawn.getX(), spawn.getY(), spawn.getZ(),
                    (entry, index, rng) -> ForgeIrisLoot.stack(entry, rng));
            require(expected.size() == actual.size(), "wrong pick count for " + definition);
            for (int j = 0; j < actual.size(); j++) {
                require(expected.get(j).save(new CompoundTag()).equals(actual.get(j).save(new CompoundTag())),
                        "wrong seeded item for " + definition);
            }
            if (type.equals(VINDICATOR)) verifyCaptain(actual);
            produced += actual.size();
        }
        require(produced > 0, "empty pack reward " + definition);
    }

    private static void verifyCaptain(List<ItemStack> items) {
        require(items.size() == 1 && items.get(0).getCount() == 1, "captain quantity");
        var item = ItemStack.of(items.get(0).save(new CompoundTag()));
        var bottle = BuiltInRegistries.ITEM.getOptional(new ResourceLocation("minecraft", "ominous_bottle"));
        if (bottle.isPresent()) {
            require(item.is(bottle.get()), "native bottle unavailable");
        } else {
            var effects = PotionUtils.getMobEffects(item);
            require(item.is(Items.POTION) && effects.size() == 1 && effects.get(0).getEffect() == MobEffects.BAD_OMEN
                    && effects.get(0).getAmplifier() == 0 && effects.get(0).getDuration() == 120000, "Bad Omen I");
        }
    }

    private static MarkerLootClaims reload(MarkerLootClaims ledger) throws IOException {
        return MarkerLootClaims.load(roundTrip(ledger.save(new CompoundTag())));
    }

    private static CompoundTag roundTrip(CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, bytes);
        return NbtIo.readCompressed(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
