package art.arcane.iris.auram.engine;

import art.arcane.iris.spi.IrisLogging;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Owner-thread ledger for one-shot marker drops. Only the save can authorize a receipt. */
final class MarkerLootClaims extends SavedData {
    private static final String FILE = "irisworldgen_marker_loot";
    private static final int VERSION = 1;
    private final UUID save;
    private final Map<UUID, Claim> byMob = new HashMap<>();
    private final Set<Site> occupied = new HashSet<>();
    private final Set<UUID> spent = new HashSet<>();

    private record Site(long marker, int ordinal) {}

    record Claim(UUID mob, ResourceLocation type, String definition, BlockPos marker, BlockPos spawn,
                 int ordinal, String pack, long lootSeed, List<String> tables) {
        Claim {
            marker = marker.immutable();
            spawn = spawn.immutable();
            tables = List.copyOf(tables);
            if (mob == null || type == null || definition.isBlank() || ordinal < 0 || pack.isBlank()
                    || tables.isEmpty() || tables.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("Incomplete Iris marker loot claim");
            }
        }

        private Site site() {
            return new Site(marker.asLong(), ordinal);
        }

        private CompoundTag encode() {
            var tag = new CompoundTag();
            tag.putUUID("Mob", mob);
            tag.putString("Type", type.toString());
            tag.putString("Definition", definition);
            tag.putLong("Marker", marker.asLong());
            tag.putLong("Spawn", spawn.asLong());
            tag.putInt("Ordinal", ordinal);
            tag.putString("Pack", pack);
            tag.putLong("LootSeed", lootSeed);
            var keys = new ListTag();
            for (String key : tables) keys.add(StringTag.valueOf(key));
            tag.put("Tables", keys);
            return tag;
        }

        private static Claim decode(CompoundTag tag) {
            List<String> keys = new ArrayList<>();
            for (Tag key : tag.getList("Tables", Tag.TAG_STRING)) keys.add(key.getAsString());
            return new Claim(tag.getUUID("Mob"), ResourceLocation.tryParse(tag.getString("Type")),
                    tag.getString("Definition"), BlockPos.of(tag.getLong("Marker")), BlockPos.of(tag.getLong("Spawn")),
                    tag.getInt("Ordinal"), tag.getString("Pack"), tag.getLong("LootSeed"), keys);
        }
    }

    MarkerLootClaims() {
        this(UUID.randomUUID());
    }

    private MarkerLootClaims(UUID save) {
        this.save = save;
    }

    static MarkerLootClaims forLevel(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(tag -> {
            var claims = load(tag);
            if (claims.save == null) IrisLogging.warn("Disabling Iris marker loot for damaged ledger " + FILE);
            return claims;
        }, MarkerLootClaims::new, FILE);
    }

    private boolean index(Claim claim) {
        if (save == null || byMob.containsKey(claim.mob()) || !occupied.add(claim.site())) return false;
        byMob.put(claim.mob(), claim);
        return true;
    }

    // A cancelled insertion is terminal too. Never free the ordinal on an ambiguous native result.
    CompoundTag reserve(Claim claim) {
        if (!index(claim)) return null;
        setDirty();
        return receipt(claim);
    }

    private CompoundTag receipt(Claim claim) {
        var tag = claim.encode();
        tag.putInt("Version", VERSION);
        tag.putUUID("Save", save);
        return tag;
    }

    Claim pending(UUID mob, ResourceLocation type, CompoundTag receipt, String pack, long lootSeed) {
        Claim claim = byMob.get(mob);
        if (save == null || claim == null || spent.contains(mob) || !claim.type().equals(type)
                || claim.lootSeed() != lootSeed || !claim.pack().equals(pack)
                || !receipt(claim).equals(receipt)) return null;
        return claim;
    }

    boolean consume(Claim claim) {
        if (claim == null || byMob.get(claim.mob()) != claim || !spent.add(claim.mob())) return false;
        setDirty();
        return true;
    }

    private static CompoundTag row(Claim claim, boolean consumed) {
        var row = claim.encode();
        row.putBoolean("Spent", consumed);
        return row;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        tag.putInt("Version", VERSION);
        tag.putUUID("Save", save);
        var rows = new ListTag();
        byMob.forEach((uuid, claim) -> rows.add(row(claim, spent.contains(uuid))));
        tag.put("Claims", rows);
        return tag;
    }

    static MarkerLootClaims load(CompoundTag tag) {
        try {
            if (tag.getInt("Version") != VERSION || !tag.hasUUID("Save")
                    || !(tag.get("Claims") instanceof ListTag rows)) {
                throw new IllegalArgumentException("Unknown Iris marker ledger format");
            }
            var ledger = new MarkerLootClaims(tag.getUUID("Save"));
            for (Tag entry : rows) {
                var row = (CompoundTag) entry;
                Claim claim = Claim.decode(row);
                boolean consumed = row.getBoolean("Spent");
                // Missing numeric NBT reads as zero. In particular, never revive a missing Spent bit.
                if (!row.equals(row(claim, consumed)) || !ledger.index(claim)) {
                    throw new IllegalArgumentException("Invalid or duplicate Iris marker claim");
                }
                if (consumed) ledger.spent.add(claim.mob());
            }
            return ledger;
        } catch (RuntimeException invalid) {
            // DimensionDataStorage treats a throwing decoder as absent and would replace the file.
            return new MarkerLootClaims(null);
        }
    }
}
