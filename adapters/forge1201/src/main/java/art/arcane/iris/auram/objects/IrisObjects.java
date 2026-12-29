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
    private final ObjectSchedule habitat;

    private IrisObjects(ObjectSchedule habitat) {
        super(NoneFeatureConfiguration.CODEC);
        this.habitat = habitat;
    }

    public static void register(IEventBus bus) {
        DeferredRegister<Feature<?>> features = DeferredRegister.create(Registries.FEATURE, "irisworldgen");
        for (ObjectSchedule schedule : ObjectSchedule.values()) {
            features.register(schedule.biome.location().getPath() + "_objects", () -> new IrisObjects(schedule));
        }
        features.register(bus);
    }

    @Override
    public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> context) {
        if (!(context.level() instanceof WorldGenRegion region)
                || region.getLevel().dimension() != Level.OVERWORLD
                || !(context.chunkGenerator() instanceof IrisChunkGenerator iris)
                || !iris.irisHabitatsEnabled()) return false;

        ChunkPos center = region.getCenter();
        if (!center.equals(new ChunkPos(context.origin()))) return false;
        return habitat.place(region.getSeed(), center, new ObjectRegion(region, habitat.biome));
    }
}
