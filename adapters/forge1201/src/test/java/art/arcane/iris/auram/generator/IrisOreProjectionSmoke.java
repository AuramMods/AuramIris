package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.objects.Habitat;
import com.mojang.serialization.Lifecycle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.data.worldgen.placement.OrePlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.levelgen.GenerationStep.Decoration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraftforge.common.world.ForgeBiomeModifiers.RemoveFeaturesBiomeModifier;

/** Run after vanilla bootstrap. The fixture binds real holders and tags without loading external mods. */
public final class IrisOreProjectionSmoke {
    private static final Decoration STEP = Decoration.UNDERGROUND_ORES;

    private IrisOreProjectionSmoke() {}

    public static void run() {
        var vanilla = VanillaRegistries.createLookup().lookupOrThrow(Registries.PLACED_FEATURE);
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable()).createRegistrationLookup();
        var plains = Habitat.TEMPERATE_PLAINS;
        var host = biomes.getOrThrow(plains.host());
        var child = biomes.getOrThrow(plains.biome());
        var other = biomes.getOrThrow(Habitat.OSAKA_VIOLET_FOREST.biome());
        var registry = new MappedRegistry<>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Holder<PlacedFeature> left = vanilla.getOrThrow(OrePlacements.ORE_DIRT);
        Holder<PlacedFeature> right = vanilla.getOrThrow(OrePlacements.ORE_GRAVEL);
        Holder<PlacedFeature> tail = vanilla.getOrThrow(OrePlacements.ORE_TUFF);
        Holder<PlacedFeature> lower = registry.register(key("bewitchment:ore_salt_lower"),
                vanilla.getOrThrow(OrePlacements.ORE_COAL_LOWER).value(), Lifecycle.stable());
        Holder<PlacedFeature> upper = registry.register(key("bewitchment:ore_salt_upper"),
                vanilla.getOrThrow(OrePlacements.ORE_COAL_UPPER).value(), Lifecycle.stable());
        Holder<PlacedFeature> jasper = registry.register(key("crystalcraft_unlimited_java:sunset_jasper_ore"),
                vanilla.getOrThrow(OrePlacements.ORE_REDSTONE).value(), Lifecycle.stable());
        Holder<PlacedFeature> church = registry.register(key("terramity:church_feature"),
                vanilla.getOrThrow(OrePlacements.ORE_EMERALD).value(), Lifecycle.stable());
        registry.freeze();
        var tag = TagKey.create(Registries.PLACED_FEATURE, ResourceLocation.tryParse("irisworldgen:inherit/temperate_plains"));
        registry.bindTags(Map.of(tag, List.of(church, jasper, upper, lower)));

        var policy = new IrisOreProjection(List.of());
        var parent = HolderSet.direct(left, lower, upper, church, right, jasper, tail);
        var raw = List.of(left, right, tail);
        var expected = List.of(left, lower, upper, right, jasper, tail);
        var result = project(policy, host, child, parent, raw);
        require(result.equals(expected), "lost parent order, second run, or exact ID cap");
        require(project(policy, host, child, parent, result).equals(result), "duplicate on repeat");
        require(project(policy, host, child, parent, List.of(left, upper, right, tail)).equals(expected), "partial run");
        require(project(policy, host, other, parent, raw).equals(raw), "leaked across child tags");
        require(project(policy, host, child, HolderSet.direct(left, right, tail), raw).equals(raw), "absent parent feature");
        require(project(policy, host, child, HolderSet.direct(left, lower, lower, right), raw)
                .equals(List.of(left, lower, right, tail)), "duplicate parent key");

        var remove = new RemoveFeaturesBiomeModifier(HolderSet.direct(child), HolderSet.direct(upper), Set.of(STEP));
        var unrelated = new RemoveFeaturesBiomeModifier(HolderSet.direct(other), HolderSet.direct(lower), Set.of(STEP));
        var otherStep = new RemoveFeaturesBiomeModifier(HolderSet.direct(child), HolderSet.direct(lower),
                Set.of(Decoration.UNDERGROUND_DECORATION));
        var removeHost = RemoveFeaturesBiomeModifier.allSteps(HolderSet.direct(host), HolderSet.direct(jasper));
        var narrowed = new IrisOreProjection(List.of(remove, unrelated, otherStep, removeHost));
        require(project(narrowed, host, child, parent, raw).equals(List.of(left, lower, right, tail)), "removal scope");

        var already = new HashSet<>(Set.of(lower.value(), upper.value(), jasper.value()));
        require(!policy.insert(host, child, STEP, parent, new ArrayList<>(raw), already), "duplicate across steps");
        var run = HolderSet.direct(left, lower, upper, right);
        for (var conflict : List.of(List.of(right, left), List.of(left, tail, right), List.of(right), List.of(left))) {
            require(project(policy, host, child, run, conflict).equals(conflict), "unsafe insertion");
        }

        var before = sort(parent, raw);
        var after = sort(parent, result);
        require(before.features().size() == after.features().size(), "changed global holder count");
        for (int i = 0; i < before.features().size(); i++) {
            var feature = before.features().get(i);
            require(after.features().get(i) == feature && after.indexMapping().applyAsInt(feature) == i,
                    "changed sorted feature identity or index");
        }
        registry.bindTags(Map.of(tag, List.of()));
        require(project(policy, host, child, parent, raw).equals(raw), "empty tag ignored");
        System.out.println("PASS Iris ore order, exact scope, removals, duplicate guards, opt-out and feature indices");
    }

    private static ResourceKey<PlacedFeature> key(String id) {
        return ResourceKey.create(Registries.PLACED_FEATURE, ResourceLocation.tryParse(id));
    }

    private static List<Holder<PlacedFeature>> project(IrisOreProjection policy, Holder<Biome> host, Holder<Biome> child,
                                                      HolderSet<PlacedFeature> parent, List<Holder<PlacedFeature>> raw) {
        var row = new ArrayList<>(raw);
        var seen = new HashSet<PlacedFeature>();
        raw.forEach(h -> seen.add(h.value()));
        boolean changed = policy.insert(host, child, STEP, parent, row, seen);
        require(changed == !row.equals(raw), "incorrect change flag");
        return row;
    }

    private static FeatureSorter.StepFeatureData sort(HolderSet<PlacedFeature> parent, List<Holder<PlacedFeature>> child) {
        return FeatureSorter.buildFeaturesPerStep(List.of(parent, HolderSet.direct(child)), row -> List.of(row), true).get(0);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
