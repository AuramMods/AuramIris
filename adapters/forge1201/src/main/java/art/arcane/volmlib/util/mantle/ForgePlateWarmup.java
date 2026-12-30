package art.arcane.volmlib.util.mantle;

/**
 * VolmLib 1.1.0.9 ships in the adapter jar. Its public chunk getters create missing slots.
 * Expose only the protected region read, with the same unload semaphore and I/O as Mantle.
 */
public final class ForgePlateWarmup {
    private ForgePlateWarmup() {}

    /** Called under an admitted engine lease on the maintenance worker. */
    public static void existing(art.arcane.volmlib.util.mantle.runtime.Mantle<?> mantle, int chunkX, int chunkZ) {
        int x = chunkX >> 5;
        int z = chunkZ >> 5;
        if (!mantle.isClosed() && !mantle.isChunkLoaded(chunkX, chunkZ) && mantle.hasTectonicPlate(x, z)) {
            MantleAccessSupport<?> access = mantle;
            access.accessRegion(x, z);
        }
    }
}
