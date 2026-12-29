package art.arcane.iris.auram.engine;

/**
 * The v1 block-column contract with AuramTerrain. From low to high, three signed 16-bit
 * inclusive world heights (solid ground, standing water, occupied top), an 8-bit role
 * (1 for a wet channel, otherwise 0), and an 8-bit version. Dry columns repeat ground.
 */
public final class TerrainColumn {
    public static final int WATER_TOP = 62;
    private static final long VERSION = 1L << 56;
    private static final long CHANNEL = 1L << 48;

    private TerrainColumn() {}

    public static long pack(int groundY, boolean channel) {
        if ((short) groundY != groundY) {
            throw new IllegalArgumentException("Ground Y outside column range: " + groundY);
        }
        long top = Math.max(WATER_TOP, groundY);
        return VERSION | (channel && groundY < WATER_TOP ? CHANNEL : 0L)
                | (top << 32) | (top << 16) | (groundY & 0xffffL);
    }

    public static int groundY(long column) {
        return (short) column;
    }

    public static int waterY(long column) {
        return (short) (column >>> 16);
    }

    public static int topY(long column) {
        return (short) (column >>> 32);
    }

    public static boolean channel(long column) {
        return (column & CHANNEL) != 0;
    }
}
