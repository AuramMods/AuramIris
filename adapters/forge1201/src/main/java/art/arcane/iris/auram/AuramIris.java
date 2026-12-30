package art.arcane.iris.auram;

import art.arcane.iris.auram.census.WorldgenCensus;
import art.arcane.iris.auram.command.IrisCommands;
import art.arcane.iris.auram.engine.ForgeMarkerLoot;
import art.arcane.iris.auram.generator.AuramGenerators;
import art.arcane.iris.auram.halls.ProvingHalls;
import art.arcane.iris.auram.generator.IrisBiomeSource;
import art.arcane.iris.auram.objects.IrisObjects;
import art.arcane.iris.auram.probe.ChunkProbe;
import art.arcane.iris.auram.structure.HabitatStructureModifier;
import art.arcane.iris.auram.structure.IrisCamp;
import art.arcane.iris.auram.structure.IrisRelic;
import art.arcane.iris.auram.survey.BiomeSurvey;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

@Mod(AuramIris.MOD_ID)
public final class AuramIris {
    public static final String MOD_ID = "irisworldgen";

    public AuramIris(FMLJavaModLoadingContext context) {
        var modBus = context.getModEventBus();
        AuramGenerators.register(modBus);
        IrisBiomeSource.register(modBus);
        IrisCamp.register(modBus);
        IrisRelic.register(modBus);
        HabitatStructureModifier.register(modBus);
        IrisObjects.register(modBus);
        ProvingHalls.register(modBus);
        ForgeMarkerLoot.register(modBus);
        WorldgenCensus.register();
        ChunkProbe.register();
        BiomeSurvey.register();
        IrisCommands.register();
    }
}
