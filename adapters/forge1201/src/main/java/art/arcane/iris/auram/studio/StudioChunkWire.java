package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;

/** One uncompressed probe ChunkDump v1 record for Studio's Chunk.read. */
public final class StudioChunkWire {
    private StudioChunkWire() {}

    /** Supply the same pack and signed chunk indices used to generate this snapshot. */
    public static byte[] encode(AuramEngine.Pack pack, int chunkX, int chunkZ, AuramEngine.Terrain terrain) {
        return encode(pack, chunkX, chunkZ, terrain::block, terrain::biome);
    }

    @FunctionalInterface
    interface Cells {
        String get(int localX, int worldY, int localZ);
    }

    static byte[] encode(AuramEngine.Pack pack, int chunkX, int chunkZ, Cells blocks, Cells biomes) {
        int height = pack.height();
        if (height < 1 || height > 4064 || (long) pack.minY() + height - 1 > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid Studio volume at Y " + pack.minY() + " with height " + height);
        }

        int size = 256 * height;
        var bytes = new ByteArrayOutputStream(2 * size + 4096);
        try (var out = new DataOutputStream(bytes)) {
            out.writeBytes("IRISDUMP");
            out.writeInt(1);
            writeKey(out, pack.dimensionKey());
            out.writeLong(pack.seed());
            out.writeInt(pack.minY());
            out.writeInt(height);
            out.writeByte(1);
            out.writeInt(chunkX);
            out.writeInt(chunkZ);

            char[] indices = new char[size];
            writePalette(out, pack, blocks, indices);
            // Chunk.read stops at the end of the blocks. Keep the complete probe tail for biome readers.
            writePalette(out, pack, biomes, indices);
            out.writeByte(0);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot encode Studio chunk " + chunkX + "," + chunkZ, failure);
        }
        return bytes.toByteArray();
    }

    private static void writePalette(DataOutputStream out, AuramEngine.Pack pack, Cells cells, char[] indices)
            throws IOException {
        var palette = new LinkedHashMap<String, Character>();
        int i = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = 0; y < pack.height(); y++) {
                    String key = cells.get(x, pack.minY() + y, z);
                    Character index = palette.get(key);
                    if (index == null) {
                        if (palette.size() == 65_535) {
                            throw new IllegalArgumentException("Studio palette exceeds 65535 entries");
                        }
                        index = (char) palette.size();
                        palette.put(key, index);
                    }
                    indices[i++] = index;
                }
            }
        }

        out.writeInt(palette.size());
        for (String key : palette.keySet()) writeKey(out, key);
        if (palette.size() <= 256) {
            byte[] narrow = new byte[indices.length];
            for (int j = 0; j < indices.length; j++) narrow[j] = (byte) indices[j];
            out.write(narrow);
        } else {
            byte[] wide = new byte[2 * indices.length];
            ByteBuffer.wrap(wide).asCharBuffer().put(indices);
            out.write(wide);
        }
    }

    private static void writeKey(DataOutputStream out, String key) throws IOException {
        // Probe uses modified UTF-8, Dart uses UTF-8. They agree except for NUL and surrogate units.
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing Studio palette or dimension key");
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == 0 || Character.isSurrogate(c)) {
                throw new IllegalArgumentException("Key cannot round-trip through both probe and Studio");
            }
        }
        out.writeUTF(key);
    }
}
