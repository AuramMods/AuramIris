package art.arcane.iris.auram;

import art.arcane.iris.auram.command.IrisCommandsSmoke;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.ForgeInitialMarkerSmoke;
import art.arcane.iris.auram.engine.ForgeLootCompatibilitySmoke;
import art.arcane.iris.auram.engine.ForgeMarkerLootSmoke;
import art.arcane.iris.auram.engine.ForgeMarkerMobsSmoke;
import art.arcane.iris.auram.engine.ForgeRepeatMarkerSmoke;
import art.arcane.iris.auram.engine.ForgeTileLifecycleSmoke;
import art.arcane.iris.auram.engine.ForgeWorldHooksSmoke;
import art.arcane.iris.auram.engine.NaturalColumnsSmoke;
import art.arcane.iris.auram.engine.RelicPlannerSmoke;
import art.arcane.iris.auram.engine.RiverFieldTest;
import art.arcane.iris.auram.generator.IrisBiomeSourceSmoke;
import art.arcane.iris.auram.generator.IrisGeneratorSmoke;
import art.arcane.iris.auram.generator.IrisHabitatBindingSmoke;
import art.arcane.iris.auram.generator.IrisNativeSpawnSmoke;
import art.arcane.iris.auram.generator.IrisOreProjectionSmoke;
import art.arcane.iris.auram.halls.HallVaultSmoke;
import art.arcane.iris.auram.halls.HallWaveSmoke;
import art.arcane.iris.auram.objects.ObjectAtlasSmoke;
import art.arcane.iris.auram.objects.ObjectFitSmoke;
import art.arcane.iris.auram.probe.ChunkProbeTest;
import art.arcane.iris.auram.structure.CampPieceSmoke;
import art.arcane.iris.auram.structure.HabitatStructureModifierSmoke;
import art.arcane.iris.auram.structure.IrisCampSmoke;
import art.arcane.iris.auram.structure.IrisRelicSmoke;
import art.arcane.iris.auram.structure.RelicPieceSmoke;
import art.arcane.iris.auram.studio.StudioChunkWireSmoke;
import art.arcane.iris.auram.studio.StudioPreviewSessionSmoke;
import art.arcane.iris.auram.studio.StudioWorkspaceSmoke;
import art.arcane.iris.auram.survey.BiomeSurveySmoke;
import art.arcane.iris.auram.survey.SurveyProfileSmoke;

/** Java 17 regression suite using the mapped adapter and the shipped engine. */
public final class ForgeSmokeSuite {
    private ForgeSmokeSuite() {}

    public static void main(String[] args) throws Exception {
        AuramEngineSmoke.main(args);
        NaturalColumnsSmoke.main(args);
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

        // Use the shipped Hall profiles and keep Studio wire fixtures in memory.
        String[] noArgs = new String[0];
        HallVaultSmoke.main(noArgs);
        HallWaveSmoke.main(noArgs);
        StudioWorkspaceSmoke.main(noArgs);
        StudioPreviewSessionSmoke.main(noArgs);
        StudioChunkWireSmoke.main(noArgs);
        ForgeLootCompatibilitySmoke.main(noArgs);
        ForgeMarkerLootSmoke.main(noArgs);
        ForgeMarkerMobsSmoke.main(noArgs);
        ForgeWorldHooksSmoke.main(noArgs);
        ForgeInitialMarkerSmoke.main(noArgs);
        ForgeRepeatMarkerSmoke.main(noArgs);
        IrisNativeSpawnSmoke.main(noArgs);
    }
}
