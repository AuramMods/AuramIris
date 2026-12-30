package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;

/** One ordinary vegetation feature per Iris habitat, referenced directly by its biome. */
public final class IrisObjects extends Feature<NoneFeatureConfiguration> {
    private final Habitat habitat;
    private final ObjectSchedule schedule;

    private IrisObjects(Habitat habitat) {
        super(NoneFeatureConfiguration.CODEC);
        this.habitat = habitat;
        this.schedule = ObjectSchedule.forHabitat(habitat);
    }

    public static void register(IEventBus bus) {
        DeferredRegister<Feature<?>> features = DeferredRegister.create(Registries.FEATURE, "irisworldgen");
        for (Habitat habitat : Habitat.values()) {
            features.register(habitat.featurePath(), () -> new IrisObjects(habitat));
        }
        features.register(bus);
    }

    @Override
    public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> context) {
        if (!(context.level() instanceof WorldGenRegion region)
                || region.getLevel().dimension() != Level.OVERWORLD
                || !(context.chunkGenerator() instanceof IrisChunkGenerator iris)
                || iris.irisHabitatVersion() < habitat.sinceVersion()) return false;

        ChunkPos center = region.getCenter();
        if (!center.equals(new ChunkPos(context.origin()))) return false;
        return schedule.place(region.getSeed(), center, new ObjectRegion(region, habitat.biome()));
    }
}
