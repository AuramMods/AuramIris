package art.arcane.iris.auram;

import art.arcane.iris.auram.census.WorldgenCensus;
import art.arcane.iris.auram.command.IrisCommands;
import art.arcane.iris.auram.generator.AuramGenerators;
import art.arcane.iris.auram.probe.ChunkProbe;
import art.arcane.iris.auram.survey.BiomeSurvey;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

@Mod(AuramIris.MOD_ID)
public final class AuramIris {
    public static final String MOD_ID = "irisworldgen";

    public AuramIris(FMLJavaModLoadingContext context) {
        AuramGenerators.register(context.getModEventBus());
        WorldgenCensus.register();
        ChunkProbe.register();
        BiomeSurvey.register();
        IrisCommands.register();
    }
}
