package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.decoration.DecoratorPlatformHooks;
import art.arcane.iris.generation.runtime.EnginePlatformHooks;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.spi.IrisServices;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.iris.structure.object.IrisObjectRotation;
import art.arcane.iris.world.storage.matter.TileMatter;
import art.arcane.iris.world.storage.matter.TileWrapper;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.collection.KMap;
import art.arcane.volmlib.util.hunk.Hunk;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Bootstrap;

/** Standalone against the mapped adapter and the shipped Java 17 engine, with no server or Bukkit. */
public final class ForgeObjectBindingsSmoke {
    private ForgeObjectBindingsSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        RegistryAccess access = AuramEngineSmoke.vanillaRegistries();
        Path root = Files.createTempDirectory("iris-object-hooks-");
        Hooks original = Hooks.installSentinels();
        try {
            check(root.resolve("prior"), access, Hooks.SENTINELS);
            Hooks.EMPTY.restore();
            check(root.resolve("empty"), access, Hooks.EMPTY);
        } finally {
            original.restore();
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("PASS Forge rotation, decorator faces, tile persistence, failed bind and teardown");
    }

    private static void check(Path root, RegistryAccess access, Hooks previous) throws Exception {
        ForgePlatform first = ForgePlatform.bind(root.resolve("iris"), access, Thread.currentThread());
        try (first) {
            Hooks active = Hooks.current();
            require(active.engine() == first, "Wrong engine hook owner");
            rotations(first.registries(), active.rotator());
            faces(first.registries(), active.decorators());
            tiles(first.registries());
            try (var second = ForgePlatform.bind(root.resolve("other"), access, Thread.currentThread())) {
                throw new AssertionError("Second platform accepted " + second);
            } catch (IllegalStateException expected) {
                require(IrisPlatforms.get() == first && active.equals(Hooks.current()), "Rejected bind displaced hooks");
            }
        }
        restored(previous);

        // Exercise the real failure path after all bindings have been installed.
        PilotPack.install(root.resolve("iris/packs"), -64, 384, 384);
        try (var unexpected = AuramEngineSmoke.open(root, access, 104729L, 1088)) {
            throw new AssertionError("Accepted incompatible height " + unexpected);
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("Live Overworld"), "Unexpected bind failure " + expected);
        }
        restored(previous);
        try (var reopened = ForgePlatform.bind(root.resolve("iris"), access, Thread.currentThread())) {
            first.close();
            require(IrisPlatforms.get() == reopened, "Old close displaced new platform");
            rotations(reopened.registries(), Hooks.current().rotator());
        }
        restored(previous);
    }

    private static void rotations(PlatformRegistries registry, IrisObjectRotation.StateRotator rotator) {
        var yaw = IrisObjectRotation.of(0, 90, 0);
        var stairs = registry.block("oak_stairs[facing=north,half=top,shape=outer_left,waterlogged=true]");
        same(registry, rotator.rotate(yaw, stairs, 0, 0, 0),
                "oak_stairs[facing=west,half=top,shape=outer_left,waterlogged=true]");
        same(registry, rotator.rotate(new IrisObjectRotation(), registry.block("oak_log[axis=x]"), 0, 45, 0),
                "oak_log[axis=z]");
        same(registry, rotator.rotate(yaw, registry.block("oak_sign[rotation=1,waterlogged=true]"), 0, 0, 0),
                "oak_sign[rotation=13,waterlogged=true]");
        same(registry, rotator.rotate(yaw, registry.block("vine[up=true,east=true]"), 0, 0, 0),
                "vine[up=true,north=true]");
        same(registry, rotator.rotate(IrisObjectRotation.of(90, 0, 0), registry.block("oak_log[axis=y]"), 0, 0, 0),
                "oak_log[axis=z]");
        same(registry, rotator.rotate(IrisObjectRotation.of(90, 0, 0),
                registry.block("glow_lichen[up=true,waterlogged=true]"), 0, 0, 0),
                "glow_lichen[south=true,waterlogged=true]");
        same(registry, rotator.rotate(IrisObjectRotation.of(90, 90, 0),
                registry.block("observer[facing=up,powered=true]"), 0, 0, 0),
                "observer[facing=east,powered=true]");
        var roll = IrisObjectRotation.of(0, 0, 90);
        same(registry, rotator.rotate(roll, registry.block("observer[facing=east,powered=true]"), 0, 0, 0),
                "observer[facing=up,powered=true]");
        same(registry, rotator.rotate(roll, registry.block("cobblestone_wall[up=true,east=tall,north=low,waterlogged=true]"),
                0, 0, 0), "cobblestone_wall[up=true,north=low,waterlogged=true]");
        same(registry, rotator.rotate(roll, registry.block("redstone_wire[east=up,north=side,power=13]"),
                0, 0, 0), "redstone_wire[north=side,power=13]");
        same(registry, rotator.rotate(IrisObjectRotation.xFlip180(),
                registry.block("stone_slab[type=top,waterlogged=true]"), 0, 0, 0),
                "stone_slab[type=bottom,waterlogged=true]");
        require(rotator.rotate(IrisObjectRotation.of(0, 0, 0), stairs, 0, 90, 0) == stairs,
                "Disabled rotation replaced a state");
    }

    private static void faces(PlatformRegistries registry, DecoratorPlatformHooks.Bindings decorators) {
        var fix = decorators.faceFixer();
        var sturdy = decorators.surfaceSturdiness();
        var stone = registry.block("stone");
        var slab = registry.block("stone_slab[type=bottom]");
        require(sturdy.canGoOn(stone, true) && sturdy.canGoOn(stone, false), "Solid support missing");
        require(!sturdy.canGoOn(slab, true) && sturdy.canGoOn(slab, false), "Support direction reversed");
        var vine = registry.block("vine[north=true,west=true]");
        Hunk<NativeBlockState> hunk = Hunk.newArrayHunk(16, 1088, 16);
        hunk.set(0, 0, 1, stone);
        hunk.set(1, 0, 2, stone);
        same(registry, fix.fixFaces(vine, hunk, 0, 2, -16, 0, -14, null), "vine[north=true]");
        hunk.set(0, 0, 1, registry.air());
        same(registry, fix.fixFaces(vine, hunk, 0, 2, -16, 0, -14, null), "vine[east=true]");
        hunk.set(0, 1, 2, registry.block("vine[west=true]"));
        same(registry, fix.fixFaces(vine, hunk, 0, 2, -16, 0, -14, null), "vine[west=true]");
        hunk.set(0, 1, 2, stone);
        same(registry, fix.fixFaces(vine, hunk, 0, 2, -16, 0, -14, null), "vine[north=true,west=true,up=true]");
        hunk.set(15, 1086, 15, stone);
        var lichen = registry.block("glow_lichen[east=true,waterlogged=true]");
        same(registry, fix.fixFaces(lichen, hunk, 15, 15, -1, 1087, -1, null),
                "glow_lichen[down=true,waterlogged=true]");
        same(registry, fix.fixFaces(vine, hunk, 15, 15, -1, 0, -1, null), "vine[up=true]");
    }

    private static void tiles(PlatformRegistries registry) throws IOException {
        var properties = new KMap<String, Object>();
        long seed = 9007199254740993L;
        properties.put("LootTableSeed", seed);
        properties.put("Items", List.of(Map.of("id", "minecraft:diamond", "Count", 3L)));
        var chest = TileData.of(registry.block("chest[facing=west]"), properties);
        var matter = new TileMatter();
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            matter.writeNode(new TileWrapper(chest), output);
            new TileData("unavailable:container", properties).toBinary(output);
            output.writeUTF("CHEST");
            output.writeUTF("{}");
            output.writeUTF("minecraft:barrel");
            output.writeUTF("{broken");
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            var restored = matter.readNode(input).getData();
            require("minecraft:chest".equals(restored.getMaterialKey()), "Lost canonical tile key");
            require(properties.equals(restored.getProperties()), "Lost nested data or exact long seed");
            require("unavailable:container".equals(TileData.read(input).getMaterialKey()), "Lost unknown key");
            require("minecraft:chest".equals(TileData.read(input).getMaterialKey()), "Legacy key unresolved");
            try {
                TileData.read(input);
                throw new AssertionError("Accepted malformed tile");
            } catch (IOException expected) {
                require(expected.getMessage().contains("minecraft:barrel"), "Missing tile error context");
            }
        }
    }

    private static void same(PlatformRegistries registry, NativeBlockState actual, String expected) {
        require(actual != null && actual.nativeHandle() == registry.block(expected).nativeHandle(),
                "Expected " + expected + ", got " + (actual == null ? "null" : actual.key()));
    }

    private static void restored(Hooks previous) {
        require(!IrisPlatforms.isBound() && Hooks.current().equals(previous), "Prior hooks were not restored");
    }

    // The public bind methods return the previous delegates. Inspect those exact installed hooks.
    private record Hooks(IrisObjectRotation.StateRotator rotator, TileData.TileReader reader,
                         TileData.TileFactory factory, DecoratorPlatformHooks.Bindings decorators,
                         EnginePlatformHooks engine) {
        static final Hooks SENTINELS = new Hooks((rotation, state, x, y, z) -> state, input -> null,
                (state, properties) -> null, new DecoratorPlatformHooks.Bindings(
                (state, hunk, lx, lz, x, y, z, mantle) -> state, (state, up) -> false), new EnginePlatformHooks() {});
        static final Hooks EMPTY = new Hooks(null, null, null, new DecoratorPlatformHooks.Bindings(null, null), null);

        static Hooks installSentinels() {
            var old = new Hooks(IrisObjectRotation.bindPlatformRotator(SENTINELS.rotator),
                    TileData.bindPlatformReader(SENTINELS.reader), TileData.bindPlatformFactory(SENTINELS.factory),
                    DecoratorPlatformHooks.bind(SENTINELS.decorators.faceFixer(), SENTINELS.decorators.surfaceSturdiness()),
                    IrisServices.getOrNull(EnginePlatformHooks.class));
            IrisServices.register(EnginePlatformHooks.class, SENTINELS.engine);
            return old;
        }

        static Hooks current() {
            Hooks current = installSentinels();
            current.restore();
            return current;
        }

        void restore() {
            if (engine == null) IrisServices.remove(EnginePlatformHooks.class);
            else IrisServices.register(EnginePlatformHooks.class, engine);
            DecoratorPlatformHooks.restore(decorators);
            TileData.restorePlatformFactory(factory);
            TileData.restorePlatformReader(reader);
            IrisObjectRotation.restorePlatformRotator(rotator);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
