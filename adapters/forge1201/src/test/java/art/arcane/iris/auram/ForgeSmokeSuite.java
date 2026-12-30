package art.arcane.iris.auram;

import art.arcane.iris.auram.command.IrisCommandsSmoke;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.ForgeTileLifecycleSmoke;
import art.arcane.iris.auram.engine.RelicPlannerSmoke;
import art.arcane.iris.auram.engine.RiverFieldTest;
import art.arcane.iris.auram.generator.IrisBiomeSourceSmoke;
import art.arcane.iris.auram.generator.IrisGeneratorSmoke;
import art.arcane.iris.auram.generator.IrisHabitatBindingSmoke;
import art.arcane.iris.auram.generator.IrisOreProjectionSmoke;
import art.arcane.iris.auram.objects.ObjectAtlasSmoke;
import art.arcane.iris.auram.objects.ObjectFitSmoke;
import art.arcane.iris.auram.probe.ChunkProbeTest;
import art.arcane.iris.auram.structure.CampPieceSmoke;
import art.arcane.iris.auram.structure.HabitatStructureModifierSmoke;
import art.arcane.iris.auram.structure.IrisCampSmoke;
import art.arcane.iris.auram.structure.IrisRelicSmoke;
import art.arcane.iris.auram.structure.RelicPieceSmoke;
import art.arcane.iris.auram.survey.BiomeSurveySmoke;
import art.arcane.iris.auram.survey.SurveyProfileSmoke;

/** Java 17 regression suite using the mapped adapter and the shipped engine. */
public final class ForgeSmokeSuite {
    private ForgeSmokeSuite() {}

    public static void main(String[] args) throws Exception {
        AuramEngineSmoke.main(args);
        ForgeTileLifecycleSmoke.main(args);
        IrisCommandsSmoke.main(args);
        ChunkProbeTest.main(args);
        BiomeSurveySmoke.main(args);
        RiverFieldTest.main(args);
        SurveyProfileSmoke.main(args);
        IrisGeneratorSmoke.main(args);
        IrisBiomeSourceSmoke.run();
        IrisHabitatBindingSmoke.run();
        IrisOreProjectionSmoke.run();
        ObjectAtlasSmoke.main(args);
        ObjectFitSmoke.main(args);
        IrisCampSmoke.run();
        IrisRelicSmoke.run();
        HabitatStructureModifierSmoke.run();
        CampPieceSmoke.main(args);
        RelicPlannerSmoke.run();
        RelicPieceSmoke.main(args);
    }
}
