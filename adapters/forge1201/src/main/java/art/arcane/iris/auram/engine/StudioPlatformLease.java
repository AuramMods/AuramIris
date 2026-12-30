package art.arcane.iris.auram.engine;

import art.arcane.iris.spi.IrisPlatform;
import net.minecraft.core.RegistryAccess;

import java.nio.file.Path;

/** Holds Forge for editor recovery and Apply even when the draft cannot open an engine. */
public final class StudioPlatformLease implements AutoCloseable {
    private final EnginePlatformLease lease;

    public StudioPlatformLease(Path studioRoot, RegistryAccess access, Thread serverThread) {
        lease = EnginePlatformLease.acquire(studioRoot, access, serverThread, true);
    }

    public IrisPlatform platform() {
        return lease.platform();
    }

    @Override
    public void close() {
        lease.close();
    }
}
