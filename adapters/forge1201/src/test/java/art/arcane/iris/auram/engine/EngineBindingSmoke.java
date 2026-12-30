package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.AtomicDirectoryPublisher;
import art.arcane.iris.spi.IrisPlatforms;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

import java.nio.file.Files;
import java.util.concurrent.Executors;

/** Exercise the engine boundary with a real file pack and frozen holders, without a server. */
public final class EngineBindingSmoke {
    private static final long SEED = 104729L;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var access = AuramEngineSmoke.vanillaRegistries();
        var registry = new ForgeGenerationRegistry(access);
        var forest = registry.requireBiome("minecraft:forest");
        var plains = registry.requireBiome("minecraft:plains");
        var deepDark = registry.requireBiome("minecraft:deep_dark");
        var owner = Thread.currentThread();
        var root = Files.createTempDirectory("iris-engine-binding-");
        var worker = Executors.newSingleThreadExecutor();
        try {
            var source = PilotPack.install(root.resolve("inputs"), -64, 384, 384);
            var pack = new AuramEngine.Pack(source, "auram", SEED, -64, 384, 384, TerrainColumn.WATER_TOP);
            var storage = root.resolve("runtime");
            var detached = detachedWorld(access);
            Runnable openDetached = () -> {
                try (var unexpected = AuramEngine.openPack(storage, pack, detached, access, owner)) {
                    throw new AssertionError("Opened a detached level " + unexpected.dimensionLabel());
                }
            };
            worker.submit(() -> reject(openDetached, "server thread")).get();
            reject(openDetached, "active Forge level");
            require(!IrisPlatforms.isBound(), "Failed start leaked the platform");

            // Reopen the same storage offline. All profiles of this fixture resolve to plains.
            var engine = AuramEngine.openPack(storage, pack, null, access, owner);
            try (engine) {
                worker.submit(() -> {
                    require(engine.packBiome(-1, -2, -1, deepDark, key -> {
                        throw new AssertionError("Resolved a protected native winner");
                    }) == deepDark, "Wrong native holder");
                    // Locate an eligible sample without depending on the policy's reserve pattern.
                    for (int i = 0; i < 32; i++) {
                        int x = -17 - 103 * i, z = 2 + 79 * i;
                        var selected = engine.packBiome(x, 16, z, forest, registry::requireBiome);
                        if (selected == forest) continue;
                        require(selected == plains, "Wrong authored holder");
                        reject(() -> engine.packBiome(x, 16, z, forest, key -> null), "minecraft:plains");
                        require(engine.packBiome(x, 16, z, forest, registry::requireBiome) == plains,
                                "Query failed after resolver rejection");
                        return;
                    }
                    throw new AssertionError("No authored sample");
                }).get();
            }
            reject(() -> engine.packBiome(-1, -2, -1, forest, registry::requireBiome), "unavailable");
            try (var pilot = AuramEngineSmoke.open(root.resolve("pilot"), access, SEED, 384)) {
                reject(() -> pilot.packBiome(-17, 16, 2, forest, registry::requireBiome), "unavailable");
            }
            require(!IrisPlatforms.isBound(), "Close leaked the platform");
            System.out.println("PASS EngineBindingSmoke");
        } finally {
            worker.shutdownNow();
            AtomicDirectoryPublisher.deleteTree(root);
        }
    }

    private static ForgeNativeWorld detachedWorld(RegistryAccess access) {
        var detached = new ForgeNativeWorld.Access() {
            @Override public boolean current() { return false; }
            @Override public Object handle() { throw new AssertionError(); }
            @Override public ChunkAccess loaded(int x, int z) { throw new AssertionError(); }
            @Override public boolean write(BlockPos pos, BlockState state, int flags) { throw new AssertionError(); }
            @Override public long dayTime() { throw new AssertionError(); }
            @Override public boolean raining() { throw new AssertionError(); }
            @Override public boolean thundering() { throw new AssertionError(); }
        };
        var manager = new BiomeManager((x, y, z) -> { throw new AssertionError(); }, BiomeManager.obfuscateSeed(SEED));
        return new ForgeNativeWorld(detached, "minecraft:overworld", SEED,
                LevelHeightAccessor.create(-64, 384), access, manager);
    }

    private static void reject(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError("Expected failure containing " + message);
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains(message)) throw expected;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
