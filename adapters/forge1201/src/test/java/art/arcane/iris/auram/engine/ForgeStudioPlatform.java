package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.decoration.ForgeStudioPlacedBlocks;
import com.google.gson.JsonObject;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;

import java.nio.file.Path;

/** Test-only access to the same block parser and state wrappers used for Forge generation. */
public final class ForgeStudioPlatform {
    private ForgeStudioPlatform() {
    }

    public static JsonObject placedBlocks() {
        var access = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        Path root = Path.of(System.getProperty("java.io.tmpdir"), "iris-studio-export");
        try (var platform = ForgePlatform.bind(root, access, Thread.currentThread())) {
            return ForgeStudioPlacedBlocks.export();
        }
    }
}
