package art.arcane.iris.auram.probe;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Opt-in FULL chunk observations for disposable test servers. Coordinates are in chunks. */
public final class ChunkProbe {
    private static final String PROPERTY = "auramiris.probe";
    private static final int TIMEOUT_SECONDS = 120;
    private final Logger logger = LoggerFactory.getLogger("AuramIris/ChunkProbe");
    private final TicketType<ChunkPos> ticket = TicketType.create(
            "auramiris_probe", Comparator.comparingLong(ChunkPos::toLong), 20 * TIMEOUT_SECONDS);
    private Run active;

    private ChunkProbe() {}

    public static void register() {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        ChunkProbe probe = new ChunkProbe();
        MinecraftForge.EVENT_BUS.addListener(probe::start);
        MinecraftForge.EVENT_BUS.addListener(probe::loaded);
        MinecraftForge.EVENT_BUS.addListener(probe::tick);
        MinecraftForge.EVENT_BUS.addListener(probe::stopping);
        MinecraftForge.EVENT_BUS.addListener(probe::stopped);
    }

    private void start(ServerStartedEvent event) {
        active = new Run(event.getServer().overworld());
        try {
            active.start();
        } catch (RuntimeException failure) {
            finish(failure);
        }
    }

    private void loaded(ChunkEvent.Load event) {
        // Forge posts this before the FULL future resolves. Never inspect the level here.
        if (event.getLevel() instanceof ServerLevel level && active != null && active.level == level
                && event.getChunk().getPos().equals(active.pending)) {
            active.newChunk = event.isNewChunk();
        }
    }

    private void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !running(event.getServer())) {
            return;
        }
        try {
            if (!active.poll()) {
                return;
            }
        } catch (RuntimeException failure) {
            finish(failure);
            return;
        }
        finish(null);
    }

    private boolean running(MinecraftServer server) {
        return active != null && active.level.getServer() == server;
    }

    private void stopping(ServerStoppingEvent event) {
        if (running(event.getServer())) {
            finish(new IllegalStateException("Server stopping during probe"));
        }
    }

    private void stopped(ServerStoppedEvent event) {
        // The crash path can bypass ServerStoppingEvent and close the level first.
        if (running(event.getServer())) {
            active.write(new IllegalStateException("Server stopped during probe"));
            active = null;
        }
    }

    private void finish(RuntimeException failure) {
        Run run = active;
        active = null;
        if (run.pending != null) {
            run.report.addProperty("pendingX", run.pending.x);
            run.report.addProperty("pendingZ", run.pending.z);
        }
        try {
            run.release();
        } catch (RuntimeException cleanup) {
            if (failure == null) {
                failure = cleanup;
            } else {
                failure.addSuppressed(cleanup);
            }
        }
        run.write(failure);
    }

    private final class Run {
        private final ServerLevel level;
        private final ArrayDeque<ChunkPos> requests = new ArrayDeque<>();
        private final long started = System.nanoTime();
        private final JsonObject report = new JsonObject();
        private final JsonArray chunks = new JsonArray();
        private ChunkPos pending;
        private Boolean newChunk;
        private long requested;

        Run(ServerLevel level) {
            this.level = level;
        }

        void start() {
            int x = Integer.parseInt(System.getProperty(PROPERTY + ".centerX", "-1024"));
            int z = Integer.parseInt(System.getProperty(PROPERTY + ".centerZ", "-1024"));
            window(x, z);
            if (Boolean.getBoolean(PROPERTY + ".adjacent")) {
                window(x + 3, z);
            }
            var generator = level.getChunkSource().getGenerator();
            report.addProperty("schema", 1);
            report.addProperty("dimension", level.dimension().location().toString());
            report.addProperty("generator", generator.getTypeNameForDataFixer().orElseThrow().location().toString());
            report.addProperty("seed", level.getSeed());
            report.addProperty("minY", level.getMinBuildHeight());
            report.addProperty("maxYExclusive", level.getMaxBuildHeight());
            report.addProperty("seaLevel", generator.getSeaLevel());
            report.addProperty("centerX", x);
            report.addProperty("centerZ", z);
            report.addProperty("requested", requests.size());
            logger.info("AURAMIRIS_PROBE_START {}", report);
            request();
        }

        private void window(int x, int z) {
            // Keep every requested block within Minecraft's hard coordinate limits.
            int limit = Level.MAX_LEVEL_SIZE / 16;
            if (x <= -limit || x >= limit - 1 || z <= -limit || z >= limit - 1) {
                throw new IllegalArgumentException("3x3 outside world bounds at " + x + "," + z);
            }
            ChunkPos.rangeClosed(new ChunkPos(x, z), 1).forEachOrdered(requests::add);
        }

        private void request() {
            pending = requests.remove();
            newChunk = null;
            requested = System.nanoTime();
            // Radius zero is level 33 (FULL), without block or entity ticking.
            level.getChunkSource().addRegionTicket(ticket, pending, 0, pending);
        }

        boolean poll() {
            // Even getChunkFuture managed-blocks on this thread in 1.20.1.
            LevelChunk chunk = level.getChunkSource().getChunkNow(pending.x, pending.z);
            long ready = System.nanoTime();
            if (chunk == null) {
                if (ready - requested >= TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)) {
                    throw new IllegalStateException("Timed out awaiting FULL " + pending);
                }
                return false;
            }
            if (chunk.getStatus() != ChunkStatus.FULL || !pending.equals(chunk.getPos())) {
                throw new IllegalStateException("Unexpected chunk for " + pending);
            }

            JsonObject row = ChunkSnapshot.measure(chunk);
            row.addProperty("newChunk", newChunk);
            row.addProperty("readyNanos", ready - requested);
            row.addProperty("scanNanos", System.nanoTime() - ready);
            chunks.add(row);
            logger.info("AURAMIRIS_PROBE_CHUNK {} newChunk={} readyNanos={} scanNanos={}",
                    pending, newChunk, row.get("readyNanos"), row.get("scanNanos"));
            release();
            if (requests.isEmpty()) {
                return true;
            }
            request();
            return false;
        }

        void release() {
            if (pending != null) {
                level.getChunkSource().removeRegionTicket(ticket, pending, 0, pending);
                pending = null;
            }
        }

        void write(RuntimeException failure) {
            report.addProperty("elapsedNanos", System.nanoTime() - started);
            report.addProperty("complete", failure == null);
            report.add("chunks", chunks);
            if (failure != null) {
                report.addProperty("error", failure.toString());
            }
            try {
                Path output = Path.of(System.getProperty(PROPERTY + ".output",
                        "logs/auramiris-probe-" + UUID.randomUUID() + ".json")).toAbsolutePath().normalize();
                Files.createDirectories(output.getParent());
                Files.writeString(output, report.toString() + "\n", StandardOpenOption.CREATE_NEW);
                if (failure == null) {
                    logger.info("AURAMIRIS_PROBE_COMPLETE chunks={} output={}", chunks.size(), output);
                } else {
                    logger.error("AURAMIRIS_PROBE_FAILED chunks={} output={}", chunks.size(), output, failure);
                }
            } catch (IOException | RuntimeException error) {
                if (failure != null) {
                    error.addSuppressed(failure);
                }
                logger.error("AURAMIRIS_PROBE_FAILED cannot write report, chunks={}", chunks.size(), error);
            }
        }
    }
}
