package art.arcane.iris.auram.halls;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/** One encounter. An absent mob costs its slot after a grace period, never a kill. */
final class HallWave {
    static final int LIMIT = 16;
    static final int COOLDOWN = 30 * 60 * 20;
    static final int MISSING_POLLS = 20;

    final HallWaveConfig config;
    final boolean ominous;
    private final long seed;
    private final List<UUID> players = new ArrayList<>();
    private final Map<UUID, Integer> mobs = new HashMap<>();
    private int kills;
    // The paid prefix of players is immutable once the last kill locks the roster.
    private int paid;
    private boolean delivering;
    private long next;

    HallWave(HallWaveConfig config, boolean ominous, long seed, UUID first, long now) {
        this.config = config;
        this.ominous = ominous;
        this.seed = seed;
        players.add(first);
        next = now + 20;
    }

    boolean join(UUID player) {
        if (complete() || players.size() == LIMIT || players.contains(player) || mobs.containsKey(player)) return false;
        return players.add(player);
    }

    boolean participating(UUID id) {
        return players.contains(id);
    }

    boolean complete() {
        return kills == config.target(players.size());
    }

    boolean cooling() {
        return paid == players.size();
    }

    boolean ready(long now) {
        return now >= next;
    }

    boolean canSpawn(long now) {
        return ready(now) && mobs.size() < config.capacity(players.size())
                && kills + mobs.size() < config.target(players.size());
    }

    boolean spawned(UUID mob, long now) {
        if (!canSpawn(now) || players.contains(mob) || mobs.putIfAbsent(mob, 0) != null) return false;
        next = now + config.interval();
        return true;
    }

    boolean reconcile(Predicate<UUID> present) {
        boolean changed = false;
        for (var it = mobs.entrySet().iterator(); it.hasNext();) {
            var slot = it.next();
            if (present.test(slot.getKey())) {
                slot.setValue(0);
            } else if (slot.getValue() + 1 >= MISSING_POLLS) {
                it.remove();
                changed = true;
            } else {
                slot.setValue(slot.getValue() + 1);
            }
        }
        return changed;
    }

    boolean killed(UUID mob, UUID killer, long now) {
        if (!players.contains(killer) || mobs.remove(mob) == null) return false;
        kills++;
        if (complete()) next = now + 40;
        return true;
    }

    boolean eject(long now, BiPredicate<UUID, Boolean> offer) {
        if (delivering || !complete() || cooling() || !ready(now)) return false;
        UUID player = players.get(paid);
        // A failed insertion or reopen must retry the same roll.
        var random = new Random(seed ^ player.getMostSignificantBits() ^ player.getLeastSignificantBits());
        boolean key = random.nextInt(config.keys() + config.supplies()) < config.keys();
        // Item insertion dispatches synchronous Forge events before it returns.
        delivering = true;
        try {
            if (!offer.test(player, key)) return false;
            paid++;
            next = now + (cooling() ? COOLDOWN : 20);
            return true;
        } finally {
            delivering = false;
        }
    }

    CompoundTag save() {
        var tag = new CompoundTag();
        tag.putBoolean("ominous", ominous);
        tag.putLong("seed", seed);
        tag.putLong("next", next);
        tag.putInt("kills", kills);
        tag.putInt("paid", paid);
        tag.put("players", ids(players));
        tag.put("mobs", ids(mobs.keySet()));
        return tag;
    }

    static HallWave load(CompoundTag tag, HallWaveConfig normal, HallWaveConfig ominous) {
        if (!tag.contains("ominous", Tag.TAG_BYTE) || !tag.contains("seed", Tag.TAG_LONG)
                || !tag.contains("next", Tag.TAG_LONG) || !tag.contains("kills", Tag.TAG_INT)
                || !tag.contains("paid", Tag.TAG_INT)) throw new IllegalArgumentException("wave counters");
        List<UUID> players = ids(tag, "players");
        List<UUID> mobs = ids(tag, "mobs");
        boolean hard = tag.getBoolean("ominous");
        HallWaveConfig config = hard ? ominous : normal;
        int count = players.size();
        int kills = tag.getInt("kills");
        int paid = tag.getInt("paid");
        int target = config.target(count);
        if (count == 0 || mobs.stream().anyMatch(players::contains) || mobs.size() > config.capacity(count)
                || kills < 0 || kills > target - mobs.size() || paid < 0 || paid > count
                || paid > 0 && kills != target) throw new IllegalArgumentException("inconsistent wave");
        var wave = new HallWave(config, hard, tag.getLong("seed"), players.get(0), 0);
        wave.players.addAll(players.subList(1, count));
        mobs.forEach(id -> wave.mobs.put(id, 0));
        wave.kills = kills;
        wave.paid = paid;
        wave.next = tag.getLong("next");
        return wave;
    }

    private static ListTag ids(Collection<UUID> ids) {
        ListTag result = new ListTag();
        for (UUID id : ids) result.add(NbtUtils.createUUID(id));
        return result;
    }

    private static List<UUID> ids(CompoundTag tag, String key) {
        if (!(tag.get(key) instanceof ListTag list) || list.size() > LIMIT) throw new IllegalArgumentException(key);
        List<UUID> result = new ArrayList<>();
        for (Tag entry : list) {
            UUID id = NbtUtils.loadUUID(entry);
            if (result.contains(id)) throw new IllegalArgumentException(key);
            result.add(id);
        }
        return result;
    }
}
