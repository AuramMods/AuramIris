package art.arcane.iris.auram.survey;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.world.level.ChunkPos;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** One row per completed pair, including repeated visits. The survey's column limit bounds the report. */
final class SurveyAssignments {
    private final Map<String, Integer> indices = new HashMap<>();
    private final JsonArray palette = new JsonArray();
    private final JsonArray rows = new JsonArray();
    private final Fingerprint all = new Fingerprint();
    private final Fingerprint lattice = new Fingerprint();
    private final Fingerprint randomSpread = new Fingerprint();

    void add(int x, int z, String upper, String lower, int setIndex) {
        var row = new JsonArray();
        row.add(x);
        row.add(z);
        row.add(index(upper));
        row.add(index(lower));
        if (setIndex >= 0) {
            row.add(setIndex);
        }
        rows.add(row);

        // Hash names, never palette or registry ordinals. Resource IDs contain neither tabs nor newlines.
        String prefix = x + "\t" + z + "\t";
        byte[] surface = (prefix + "64\t" + upper + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] underground = (prefix + "-32\t" + lower + "\n").getBytes(StandardCharsets.UTF_8);
        all.update(surface, underground);
        (setIndex < 0 ? lattice : randomSpread).update(surface, underground);
    }

    ChunkPos position(int visit) {
        var row = rows.get(visit).getAsJsonArray();
        return new ChunkPos(row.get(0).getAsInt(), row.get(1).getAsInt());
    }

    private int index(String id) {
        return indices.computeIfAbsent(id, key -> {
            palette.add(key);
            return palette.size() - 1;
        });
    }

    JsonObject finish() {
        var result = new JsonObject();
        result.add("palette", palette);
        result.add("rows", rows);
        result.add("all", all.finish());
        result.add("lattice", lattice.finish());
        result.add("randomSpread", randomSpread.finish());
        return result;
    }

    private static final class Fingerprint {
        private final MessageDigest surface = sha256();
        private final MessageDigest underground = sha256();
        private int columns;

        void update(byte[] upper, byte[] lower) {
            surface.update(upper);
            underground.update(lower);
            columns++;
        }

        JsonObject finish() {
            var result = new JsonObject();
            result.addProperty("columns", columns);
            result.addProperty("atY64Sha256", HexFormat.of().formatHex(surface.digest()));
            result.addProperty("atY-32Sha256", HexFormat.of().formatHex(underground.digest()));
            return result;
        }

        private static MessageDigest sha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }
}
