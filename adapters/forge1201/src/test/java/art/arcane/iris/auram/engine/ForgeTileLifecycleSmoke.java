package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.geometry.IrisBlockVector;
import art.arcane.iris.generation.procedural.ObjectBuilder;
import art.arcane.iris.generation.procedural.ProceduralBlock;
import art.arcane.iris.generation.procedural.ProceduralShape;
import art.arcane.iris.generation.procedural.part.ProceduralFixture;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.structure.object.FixtureTiles;
import art.arcane.iris.structure.object.ObjectDetails;
import art.arcane.iris.structure.object.ObjectFixture;
import art.arcane.volmlib.util.collection.KMap;
import com.google.gson.Gson;
import com.mojang.serialization.JsonOps;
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
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;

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

    private static void check(Path world, RegistryAccess access, TileData.TileFactory previous) throws IOException {
        try (var owner = ForgePlatform.bind(world.resolve("iris"), access, Thread.currentThread())) {
            checkTiles();
            checkSigns();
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

    private static void checkSigns() throws IOException {
        // The two authored lines from 4024's storybook-signpost, baked as a procedural object.
        var fixture = new Gson().fromJson("""
                {"block":"minecraft:spruce_wall_sign[facing=south]","sign":["","Goose Lane"]}
                """, ProceduralFixture.class);
        var state = IrisPlatforms.get().registries().block(fixture.block());
        var origin = new IrisBlockVector(0, 0, 0);
        var details = new ObjectDetails(origin, Map.of(origin, fixture.held()), List.of(), List.of(), true);
        var shape = new ProceduralShape(1, 1, 1, List.of(new ProceduralBlock(0, 0, 0, state)),
                null, Map.of(), details, Map.of(), Map.of());
        var baked = new ObjectBuilder(null).build("storybook-signpost", shape);
        var wallSign = (BlockState) state.nativeHandle();
        checkSign(wallSign, baked.getStates().get(origin), List.of("", "Goose Lane", "", ""), DyeColor.BLACK);

        var lines = List.of("He said \"hi\"", "a\\b\nc\t", "§aGreen§r", "{\"color\":\"red\",\"text\":\"Hi\"}");
        var saved = FixtureTiles.saved(state, ObjectFixture.of(null, null, null, lines));
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            saved.toBinary(out);
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            checkSign(wallSign, TileData.read(in), lines, DyeColor.LIGHT_BLUE);
        }
    }

    private static void checkSign(BlockState state, TileData tile, List<String> lines, DyeColor color) {
        require(tile != null && tile.getMaterialKey().equals("minecraft:spruce_wall_sign"), "Missing sign tile");
        var tag = (CompoundTag) JsonOps.INSTANCE.convertTo(NbtOps.INSTANCE, new Gson().toJsonTree(tile.getProperties()));
        var front = tag.getCompound("front_text");
        // Procedural fixtures only supply text. Check a dyed face as well as the default.
        if (color != DyeColor.BLACK) front.putString("color", color.getSerializedName());
        var decoded = SignText.DIRECT_CODEC.parse(NbtOps.INSTANCE, front).result().orElseThrow(
                () -> new AssertionError("Invalid 1.20.1 sign text " + front));
        var entity = new SignBlockEntity(BlockPos.ZERO, state);
        entity.load(tag);
        for (var text : List.of(decoded, entity.getFrontText())) {
            require(text.getColor() == color, "Wrong sign dye");
            for (int i = 0; i < SignText.LINES; i++) {
                var expected = Component.literal(lines.get(i));
                require(expected.equals(text.getMessage(i, false)) && expected.equals(text.getMessage(i, true)),
                        "Sign line " + i + " changed in " + front);
            }
        }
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
