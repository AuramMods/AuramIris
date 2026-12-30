package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.objects.Habitat;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraftforge.common.world.ModifiableStructureInfo.StructureInfo;
import net.minecraftforge.common.world.StructureModifier;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.server.ServerLifecycleHooks;

/** Extend literal structure lists only when the active v2 Overworld can select the corresponding habitat. */
public final class HabitatStructureModifier implements StructureModifier {
    // Optional structure tags can narrow each rule, never redirect it to another structure or host.
    private static final Map<Habitat, Set<String>> ALLOWED = Map.of(
            Habitat.TEMPERATE_PLAINS, Set.of("astral_dimension:ambushed_gateway", "butchery:butchers_house",
                    "butchery:vindicator_butchers_house", "windmill:windmill"),
            Habitat.OSAKA_VIOLET_FOREST, Set.of("astral_dimension:ambushed_gateway", "butchery:butchers_house",
                    "windmill:windmill", "hexerei:baba_yaga_hut", "hexerei:nature_coven", "hexerei:owl_post_office"),
            Habitat.UMBRELLA_SAVANNA, Set.of("astral_dimension:ambushed_gateway", "butchery:vindicator_butchers_house"),
            Habitat.CAMBIAN_DRIFT, Set.of("butchery:vindicator_butchers_house", "windmill:windmill"));

    static final Codec<HabitatStructureModifier> CODEC = ResourceLocation.CODEC
            .comapFlatMap(HabitatStructureModifier::decode, rule -> rule.habitat.biome().location())
            .fieldOf("habitat").codec();

    private final Habitat habitat;
    private final TagKey<Structure> structures;

    private HabitatStructureModifier(Habitat habitat) {
        this.habitat = habitat;
        this.structures = TagKey.create(Registries.STRUCTURE, habitat.biome().location().withPrefix("inherit/"));
    }

    private static DataResult<HabitatStructureModifier> decode(ResourceLocation id) {
        for (var habitat : ALLOWED.keySet()) {
            if (habitat.biome().location().equals(id)) return DataResult.success(new HabitatStructureModifier(habitat));
        }
        return DataResult.error(() -> "No fixed structure rule for " + id);
    }

    public static void register(IEventBus bus) {
        DeferredRegister<Codec<? extends StructureModifier>> codecs =
                DeferredRegister.create(ForgeRegistries.Keys.STRUCTURE_MODIFIER_SERIALIZERS, "irisworldgen");
        codecs.register("habitat_structures", () -> CODEC);
        codecs.register(bus);
    }

    @Override
    public Codec<? extends StructureModifier> codec() {
        return CODEC;
    }

    @Override
    public void modify(Holder<Structure> structure, Phase phase, StructureInfo.Builder builder) {
        var server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            modify(server.registryAccess(), structure, phase, builder,
                    value -> value.modifiableStructureInfo().getOriginalStructureInfo().structureSettings().biomes());
        }
    }

    // Resolve Forge's original selector only after the phase, structure and live Overworld checks.
    void modify(RegistryAccess registries, Holder<Structure> structure, Phase phase, StructureInfo.Builder builder,
                Function<Structure, HolderSet<Biome>> originalBiomes) {
        if (phase != Phase.ADD || !structure.is(structures)
                || !structure.is(key -> ALLOWED.get(habitat).contains(key.location().toString()))) return;

        // Forge runs modifiers before levels exist. Read the baked stem, never the preset or a ServerLevel.
        var stem = registries.registryOrThrow(Registries.LEVEL_STEM).get(LevelStem.OVERWORLD);
        if (stem == null || !(stem.generator() instanceof IrisChunkGenerator iris) || iris.irisHabitatVersion() != 2) return;

        var original = originalBiomes.apply(structure.value());
        var settings = builder.getStructureSettings();
        var current = settings.getBiomes();
        if (!(original instanceof HolderSet.Direct<?>) || !(current instanceof HolderSet.Direct<?>)) return;

        var biomes = registries.registryOrThrow(Registries.BIOME);
        var host = biomes.getHolder(habitat.host()).orElse(null);
        var child = biomes.getHolder(habitat.biome()).orElse(null);
        // Respect original exclusions, earlier removals and any existing grant. Later REMOVE runs normally.
        if (host == null || child == null || !original.contains(host) || !current.contains(host)
                || original.contains(child) || current.contains(child)) return;
        var members = new ArrayList<>(current.stream().toList());
        members.add(child);
        settings.setBiomes(HolderSet.direct(members));
    }
}
