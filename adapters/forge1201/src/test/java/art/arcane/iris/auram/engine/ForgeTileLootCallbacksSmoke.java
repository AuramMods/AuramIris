package art.arcane.iris.auram.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Static smoke fixture for the Forge callback overlay. It never opens Forge or a world. */
public final class ForgeTileLootCallbacksSmoke {
    private ForgeTileLootCallbacksSmoke() {
    }

    public static void main(String[] args) throws Exception {
        checkPublicContract();
        Path source = locateSource(args);
        String code = Files.readString(source);
        checkTileSafety(code);
        checkOriginalLootPath(code);
        checkRetrySafety(code);
        System.out.println("PASS Forge tile, native loot and retry safety contract");
    }

    private static void checkPublicContract() throws NoSuchMethodException {
        Class<?> callbacks = ForgeTileLootCallbacks.class;
        require(callbacks.getMethod("callbacks").getReturnType()
                        == DeferredChunkWriteProcessor.Callbacks.class,
                "callbacks() return type");
        require(callbacks.getMethod("callbacks", DeferredChunkWriteProcessor.CustomApplier.class)
                        .getReturnType() == DeferredChunkWriteProcessor.Callbacks.class,
                "callbacks(custom) return type");
        require(callbacks.getMethod("applyTile", DeferredChunkWriteProcessor.TileRequest.class)
                        .getReturnType() == DeferredChunkWriteProcessor.ApplyResult.class,
                "applyTile signature");
        require(callbacks.getMethod("applyLoot", DeferredChunkWriteProcessor.UpdateRequest.class)
                        .getReturnType() == DeferredChunkWriteProcessor.ApplyResult.class,
                "applyLoot signature");
        require(callbacks.getMethod("bindingHooks").getReturnType()
                        == DeferredChunkWriteProcessor.BindingHooks.class,
                "bindingHooks signature");
    }

    private static Path locateSource(String[] args) throws IOException {
        if (args.length == 1) {
            return Path.of(args[0]);
        }
        Path current = Path.of("ForgeTileLootCallbacks.java").toAbsolutePath();
        if (Files.isRegularFile(current)) {
            return current;
        }
        throw new IOException("Pass the staged ForgeTileLootCallbacks.java path");
    }

    private static void checkTileSafety(String code) {
        require(code.contains("level.getBlockEntity(pos)"), "tile uses resident block entity");
        require(code.contains("!live.equals(expected)"), "tile refuses player/mod state replacement");
        require(code.contains("sameMaterial(request.tile(), live)"), "tile validates material identity");
        require(code.contains("entity.load(payload)"), "tile loads native NBT");
        require(code.contains("return DeferredChunkWriteProcessor.ApplyResult.DEFERRED"),
                "tile has retry result");
    }

    private static void checkOriginalLootPath(String code) {
        require(code.contains("LootResolver.resolveEnvironmentSources"), "Iris environment loot resolution");
        require(code.contains("KeptLoot.of"), "Iris kept-loot semantics");
        require(code.contains("LootDataType.TABLE"), "Forge native loot registry");
        require(code.contains("table.fill(container, params"), "Forge native loot fill");
        require(code.contains("LootDraw.containerSeed"), "Iris coordinate seed");
    }

    private static void checkRetrySafety(String code) {
        require(code.contains("hasNativeLootTable(entity)"), "native table preservation");
        require(code.contains("!container.isEmpty()"), "inventory preservation");
        require(code.contains("level.isLoaded(pos)"), "loaded-position guard");
        require(code.contains("level.blockUpdated(pos, expected.getBlock())"), "native refresh");
    }

    private static void require(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError(name);
        }
    }
}
