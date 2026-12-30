package art.arcane.iris.auram.command;

import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.spi.IrisPlatforms;
import com.mojang.brigadier.CommandDispatcher;
import java.util.ArrayList;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

public final class IrisCommandsSmoke {
    private IrisCommandsSmoke() {}

    public static void main(String[] args) throws Exception {
        var replies = new ArrayList<String>();
        var console = new CommandSource() {
            public void sendSystemMessage(Component message) { replies.add(message.getString()); }
            public boolean acceptsSuccess() { return true; }
            public boolean acceptsFailure() { return true; }
            public boolean shouldInformAdmins() { return false; }
        };
        var source = new CommandSourceStack(console, Vec3.ZERO, Vec2.ZERO, null, 0, "test",
                Component.literal("test"), null, null);
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        IrisCommands.registerTree(dispatcher);
        for (String command : new String[]{"iris", "iris help"}) {
            replies.clear();
            dispatcher.execute(command, source);
            String help = String.join("\n", replies);
            require(help.contains("/iris status") && help.contains("/iris here") && help.contains("/iris studio export"),
                    "missing help");
        }
        require(dispatcher.parse("iris status", source).getContext().getCommand() != null, "status denied");
        require(dispatcher.parse("iris here 10 20", source).getReader().canRead(), "accepted remote position");
        replies.clear();
        dispatcher.execute("iris here", source);
        require(String.join("", replies).contains("requires a player"), "console was sampled");
        for (String command : new String[]{"iris studio", "iris studio open", "iris studio status",
                "iris studio stop", "iris studio export", "iris studio preview -17 23", "iris studio preview 0 -1"}) {
            replies.clear();
            require(dispatcher.execute(command, source) == 0, "console admitted to Studio");
            require(String.join("", replies).contains("local owner"), "missing owner explanation");
        }
        for (String command : new String[]{"iris studio preview -3", "iris studio preview 1875000 0",
                "iris studio preview 1 -1875001", "iris studio open extra", "iris studio export someone"}) {
            var parsed = dispatcher.parse(command, source);
            require(parsed.getReader().canRead() || parsed.getContext().getCommand() == null, "invalid Studio syntax");
        }
        require(!IrisPlatforms.isBound(), "commands started Iris");
        StudioLifecycleSmoke.main(args);
        StudioExportGuardSmoke.main(args);

        for (int y : new int[]{62, 180}) {
            String dry = IrisCommands.rawTerrain(TerrainColumn.pack(y, false));
            require(dry.contains("no water") && !dry.contains("water top"), "dry water surface");
        }
        String wet = IrisCommands.rawTerrain(TerrainColumn.pack(54, true));
        require(wet.contains("water top Y=62") && wet.contains("channel: yes"), "wet channel");
        String sea = IrisCommands.rawTerrain(TerrainColumn.pack(-18, false));
        require(sea.contains("bed Y=-18") && sea.contains("channel: no"), "submerged floor");
        checkZoom();
        System.out.println("PASS Iris level-zero commands, console, dry/wet columns and loaded-only biome zoom");
    }

    private static void checkZoom() {
        var plains = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        var quarts = new ArrayList<BlockPos>();
        var manager = new BiomeManager((x, y, z) -> {
            quarts.add(new BlockPos(x, y, z));
            return plains;
        }, 104729L);
        boolean crossed = false;
        for (int y : new int[]{-62, 71, 985}) {
            for (int x = -18; x <= -14; x++) {
                var pos = new BlockPos(x, y, -1);
                quarts.clear();
                manager.getBiome(pos);
                var expected = quarts.get(0);
                int cx = QuartPos.toSection(expected.getX());
                int cz = QuartPos.toSection(expected.getZ());
                crossed |= cx != (x >> 4) || cz != -1;
                String key = IrisCommands.biomeAt(manager, pos, (chunkX, chunkZ) -> {
                    require(chunkX == cx && chunkZ == cz, "wrong biome chunk");
                    return (qx, qy, qz) -> {
                        require(expected.equals(new BlockPos(qx, qy, qz)), "wrong zoomed quart or world Y");
                        return plains;
                    };
                });
                require(key.equals("minecraft:plains"), "lost biome key");
                require(IrisCommands.biomeAt(manager, pos, (a, b) -> null).contains("unavailable"),
                        "missing chunk produced a biome");
                require(quarts.size() == 1, "called the world's fallback biome source");
            }
        }
        require(crossed, "did not exercise a neighboring chunk");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
