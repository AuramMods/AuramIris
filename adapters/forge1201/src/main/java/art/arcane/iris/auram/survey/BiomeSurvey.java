package art.arcane.iris.auram.survey;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.function.IntBinaryOperator;

/** Opt-in noise biome observations. Never request chunks, heightmaps or structure starts. */
public final class BiomeSurvey {
    private static final String PROPERTY = "auramiris.survey";
    private MinecraftServer server;
    private SurveyRun active;
    private Path output;

    private BiomeSurvey() {}

    public static void register() {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        var survey = new BiomeSurvey();
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, survey::start);
        MinecraftForge.EVENT_BUS.addListener(survey::tick);
        MinecraftForge.EVENT_BUS.addListener(survey::stopping);
        MinecraftForge.EVENT_BUS.addListener(survey::stopped);
    }

    static boolean profileEnabled(String generatorId) {
        return Boolean.getBoolean(PROPERTY + ".profile") && "irisworldgen:iris".equals(generatorId);
    }

    private void start(ServerStartedEvent event) {
        try {
            var level = event.getServer().overworld();
            var chunks = level.getChunkSource();
            var generator = chunks.getGenerator();
            // Match ServerLevel.getUncachedNoiseBiome, including any provider installed during startup.
            boolean structures = event.getServer().getWorldData().worldGenOptions().generateStructures();
            String generatorId = generator.getTypeNameForDataFixer()
                    .map(key -> key.location().toString()).orElse("@unregistered");
            var profile = profileEnabled(generatorId) && generator instanceof IntBinaryOperator ground
                    ? new SurveyProfile(ground, generator.getSeaLevel()) : null;
            var run = new SurveyRun(level.getSeed(), generator.getBiomeSource(), chunks.randomState().sampler(),
                    structures ? chunks.getGeneratorState().possibleStructureSets() : List.of(),
                    Integer.getInteger(PROPERTY + ".samples", 4096),
                    Integer.getInteger(PROPERTY + ".timeoutSeconds", 60), System::nanoTime, profile);
            run.report.addProperty("generator", generatorId);
            run.report.addProperty("generatorClass", generator.getClass().getName());
            run.report.addProperty("generateStructures", structures);
            output = event.getServer().getWorldPath(LevelResource.ROOT).resolve("auramiris/diagnostics/biome-survey.json");
            server = event.getServer();
            active = run;
            LogUtils.getLogger().info("AURAMIRIS_SURVEY_START seed={} columns={}", level.getSeed(), run.limit);
        } catch (RuntimeException failure) {
            LogUtils.getLogger().error("AURAMIRIS_SURVEY_FAILED during startup, previous report is stale", failure);
        }
    }

    private void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || event.getServer() != server) {
            return;
        }
        try {
            if (active.tick()) {
                finish(active.complete() ? "complete" : "timeout");
            }
        } catch (RuntimeException failure) {
            LogUtils.getLogger().error("AURAMIRIS_SURVEY_FAILED sampling biomes", failure);
            active.report.addProperty("error", failure.toString());
            finish("failed");
        }
    }

    private void stopping(ServerStoppingEvent event) {
        if (event.getServer() == server) {
            finish("stopping");
        }
    }

    private void stopped(ServerStoppedEvent event) {
        if (event.getServer() == server) {
            finish("stopped");
        }
    }

    private void finish(String status) {
        var run = active;
        active = null;
        server = null;
        try {
            write(output, run.result(status));
            if ("complete".equals(status)) {
                LogUtils.getLogger().info("AURAMIRIS_SURVEY_COMPLETE columns={} output={}", run.columns, output);
            } else {
                LogUtils.getLogger().warn("AURAMIRIS_SURVEY_INCOMPLETE status={} columns={} output={}",
                        status, run.columns, output);
            }
        } catch (IOException | RuntimeException failure) {
            LogUtils.getLogger().error("AURAMIRIS_SURVEY_FAILED writing report, previous report is stale", failure);
        }
    }

    static void write(Path file, JsonObject report) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "biome-survey-", ".tmp");
        try {
            Files.writeString(temp, report + "\n");
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
