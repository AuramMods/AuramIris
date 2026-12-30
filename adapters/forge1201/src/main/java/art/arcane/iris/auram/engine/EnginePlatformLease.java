package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import net.minecraft.core.RegistryAccess;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Engines share Forge's process-wide bindings, never one another's world, loader or mantle. */
final class EnginePlatformLease implements AutoCloseable {
    private static Binding active;

    private static final class Binding {
        final ForgePlatform platform;
        final RegistryAccess access;
        final Thread serverThread;
        final Path temporaryRoot;
        int users;

        Binding(ForgePlatform platform, RegistryAccess access, Thread serverThread, Path temporaryRoot) {
            this.platform = platform;
            this.access = access;
            this.serverThread = serverThread;
            this.temporaryRoot = temporaryRoot;
        }
    }

    private final ForgePlatform platform;
    private final Binding owner;
    private boolean released;

    private EnginePlatformLease(ForgePlatform platform, Binding owner) {
        this.platform = platform;
        this.owner = owner;
        if (owner != null) owner.users++;
    }

    static synchronized EnginePlatformLease acquire(Path root, RegistryAccess access, Thread serverThread,
                                                     boolean preview) {
        if (preview && IrisPlatforms.getOrNull() instanceof ForgePlatform existing) {
            // A Studio service can also own the outer binding on a Normal world.
            if (active == null) return new EnginePlatformLease(existing, null);
            if (existing != active.platform || access != active.access || serverThread != active.serverThread) {
                throw new IllegalStateException("Preview belongs to a different Forge server");
            }
            return new EnginePlatformLease(existing, active);
        }

        // Standalone previews can overlap during reload. The first session's caller may remove its
        // disposable world before the second one closes, so give shared settings their own lifetime.
        Path temporary = preview ? temporaryDirectory(null) : null;
        try {
            ForgePlatform platform = ForgePlatform.bind(temporary == null ? root.resolve("iris") : temporary,
                    access, serverThread);
            active = new Binding(platform, access, serverThread, temporary);
            return new EnginePlatformLease(platform, active);
        } catch (RuntimeException | Error failure) {
            try {
                removeTemporary(temporary);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    ForgePlatform platform() {
        return platform;
    }

    static Path temporaryDirectory(Path parent) {
        try {
            return parent == null ? Files.createTempDirectory("auram-preview-platform-")
                    : Files.createTempDirectory(parent, "auram-preview-world-");
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot create Iris preview storage", failure);
        }
    }

    static void removeTemporary(Path root) {
        if (root == null) return;
        try {
            AtomicDirectoryPublisher.deleteTree(root);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot remove Iris preview storage " + root, failure);
        }
    }

    @Override
    public void close() {
        synchronized (EnginePlatformLease.class) {
            if (released || owner == null) return;
            released = true;
            if (--owner.users == 0) {
                active = null;
                try {
                    platform.close();
                } finally {
                    removeTemporary(owner.temporaryRoot);
                }
            }
        }
    }
}
