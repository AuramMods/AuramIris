package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.biome.IrisBiome;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.PlatformRegistries;

import java.util.ArrayList;
import java.util.Locale;

/** Check what IrisBiomeActuator can emit. Export separately checks the complete packaged contract. */
final class PreviewBiomes {
    private PreviewBiomes() {}

    static void requireBound(IrisData data, IrisDimension host, PlatformRegistries registries) {
        check(data, host, host, registries);
        if (host.hasDimensionStack()) {
            for (String key : host.getDimensionStack().getDimensions()) {
                if (host.getLoadKey().equals(key)) continue;
                var layer = data.getDimensionLoader().load(key);
                if (layer != null) check(data, host, layer, registries);
            }
        }
    }

    private static void check(IrisData data, IrisDimension host, IrisDimension dimension, PlatformRegistries registries) {
        var gate = data.getContentGate();
        for (var biome : dimension.getReachableBiomes(() -> data)) {
            if (biome.isCustom()) {
                for (var custom : biome.getCustomDerivitives()) {
                    require(registries, biome, BiomeProjection.customKey(dimension, custom, gate));
                }
            } else {
                // Sky scatter overrides ground scatter. Vanilla structure derivatives are not emitted here.
                var choices = biome.getBiomeSkyScatter().isEmpty()
                        ? biome.getVisibleBiomeKeys(null) : biome.getBiomeSkyScatter();
                for (String choice : choices) require(registries, biome, physical(data, host, choice));
            }
        }
    }

    // A scatter entry may name a custom id in the host dimension. Follow IrisData's lowest-key
    // tie break without populating the global client-name table while inspecting a rejected draft.
    private static String physical(IrisData data, IrisDimension host, String choice) {
        if (choice == null || choice.isBlank()) return choice;
        String key = choice.trim().toLowerCase(Locale.ROOT);
        if (!key.contains(":")) key = "minecraft:" + key;
        String prefix = host.getLoadKey().toLowerCase(Locale.ROOT) + ":";
        if (!key.startsWith(prefix)) return key;
        String id = key.substring(prefix.length());
        String selected = null;
        var profiles = new ArrayList<>(host.getAllBiomes(() -> data));
        profiles.addAll(host.getReachableBiomes(() -> data));
        for (var biome : profiles) {
            if (biome == null || !biome.isCustom()) continue;
            for (var custom : biome.getCustomDerivitives()) {
                if (custom == null || id.isBlank() || !id.equalsIgnoreCase(custom.getId())) continue;
                String candidate = BiomeProjection.customKey(host, custom, data.getContentGate());
                if (selected == null || candidate.compareTo(selected) < 0) selected = candidate;
            }
        }
        return selected == null ? key : selected;
    }

    private static void require(PlatformRegistries registries, IrisBiome biome, String key) {
        if (registries.biome(key) == null) {
            throw new IllegalStateException("Preview cannot load " + biome.getName() + " (biomes/"
                    + biome.getLoadKey() + ".json). Forge has no registered biome " + key
                    + ". Restore the previous biome definition and Apply again, or rebuild the biome resources "
                    + "and restart with the new biome registered.");
        }
    }
}
