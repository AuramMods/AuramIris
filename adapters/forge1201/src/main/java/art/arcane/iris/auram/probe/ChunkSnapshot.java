package art.arcane.iris.auram.probe;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.IntSummaryStatistics;
import java.util.Map;
import java.util.TreeMap;

/** Reads the FULL chunk's stored palettes and heightmaps without querying or priming the level. */
final class ChunkSnapshot {
    private static final Heightmap.Types[] MAPS = {
            Heightmap.Types.WORLD_SURFACE, Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    };

    private ChunkSnapshot() {}

    static JsonObject measure(LevelChunk chunk, boolean includeContent) {
        ChunkContent content = includeContent ? new ChunkContent() : null;
        JsonObject row = new JsonObject();
        row.addProperty("x", chunk.getPos().x);
        row.addProperty("z", chunk.getPos().z);
        row.addProperty("status", "FULL");

        MessageDigest blocks = sha256();
        MessageDigest biomes = sha256();
        Map<BlockState, byte[]> palette = new IdentityHashMap<>();
        Map<String, Integer> biomeCounts = new TreeMap<>();
        int[][] highest = new int[MAPS.length][256];
        for (int[] columns : highest) {
            Arrays.fill(columns, chunk.getMinBuildHeight() - 1);
        }
        int nonAir = 0;
        int fluids = 0;
        int baseY = chunk.getMinBuildHeight();
        // Both streams visit ascending Y, Z, X (X fastest), including all-air sections.
        for (LevelChunkSection section : chunk.getSections()) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        blocks.update(palette.computeIfAbsent(state, ChunkSnapshot::encode));
                        if (!state.isAir()) {
                            nonAir++;
                            if (content != null) {
                                content.block(x, baseY + y, z, state);
                            }
                        }
                        if (!state.getFluidState().isEmpty()) {
                            fluids++;
                        }
                        for (int i = 0; i < MAPS.length; i++) {
                            if (MAPS[i].isOpaque().test(state)) {
                                highest[i][z * 16 + x] = baseY + y;
                            }
                        }
                    }
                }
            }
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        String key = section.getNoiseBiome(x, y, z).unwrapKey().orElseThrow().location().toString();
                        biomes.update(line(key));
                        biomeCounts.merge(key, 1, Integer::sum);
                    }
                }
            }
            baseY += 16;
        }

        row.addProperty("blockStateSha256", hex(blocks));
        row.addProperty("biomeSha256", hex(biomes));
        row.addProperty("distinctBlockStates", palette.size());
        row.addProperty("nonAirBlocks", nonAir);
        row.addProperty("fluidBlocks", fluids);
        JsonObject counts = new JsonObject();
        biomeCounts.forEach(counts::addProperty);
        row.add("biomeQuarts", counts);
        heights(chunk, highest, row);
        if (content != null) {
            row.add("content", content.report(chunk));
        }
        return row;
    }

    private static void heights(LevelChunk chunk, int[][] highest, JsonObject row) {
        MessageDigest digest = sha256();
        JsonObject maps = new JsonObject();
        for (int i = 0; i < MAPS.length; i++) {
            Heightmap.Types type = MAPS[i];
            // ChunkAccess.getHeight creates a missing map. Read only already present maps.
            if (!chunk.hasPrimedHeightmap(type)) {
                throw new IllegalStateException("Missing FULL heightmap " + type + " at " + chunk.getPos());
            }
            digest.update(line(type.getSerializationKey()));
            JsonArray columns = new JsonArray(256);
            IntSummaryStatistics stats = new IntSummaryStatistics();
            int mismatches = 0;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int y = chunk.getHeight(type, x, z);
                    columns.add(y);
                    digest.update(line(Integer.toString(y)));
                    stats.accept(y);
                    if (y != highest[i][z * 16 + x]) {
                        mismatches++;
                    }
                }
            }
            JsonObject values = new JsonObject();
            values.addProperty("min", stats.getMin());
            values.addProperty("max", stats.getMax());
            values.addProperty("mean", stats.getAverage());
            values.addProperty("mismatchedColumns", mismatches);
            values.add("highestY", columns);
            maps.add(type.getSerializationKey(), values);
        }
        row.addProperty("heightmapSha256", hex(digest));
        row.add("heightmaps", maps);
    }

    private static byte[] encode(BlockState state) {
        // BlockStateParser serializes unregistered holders as air. Reject them instead.
        state.getBlockHolder().unwrapKey().orElseThrow();
        return line(BlockStateParser.serialize(state));
    }

    private static byte[] line(String value) {
        return (value + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }
}
