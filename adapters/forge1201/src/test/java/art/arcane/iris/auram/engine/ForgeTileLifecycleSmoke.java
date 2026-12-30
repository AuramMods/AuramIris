package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.structure.object.FixtureTiles;
import art.arcane.iris.structure.object.ObjectFixture;
import art.arcane.volmlib.util.collection.KMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;

/** Native fixture creation and process-wide factory ownership across successive saves. */
public final class ForgeTileLifecycleSmoke {
    private static final String TABLE = "minecraft:archaeology/trail_ruins_common";
    private static final TileData.TileFactory PRIOR = (state, properties) -> {
        throw new AssertionError("Previous factory called while Forge owns the platform");
    };

    private ForgeTileLifecycleSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        RegistryAccess access = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("auram-tile-lifecycle-");
        var original = TileData.bindPlatformFactory(PRIOR);
        try {
            check(root.resolve("prior"), access, PRIOR);
            TileData.restorePlatformFactory(null);
            check(root.resolve("empty"), access, null);
        } finally {
            TileData.restorePlatformFactory(original);
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("PASS Forge tile factory, fixtures, failed startup, rebind and exact restoration");
    }

    private static void check(Path world, RegistryAccess access, TileData.TileFactory previous) {
        try (var owner = ForgePlatform.bind(world.resolve("iris"), access, Thread.currentThread())) {
            checkTiles();
            try (var unexpected = ForgePlatform.bind(world.resolve("other"), access, Thread.currentThread())) {
                throw new AssertionError("Concurrent platform accepted " + unexpected);
            } catch (IllegalStateException expected) {
                require(IrisPlatforms.get() == owner, "Rejected bind displaced the active platform");
                checkTiles();
            }
        }
        checkRestored(previous);

        // Make setup fail after binding, using a real saved pack with incompatible bounds.
        PilotPack.install(world.resolve("iris/packs"), -64, 384, 384);
        try (var unexpected = AuramEngineSmoke.open(world, access, 104729L, 1088)) {
            throw new AssertionError("Incompatible pack accepted " + unexpected);
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Live Overworld"), "Wrong setup failure " + expected);
        }
        checkRestored(previous);
        try (var engine = AuramEngineSmoke.open(world, access, 104729L, 384)) {
            checkTiles();
        }
        checkRestored(previous);
    }

    private static void checkTiles() {
        var registry = IrisPlatforms.get().registries();
        var chest = registry.block("minecraft:chest[facing=east]");
        var properties = new KMap<String, Object>();
        properties.put("LootTableSeed", 104729L);
        TileData tile = TileData.of(chest, properties);
        require(tile != null && "minecraft:chest".equals(tile.getMaterialKey())
                && tile.getProperties() == properties, "Lost native chest key or properties");
        var gravel = registry.block("minecraft:suspicious_gravel");
        TileData saved = FixtureTiles.saved(gravel, ObjectFixture.of(List.of(TABLE), null, null, null));
        require(saved != null && "minecraft:suspicious_gravel".equals(saved.getMaterialKey())
                && TABLE.equals(saved.getProperties().get("LootTable")), "Lost archaeology fixture");
    }

    private static void checkRestored(TileData.TileFactory previous) {
        require(!IrisPlatforms.isBound(), "Forge platform remained bound");
        var restored = TileData.bindPlatformFactory(PRIOR);
        TileData.restorePlatformFactory(restored);
        require(restored == previous, "Previous tile factory was not restored");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
