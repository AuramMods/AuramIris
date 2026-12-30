package art.arcane.iris.auram.generator;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.core.Holder;
import net.minecraft.util.random.WeightedRandomList;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings.SpawnerData;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;

/** One bound Overworld's visible Iris holders and their native population sources. */
final class IrisSpawnTables {
    private final Map<Holder<Biome>, Donor> donors = new IdentityHashMap<>();

    IrisSpawnTables(Map<Holder<Biome>, Holder<Biome>> derivatives) {
        derivatives.forEach((custom, nativeBiome) -> donors.put(custom, new Donor(nativeBiome)));
    }

    // Chunk generation uses the donor's own CREATURE list and probability, never a merged list.
    Holder<Biome> initial(Holder<Biome> visible) {
        Donor donor = donors.get(visible);
        return donor == null ? visible : donor.biome;
    }

    static boolean initialEnabled(boolean disabledBySettings, GameRules rules) {
        return !disabledBySettings && rules.getBoolean(GameRules.RULE_DOMOBSPAWNING);
    }

    static WorldgenRandom decorationRandom(long seed, ChunkPos center) {
        var random = new WorldgenRandom(new LegacyRandomSource(RandomSupport.generateUniqueSeed()));
        random.setDecorationSeed(seed, center.getMinBlockX(), center.getMinBlockZ());
        return random;
    }

    WeightedRandomList<SpawnerData> natural(Holder<Biome> visible, MobCategory category,
                                             WeightedRandomList<SpawnerData> resolved) {
        Donor donor = donors.get(visible);
        if (donor == null) return resolved;
        var explicit = visible.value().getMobSettings().getMobs(category);
        // ChunkGenerator returns the visible list itself unless a structure supplied an override.
        // Even an empty override suppresses the biome.
        if (resolved != explicit) return resolved;
        return donor.merge(category, explicit);
    }

    private static final class Donor {
        private static final int CATEGORIES = MobCategory.values().length;
        private final Holder<Biome> biome;
        private final AtomicReferenceArray<Merge> cached = new AtomicReferenceArray<>(CATEGORIES);

        private Donor(Holder<Biome> biome) {
            this.biome = biome;
        }

        private WeightedRandomList<SpawnerData> merge(MobCategory category, WeightedRandomList<SpawnerData> explicit) {
            var inherited = biome.value().getMobSettings().getMobs(category);
            if (explicit.isEmpty()) return inherited;
            if (inherited.isEmpty() || inherited == explicit) return explicit;

            // Forge supplies the modified tables. Reuse a result only while both immutable inputs match.
            int slot = category.ordinal();
            Merge prior = cached.get(slot);
            if (prior != null && prior.inherited == inherited && prior.explicit == explicit) return prior.result;
            var result = combine(inherited, explicit);
            cached.set(slot, new Merge(inherited, explicit, result));
            return result;
        }
    }

    private record Merge(WeightedRandomList<SpawnerData> inherited, WeightedRandomList<SpawnerData> explicit,
                         WeightedRandomList<SpawnerData> result) {}

    static WeightedRandomList<SpawnerData> combine(WeightedRandomList<SpawnerData> inherited,
                                                   WeightedRandomList<SpawnerData> explicit) {
        var replaced = new HashSet<EntityType<?>>();
        for (var row : explicit.unwrap()) replaced.add(row.type);
        // NaturalSpawner rechecks membership at the destination. Keep each original row instance.
        var rows = new ArrayList<SpawnerData>(inherited.unwrap().size() + explicit.unwrap().size());
        for (var row : inherited.unwrap()) {
            if (!replaced.contains(row.type)) rows.add(row);
        }
        if (rows.isEmpty()) return explicit;
        rows.addAll(explicit.unwrap());
        return WeightedRandomList.create(rows);
    }
}
