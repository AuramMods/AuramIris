package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.studio.StudioExports;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;

/** The sole import boundary. Vanilla retains the locked access only after publication succeeds. */
public final class StudioWorldPin {
    private StudioWorldPin() {}

    public static Optional<LevelStorageAccess> publish(Optional<LevelStorageAccess> allocated,
            ChunkGenerator selected, ChunkGenerator live, UUID owner, long seed, Supplier<Path> irisRoot,
            Consumer<Exception> failure) {
        if (allocated.isEmpty() || (!studio(selected) && !studio(live))) return allocated;
        var storage = allocated.get();
        try {
            if (!(selected instanceof IrisChunkGenerator iris)) {
                throw new IllegalStateException("Studio selection changed during world creation");
            }
            String fingerprint = iris.consumeStudioRequest(live, owner);
            // A stale target name must not put an export into an existing save. Absence
            // of metadata grants no authority. Only the consumed request above can do that.
            rejectExisting(storage.getLevelPath(LevelResource.LEVEL_DATA_FILE));
            rejectExisting(storage.getLevelPath(LevelResource.OLD_LEVEL_DATA_FILE));
            Path world = storage.getLevelPath(LevelResource.ROOT).toAbsolutePath().normalize();
            StudioExports.publish(world, irisRoot.get(), owner, fingerprint, seed);
            return allocated;
        } catch (IOException | RuntimeException problem) {
            try {
                storage.close();
            } catch (IOException | RuntimeException close) {
                problem.addSuppressed(close);
            }
            failure.accept(problem);
            return Optional.empty();
        }
    }

    private static boolean studio(ChunkGenerator generator) {
        return generator instanceof IrisChunkGenerator iris && iris.studioFingerprint().isPresent();
    }

    private static void rejectExisting(Path metadata) throws IOException {
        try {
            Files.readAttributes(metadata, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return;
        }
        throw new IOException("Refusing to replace existing world metadata at " + metadata);
    }
}
