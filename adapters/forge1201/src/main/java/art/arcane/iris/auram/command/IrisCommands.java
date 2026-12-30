package art.arcane.iris.auram.command;

import art.arcane.iris.BuildConstants;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import com.mojang.brigadier.CommandDispatcher;
import java.util.function.BiFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;

public final class IrisCommands {
    private static final String HELP = "/iris status - Check whether Iris runs in this dimension.\n"
            + "/iris here - Show your terrain profile and in-game biome.\n"
            + "/iris studio [open|status|stop] - Manage your private Overworld editor.\n"
            + "/iris studio export - Save the applied preview for a new Iris world.\n"
            + "/iris studio preview <chunkX> <chunkZ> - Sample your latest applied draft.";

    private IrisCommands() {}

    public static void register() {
        StudioCommands.register();
        MinecraftForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> registerTree(event.getDispatcher()));
    }

    static void registerTree(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("iris")
                .executes(context -> reply(context.getSource(), HELP))
                .then(Commands.literal("help").executes(context -> reply(context.getSource(), HELP)))
                .then(Commands.literal("status").executes(context -> status(context.getSource())))
                .then(StudioCommands.tree())
                .then(Commands.literal("here").executes(context -> here(context.getSource()))));
    }

    private static int status(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        String dimension = level.dimension() == Level.OVERWORLD && generator instanceof IrisChunkGenerator iris
                ? iris.dimensionLabel() : null;
        return reply(source, describe(level, generator, dimension));
    }

    private static String describe(ServerLevel level, ChunkGenerator generator, String dimension) {
        String type = generator.getTypeNameForDataFixer().map(key -> key.location().toString())
                .orElseGet(() -> generator.getClass().getSimpleName());
        String state = dimension == null ? "inactive" : "active (" + dimension + ")";
        return "Iris " + BuildConstants.VERSION + " " + state + " in " + level.dimension().location()
                + "\nGenerator: " + type + " | Pack biome source: " + generator.getBiomeSource().getClass().getSimpleName();
    }

    private static int here(CommandSourceStack source) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            return reply(source, "/iris here requires a player. Use /iris status from the console.");
        }
        ServerLevel level = player.serverLevel();
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        BlockPos pos = player.blockPosition();
        var sample = level.dimension() == Level.OVERWORLD && generator instanceof IrisChunkGenerator iris
                ? iris.inspect(pos.getX(), pos.getZ()) : null;
        if (sample == null) return reply(source, describe(level, generator, null));

        String biome = biomeAt(level.getBiomeManager(), pos, level.getChunkSource()::getChunkNow);
        return reply(source, "Iris region: " + sample.region() + " | Surface profile: " + sample.profile()
                + "\n" + rawTerrain(sample.column())
                + "\nIn-game biome at " + pos.toShortString() + ": " + biome);
    }

    // Keep vanilla's zoom and Y selection. At an edge the chosen quart may be in a different chunk.
    static String biomeAt(BiomeManager manager, BlockPos pos,
                          BiFunction<Integer, Integer, BiomeManager.NoiseBiomeSource> loadedChunk) {
        var biome = manager.withDifferentSource((x, y, z) -> {
            var chunk = loadedChunk.apply(QuartPos.toSection(x), QuartPos.toSection(z));
            return chunk == null ? null : chunk.getNoiseBiome(x, y, z);
        }).getBiome(pos);
        if (biome == null) return "unavailable (chunk not loaded)";
        return biome.unwrapKey().map(key -> key.location().toString()).orElse("unregistered");
    }

    static String rawTerrain(long column) {
        int bed = TerrainColumn.groundY(column);
        int water = TerrainColumn.waterY(column);
        return "Raw bed Y=" + bed + ", " + (water > bed ? "water top Y=" + water : "no water")
                + ", wet channel: " + (TerrainColumn.channel(column) ? "yes" : "no");
    }

    private static int reply(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
        return 1;
    }
}
