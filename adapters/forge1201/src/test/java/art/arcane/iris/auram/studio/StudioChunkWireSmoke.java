package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.AuramEngine;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Standalone codec checks. Optionally write the two cross-language fixtures to a fresh directory. */
public final class StudioChunkWireSmoke {
    private static final StudioChunkWire.Cells AIR = (x, y, z) -> "minecraft:air";
    private static final StudioChunkWire.Cells PLAINS = (x, y, z) -> "minecraft:plains";

    private StudioChunkWireSmoke() {}

    public static void main(String[] args) throws Exception {
        Path output = args.length == 0 ? null : Files.createDirectories(Path.of(args[0]));
        fixture(output, "narrow", -9_007_199_254_740_993L, 256, 257,
                "ad5079e2d8d899b0f7fae98520e461c534925294ded5a90d6c51f5343fd457aa");
        fixture(output, "wide", Long.MAX_VALUE, 257, 256,
                "cc0f9ea30661ff703e65c25e4077a3f2cd2d3765fd9a30d07ecf5f52348fbf49");

        var one = pack(Long.MIN_VALUE, -256, 1);
        var bytes = StudioChunkWire.encode(one, 7, -9, AIR, PLAINS);
        verify(bytes, one, 7, -9, AIR, PLAINS);
        reject(pack(0, 0, 0), AIR);
        reject(pack(0, 0, 4065), AIR);
        reject(pack(0, Integer.MAX_VALUE, 2), AIR);
        reject(one, (x, y, z) -> "bad\0key");
        reject(one, (x, y, z) -> "bad\uD83C\uDF0D");
        var limit = pack(0, 0, 256);
        StudioChunkWire.Cells unique = (x, y, z) -> "mod:b" + ((x * 16 + z) * 256 + y);
        StudioChunkWire.Cells atLimit = (x, y, z) -> x == 15 && z == 15 && y == 255 ? "mod:b0" : unique.get(x, y, z);
        verify(StudioChunkWire.encode(limit, 0, 0, atLimit, PLAINS), limit, 0, 0, atLimit, PLAINS);
        reject(limit, unique);
        System.out.println("PASS StudioChunkWire signed headers, states, biomes, both index widths and limits");
    }

    private static AuramEngine.Pack pack(long seed, int minY, int height) {
        return new AuramEngine.Pack(Path.of("."), "overworld", seed, minY, height, height, 62);
    }

    private static void fixture(Path output, String name, long seed, int blocks, int biomes, String sha256)
            throws Exception {
        var pack = pack(seed, -64, 1088);
        String[] states = new String[blocks], keys = new String[biomes];
        for (int i = 0; i < blocks; i++) states[i] = "mod:beam[axis=x,variant=" + i + "]";
        for (int i = 0; i < biomes; i++) keys[i] = "iris:biomes/test_" + i;
        StudioChunkWire.Cells block = (x, y, z) -> states[offset(x, y, z) % blocks];
        StudioChunkWire.Cells biome = (x, y, z) -> keys[offset(x, y, z) * 7 % biomes];
        byte[] raw = StudioChunkWire.encode(pack, -37, 91, block, biome);
        verify(raw, pack, -37, 91, block, biome);
        // Independent v1 reference with probe first-seen ordering and Dart's big-endian unsigned indices.
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        require(sha256.equals(actual), "Unexpected " + name + " fixture digest " + actual);
        if (output != null) Files.write(output.resolve(name + ".bin"), raw, StandardOpenOption.CREATE_NEW);
    }

    private static int offset(int x, int y, int z) {
        return (x * 16 + z) * 1088 + y + 64;
    }

    static void verify(byte[] raw, AuramEngine.Pack pack, int cx, int cz,
                       StudioChunkWire.Cells blocks, StudioChunkWire.Cells biomes) {
        var data = ByteBuffer.wrap(raw);
        require(data.getLong() == 0x4952495344554D50L && data.getInt() == 1, "IRISDUMP version");
        require(text(data).equals(pack.dimensionKey()), "dimension");
        long seed = ((long) data.getInt() << 32) + Integer.toUnsignedLong(data.getInt());
        require(seed == pack.seed(), "signed seed");
        require(data.getInt() == pack.minY() && data.getInt() == pack.height(), "Y bounds");
        require(data.get() == 1 && data.getInt() == cx && data.getInt() == cz, "signed chunk coordinates");
        verifyPalette(data, pack, blocks);
        verifyPalette(data, pack, biomes);
        require(data.get() == 0 && !data.hasRemaining(), "single record terminator");
    }

    private static void verifyPalette(ByteBuffer data, AuramEngine.Pack pack, StudioChunkWire.Cells expected) {
        int count = data.getInt();
        require(count >= 1 && count <= 65535, "palette count");
        String[] keys = new String[count];
        for (int i = 0; i < count; i++) keys[i] = text(data);
        for (int i = 0; i < pack.height() * 256; i++) {
            int column = i / pack.height();
            int x = column / 16, z = column % 16, y = pack.minY() + i % pack.height();
            int index = count > 256 ? Short.toUnsignedInt(data.getShort()) : Byte.toUnsignedInt(data.get());
            if (index >= count || !keys[index].equals(expected.get(x, y, z))) {
                throw new AssertionError("Wrong key at " + x + "," + y + "," + z);
            }
        }
    }

    private static String text(ByteBuffer data) {
        byte[] bytes = new byte[Short.toUnsignedInt(data.getShort())];
        data.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void reject(AuramEngine.Pack pack, StudioChunkWire.Cells blocks) {
        try {
            StudioChunkWire.encode(pack, 0, 0, blocks, PLAINS);
            throw new AssertionError("Invalid dump accepted");
        } catch (IllegalArgumentException expected) {
            // The renderer or probe cannot represent this input.
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
