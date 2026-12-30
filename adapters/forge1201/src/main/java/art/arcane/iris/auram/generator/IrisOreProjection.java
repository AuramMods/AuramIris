package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.objects.Habitat;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.GenerationStep.Decoration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraftforge.common.world.BiomeGenerationSettingsBuilder;
import net.minecraftforge.common.world.ForgeBiomeModifiers.RemoveFeaturesBiomeModifier;
import net.minecraftforge.registries.ForgeRegistries;

/** Startup-only policy for placements whose original selector cannot see a new Iris key. */
record IrisOreProjection(List<RemoveFeaturesBiomeModifier> removals) {
    // Datapacks can narrow the per-child tags without turning this into general biome inheritance.
    private static final Set<String> ORES = Set.of(
            "bewitchment:ore_salt_lower", "bewitchment:ore_salt_upper",
            "bewitchment:ore_silver", "bewitchment:ore_silver_lower",
            "dreamtinker:cold_iron_ore_under", "dreamtinker:cold_iron_ore_high", "dreamtinker:orichalcum_ore",
            "crystalcraft_unlimited_java:sunset_jasper_ore", "crystalcraft_unlimited_java:deepslate_pietersite_ore",
            "terramity:deepslate_topaz_ore", "terramity:topaz_ore");

    static IrisOreProjection from(RegistryAccess registries) {
        return new IrisOreProjection(registries.registryOrThrow(ForgeRegistries.Keys.BIOME_MODIFIERS).stream()
                .filter(RemoveFeaturesBiomeModifier.class::isInstance)
                .map(RemoveFeaturesBiomeModifier.class::cast).toList());
    }

    Function<Holder<Biome>, BiomeGenerationSettings> wrap(Set<Holder<Biome>> nativeBiomes,
            IrisBiomeSource.Habitats habitats, Function<Holder<Biome>, BiomeGenerationSettings> delegate) {
        var overrides = new IdentityHashMap<Holder<Biome>, BiomeGenerationSettings>();
        for (Habitat habitat : Habitat.values()) {
            if (habitat.sinceVersion() > habitats.version()) continue;
            var host = nativeBiomes.stream().filter(b -> b.is(habitat.host())).findFirst().orElse(null);
            if (host == null) continue;
            var child = habitats.holder(habitat);
            var source = delegate.apply(host);
            var target = delegate.apply(child);
            var builder = new BiomeGenerationSettingsBuilder(target);
            var seen = new HashSet<PlacedFeature>();
            target.features().forEach(row -> row.forEach(feature -> seen.add(feature.value())));
            boolean changed = false;
            for (Decoration step : Decoration.values()) {
                int index = step.ordinal();
                if (index >= source.features().size() || index >= target.features().size()) break;
                changed |= insert(host, child, step, source.features().get(index), builder.getFeatures(step), seen);
            }
            if (changed) overrides.put(child, builder.build());
        }
        if (overrides.isEmpty()) return delegate;
        return biome -> {
            var settings = overrides.get(biome);
            return settings == null ? delegate.apply(biome) : settings;
        };
    }

    // Only subdivide an existing child edge with a path already imposed by the parent.
    // Missing, reversed or separated anchors cannot justify inventing a new order.
    boolean insert(Holder<Biome> host, Holder<Biome> child, Decoration step, HolderSet<PlacedFeature> source,
                   List<Holder<PlacedFeature>> target, Set<PlacedFeature> seen) {
        var id = child.unwrapKey().orElseThrow().location();
        var tag = TagKey.create(Registries.PLACED_FEATURE, ResourceLocation.tryBuild("irisworldgen", "inherit/" + id.getPath()));
        var positions = new IdentityHashMap<PlacedFeature, Integer>();
        for (int i = 0; i < target.size(); i++) positions.put(target.get(i).value(), i);
        var pending = new ArrayList<Holder<PlacedFeature>>();
        int left = -1;
        int added = 0;
        for (var feature : source) {
            Integer right = positions.get(feature.value());
            if (right == null) {
                if (feature.is(tag) && ORES.contains(feature.unwrapKey().orElseThrow().location().toString())
                        && !removed(host, child, step, feature) && seen.add(feature.value())) {
                    pending.add(feature);
                }
                continue;
            }

            if (!pending.isEmpty()) {
                if (left >= 0 && right == left + 1) {
                    target.addAll(right + added, pending);
                    added += pending.size();
                } else {
                    skipped(id, step, pending);
                }
                pending.clear();
            }
            left = right;
        }
        if (!pending.isEmpty()) skipped(id, step, pending);
        return added != 0;
    }

    private boolean removed(Holder<Biome> host, Holder<Biome> child, Decoration step, Holder<PlacedFeature> feature) {
        for (var rule : removals) {
            if (rule.steps().contains(step) && rule.features().contains(feature)
                    && (rule.biomes().contains(child) || rule.biomes().contains(host))) return true;
        }
        return false;
    }

    private static void skipped(ResourceLocation id, Decoration step, List<Holder<PlacedFeature>> pending) {
        LogUtils.getLogger().warn("Skipping Iris ore placements for {} in {} without adjacent shared anchors: {}",
                id, step, pending.stream().map(h -> h.unwrapKey().orElseThrow().location()).toList());
    }
}
