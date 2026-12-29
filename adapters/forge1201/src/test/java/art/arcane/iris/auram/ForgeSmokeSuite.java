package art.arcane.iris.auram;

import art.arcane.iris.auram.engine.AuramEngineSmoke;
import art.arcane.iris.auram.probe.ChunkProbeTest;
import art.arcane.iris.auram.survey.BiomeSurveySmoke;

/** Java 17 regression suite using the mapped adapter and the shipped engine. */
public final class ForgeSmokeSuite {
    private ForgeSmokeSuite() {}

    public static void main(String[] args) throws Exception {
        AuramEngineSmoke.main(args);
        ChunkProbeTest.main(args);
        BiomeSurveySmoke.main(args);
    }
}
