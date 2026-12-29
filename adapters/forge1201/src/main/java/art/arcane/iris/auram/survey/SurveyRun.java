package art.arcane.iris.auram.survey;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class SurveyRun {
    private final long seed;
    private final BiomeSource source;
    private final Climate.Sampler sampler;
    private final LongSupplier clock;
    private final long timeout;
    private final List<Holder<StructureSet>> targets;
    private final JsonObject candidates = new JsonObject();
    private final JsonObject surface = new JsonObject();
    private final JsonObject underground = new JsonObject();
    private final SurveyAssignments assignments = new SurveyAssignments();
    private final SurveyProfile profile;
    private Long firstTickNanos;
    private int attempts;
    final JsonObject report = new JsonObject();
    final int limit;
    int columns;

    SurveyRun(long seed, BiomeSource source, Climate.Sampler sampler, List<Holder<StructureSet>> sets,
              int samples, int timeoutSeconds, LongSupplier clock) {
        this(seed, source, sampler, sets, samples, timeoutSeconds, clock, null);
    }

    SurveyRun(long seed, BiomeSource source, Climate.Sampler sampler, List<Holder<StructureSet>> sets,
              int samples, int timeoutSeconds, LongSupplier clock, SurveyProfile profile) {
        this.seed = seed;
        this.source = source;
        this.sampler = sampler;
        this.clock = clock;
        this.profile = profile;
        limit = Math.max(1, Math.min(16384, samples));
        timeout = TimeUnit.SECONDS.toNanos(Math.max(1, Math.min(1200, timeoutSeconds)));
        targets = sets.stream()
                .filter(set -> set.unwrapKey().isPresent()
                        && set.value().placement().getClass() == RandomSpreadStructurePlacement.class)
                .sorted(Comparator.comparingInt(SurveyRun::priority).thenComparing(SurveyRun::id))
                .limit(8).toList();

        var targetIds = new JsonArray();
        targets.stream().map(SurveyRun::id).forEach(targetIds::add);
        report.add("randomSpreadSets", targetIds);
        var possible = new JsonArray();
        source.possibleBiomes().stream().map(SurveyRun::id).sorted().forEach(possible::add);
        report.addProperty("schema", 1);
        report.addProperty("dimension", "minecraft:overworld");
        report.addProperty("seed", seed);
        report.addProperty("biomeSourceClass", source.getClass().getName());
        report.addProperty("requestedColumns", limit);
        report.addProperty("timeoutSeconds", TimeUnit.NANOSECONDS.toSeconds(timeout));
        report.addProperty("possibleBiomeCount", possible.size());
        report.add("possibleBiomes", possible);
    }

    boolean tick() {
        long start = clock.getAsLong();
        if (firstTickNanos == null) {
            firstTickNanos = start;
        }
        for (int i = 0; i < 32 && !complete(); i++) {
            long now = clock.getAsLong();
            if (now - firstTickNanos >= timeout) {
                return true;
            }
            if (now - start >= 2_000_000L) {
                break;
            }
            if (columns < limit) {
                sample();
                columns++;
            } else {
                // Preserve provider query history for the paired pass, including repeated placements.
                profile.sample(assignments.position(profile.size()), source, sampler);
            }
        }
        return complete();
    }

    boolean complete() {
        return columns == limit && (profile == null || profile.size() == limit);
    }

    private void sample() {
        int setIndex = -1;
        ChunkPos pos;
        // Reserve a bounded share of the same sample budget. Never run locate or exclusion checks.
        if (!targets.isEmpty() && columns % 8 == 7 && attempts < 256) {
            setIndex = attempts % targets.size();
            var placement = (RandomSpreadStructurePlacement) targets.get(setIndex).value().placement();
            var anchor = point(attempts / targets.size() + 1);
            pos = placement.getPotentialStructureChunk(seed, anchor.x >> 3, anchor.z >> 3);
        } else {
            pos = point(columns - attempts + 1);
        }
        int x = QuartPos.fromBlock(pos.getMiddleBlockX());
        int z = QuartPos.fromBlock(pos.getMiddleBlockZ());
        Holder<Biome> upper = source.getNoiseBiome(x, QuartPos.fromBlock(64), z, sampler);
        Holder<Biome> lower = source.getNoiseBiome(x, QuartPos.fromBlock(-32), z, sampler);
        if (setIndex >= 0) {
            suggest(targets.get(setIndex), pos, upper);
            attempts++;
        }
        String upperId = id(upper);
        String lowerId = id(lower);
        observe(surface, upperId, pos);
        observe(underground, lowerId, pos);
        assignments.add(pos.x, pos.z, upperId, lowerId, setIndex);
    }

    private void suggest(Holder<StructureSet> target, ChunkPos pos, Holder<Biome> biome) {
        String key = id(target);
        if (candidates.has(key)) {
            return;
        }
        for (var entry : target.value().structures()) {
            if (entry.structure().value().biomes().contains(biome)) {
                var hint = location(pos);
                hint.addProperty("biomeAtY64", id(biome));
                hint.addProperty("eligibleMember", id(entry.structure()));
                candidates.add(key, hint);
                return;
            }
        }
    }

    private static int priority(Holder<StructureSet> set) {
        String key = id(set);
        if (key.equals("minecraft:villages")) return 0;
        if (key.contains("village")) return 1;
        if (key.startsWith("auram:")) return 2;
        return key.startsWith("minecraft:") ? 4 : 3;
    }

    static String id(Holder<?> holder) {
        return holder.unwrapKey().map(key -> key.location().toString()).orElse("@unregistered");
    }

    // Halton sequence, starting at index 1. Even short runs cover all four quadrants.
    static ChunkPos point(int index) {
        return new ChunkPos(coordinate(index, 2), coordinate(index, 3));
    }

    private static int coordinate(int index, int base) {
        double fraction = 0;
        double place = 1;
        while (index > 0) {
            place /= base;
            fraction += (index % base) * place;
            index /= base;
        }
        return (int) (4096 * fraction) - 2048;
    }

    private static JsonObject location(ChunkPos pos) {
        var row = new JsonObject();
        row.addProperty("chunkX", pos.x);
        row.addProperty("chunkZ", pos.z);
        return row;
    }

    private static void observe(JsonObject rows, String biome, ChunkPos pos) {
        var row = rows.getAsJsonObject(biome);
        if (row == null) {
            row = location(pos);
            row.addProperty("count", 1);
            rows.add(biome, row);
        } else {
            row.addProperty("count", row.get("count").getAsInt() + 1);
        }
    }

    JsonObject result(String status) {
        var sampled = new HashSet<>(surface.keySet());
        sampled.addAll(underground.keySet());
        report.addProperty("status", status);
        long elapsed = firstTickNanos == null ? 0L : clock.getAsLong() - firstTickNanos;
        report.addProperty("elapsedMillis", TimeUnit.NANOSECONDS.toMillis(elapsed));
        report.addProperty("sampledColumns", columns);
        report.addProperty("sampledBiomeCount", sampled.size());
        report.add("atY64", surface);
        report.add("atY-32", underground);
        report.addProperty("randomSpreadAttempts", attempts);
        report.add("randomSpreadCandidates", candidates);
        if (!report.has("assignments")) {
            report.add("assignments", assignments.finish());
        }
        if (profile != null) {
            report.add("profile", profile.result());
        }
        return report;
    }
}
