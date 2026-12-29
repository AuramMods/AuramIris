package art.arcane.iris.auram.probe;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;

/** Build and validate the entire request list before taking the first ticket. */
record ProbeTargets(ChunkPos center, List<ChunkPos> positions) {
    private static final int LIMIT = Level.MAX_LEVEL_SIZE / 16;
    private static final int MAX_TARGETS = 24;

    static ProbeTargets read(Properties properties) {
        String targets = properties.getProperty("auramiris.probe.targets");
        if (targets != null) {
            return new ProbeTargets(null, parse(targets));
        }
        int x = Integer.parseInt(properties.getProperty("auramiris.probe.centerX", "-1024"));
        int z = Integer.parseInt(properties.getProperty("auramiris.probe.centerZ", "-1024"));
        List<ChunkPos> requests = new ArrayList<>();
        window(requests, x, z);
        if (Boolean.parseBoolean(properties.getProperty("auramiris.probe.adjacent"))) {
            window(requests, x + 3, z);
        }
        return new ProbeTargets(new ChunkPos(x, z), List.copyOf(requests));
    }

    private static void window(List<ChunkPos> requests, int x, int z) {
        if (x <= -LIMIT || x >= LIMIT - 1 || z <= -LIMIT || z >= LIMIT - 1) {
            throw new IllegalArgumentException("3x3 outside world bounds at " + x + "," + z);
        }
        ChunkPos.rangeClosed(new ChunkPos(x, z), 1).forEachOrdered(requests::add);
    }

    private static List<ChunkPos> parse(String value) {
        var positions = new LinkedHashSet<ChunkPos>();
        for (String entry : value.split(";", -1)) {
            String[] pair = entry.split(",", -1);
            if (pair.length != 2) {
                throw invalid(entry);
            }
            int x;
            int z;
            try {
                x = Integer.parseInt(pair[0].strip());
                z = Integer.parseInt(pair[1].strip());
            } catch (NumberFormatException badInteger) {
                throw invalid(entry);
            }
            if (x < -LIMIT || x >= LIMIT || z < -LIMIT || z >= LIMIT) {
                throw new IllegalArgumentException("auramiris.probe.targets outside world bounds at " + x + "," + z);
            }
            positions.add(new ChunkPos(x, z));
            if (positions.size() > MAX_TARGETS) {
                throw new IllegalArgumentException("auramiris.probe.targets allows at most " + MAX_TARGETS + " distinct chunks");
            }
        }
        return List.copyOf(positions);
    }

    private static IllegalArgumentException invalid(String entry) {
        return new IllegalArgumentException("Invalid auramiris.probe.targets entry '" + entry
                + "' (expected signed chunk coordinates x,z separated by ';')");
    }

    void describe(JsonObject report) {
        report.addProperty("centerX", center == null ? null : center.x);
        report.addProperty("centerZ", center == null ? null : center.z);
        if (center == null) {
            JsonArray targets = new JsonArray();
            for (ChunkPos pos : positions) {
                JsonObject target = new JsonObject();
                target.addProperty("x", pos.x);
                target.addProperty("z", pos.z);
                targets.add(target);
            }
            report.add("targets", targets);
        }
        report.addProperty("requested", positions.size());
    }
}
