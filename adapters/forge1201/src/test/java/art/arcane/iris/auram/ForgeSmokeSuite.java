package art.arcane.iris.auram;

import art.arcane.iris.auram.command.IrisCommandsSmoke;
import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.engine.RiverFieldTest;
import art.arcane.iris.auram.generator.IrisGeneratorSmoke;
import art.arcane.iris.auram.probe.ChunkProbeTest;
import art.arcane.iris.auram.survey.BiomeSurveySmoke;
import art.arcane.iris.auram.survey.SurveyProfileSmoke;

/** Java 17 regression suite using the mapped adapter and the shipped engine. */
public final class ForgeSmokeSuite {
    private ForgeSmokeSuite() {}

    public static void main(String[] args) throws Exception {
        AuramEngineSmoke.main(args);
        IrisCommandsSmoke.main(args);
        ChunkProbeTest.main(args);
        BiomeSurveySmoke.main(args);
        RiverFieldTest.main(args);
        SurveyProfileSmoke.main(args);
        IrisGeneratorSmoke.main(args);
    }
}
