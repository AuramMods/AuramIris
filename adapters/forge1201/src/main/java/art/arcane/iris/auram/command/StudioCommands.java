package art.arcane.iris.auram.command;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.studio.StudioEditorService;
import art.arcane.iris.auram.studio.StudioShutdown;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.loading.FMLPaths;

/** All admission, connection checks and private chat delivery run on the integrated server thread. */
final class StudioCommands {
    private enum Action { OPEN, STATUS, STOP, PREVIEW, EXPORT }

    private static volatile StudioCommands active;
    private final MinecraftServer server;
    private final StudioLifecycle studio;
    private UUID owner;
    private Connection connection;
    private boolean stopping;

    private StudioCommands(MinecraftServer server) {
        this.server = server;
        studio = new StudioLifecycle(server, this::deliver);
    }

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, StudioCommands::logout);
        MinecraftForge.EVENT_BUS.addListener(StudioCommands::tick);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, StudioCommands::stopping);
        // AuramGenerators.stopped runs at NORMAL. Also handle a crash that skipped ServerStopping.
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, StudioCommands::stopped);
    }

    static LiteralArgumentBuilder<CommandSourceStack> tree() {
        return Commands.literal("studio")
                .executes(c -> run(c.getSource(), Action.OPEN, 0, 0))
                .then(Commands.literal("open").executes(c -> run(c.getSource(), Action.OPEN, 0, 0)))
                .then(Commands.literal("status").executes(c -> run(c.getSource(), Action.STATUS, 0, 0)))
                .then(Commands.literal("stop").executes(c -> run(c.getSource(), Action.STOP, 0, 0)))
                .then(Commands.literal("export").executes(c -> run(c.getSource(), Action.EXPORT, 0, 0)))
                .then(Commands.literal("preview")
                        .then(Commands.argument("chunkX", IntegerArgumentType.integer(-1875000, 1874999))
                                .then(Commands.argument("chunkZ", IntegerArgumentType.integer(-1875000, 1874999))
                                        .executes(c -> run(c.getSource(), Action.PREVIEW,
                                                IntegerArgumentType.getInteger(c, "chunkX"),
                                                IntegerArgumentType.getInteger(c, "chunkZ"))))));
    }

    private static int run(CommandSourceStack source, Action action, int x, int z) {
        MinecraftServer server = source.getServer();
        if (server != null && server.isDedicatedServer()) {
            return refuse(source, "Iris Studio is unavailable on dedicated servers. Open a private single-player world.");
        }
        if (server == null || !(source.getEntity() instanceof ServerPlayer player) || source.source != player
                || player.getServer() != server || server.isPublished()) {
            return refuse(source, "Only the local owner of a private single-player world can use Iris Studio.");
        }
        StudioEditorService.Owner authorized;
        try {
            authorized = StudioEditorService.authorize(player);
        } catch (IllegalArgumentException denied) {
            return refuse(source, "Run /iris studio directly as the local single-player owner.");
        }
        if (StudioRetirement.draining() || !server.isRunning() || !player.connection.connection.isConnected()
                || active != null && (active.server != server || active.stopping)) {
            return refuse(source, "Iris Studio is shutting down.");
        }

        if (action == Action.OPEN) {
            var level = server.overworld();
            if (level == null || player.serverLevel() != level || source.getLevel() != level) {
                return refuse(source, "Open Iris Studio from the Overworld.");
            }
            var generator = level.getChunkSource().getGenerator();
            // Auram Normal has inline noise settings after the modded terrain bake.
            if (!(generator instanceof IrisChunkGenerator) && generator.getClass() != NoiseBasedChunkGenerator.class) {
                return refuse(source, "Iris Studio supports Normal and Iris Overworlds.");
            }
            if (active == null) active = new StudioCommands(server);
            active.owner = player.getUUID();
            active.connection = player.connection.connection;
            active.studio.open(new StudioRuntime(authorized, FMLPaths.GAMEDIR.get().resolve("iris"),
                    active.owner, level.getSeed(), server.registryAccess(), server.getRunningThread()));
            return 1;
        }

        if (active == null || active.connection != player.connection.connection || !player.getUUID().equals(active.owner)) {
            player.sendSystemMessage(Component.literal("Iris Studio is stopped. Use /iris studio to open it."));
            return action == Action.STATUS ? 1 : 0;
        }
        switch (action) {
            case STATUS -> active.studio.status();
            case STOP -> active.studio.stop();
            case PREVIEW -> active.studio.preview(x, z);
            case EXPORT -> {
                StudioCommands owner = active;
                return owner.studio.export(() -> owner.connectedOwner() != null, owner.connection::isConnected) ? 1 : 0;
            }
            default -> throw new IllegalStateException();
        }
        return 1;
    }

    private static int refuse(CommandSourceStack source, String reason) {
        source.sendFailure(Component.literal(reason));
        return 0;
    }

    // A respawn can replace the ServerPlayer. A reconnect must never inherit the previous grant.
    private ServerPlayer connectedOwner() {
        if (connection == null || !connection.isConnected() || server.isPublished() || !server.isRunning()) return null;
        ServerPlayer player = server.getPlayerList().getPlayer(owner);
        return player != null && player.connection != null && player.connection.connection == connection
                && server.isSingleplayerOwner(player.getGameProfile()) ? player : null;
    }

    private void deliver(Component message) {
        ServerPlayer player = connectedOwner();
        if (player == null) {
            disconnect();
            return;
        }
        try {
            player.sendSystemMessage(message);
        } catch (RuntimeException failedDelivery) {
            // A packet error may include the click action. Never log it.
            disconnect();
        }
    }

    private void disconnect() {
        if (connection == null) return;
        connection = null;
        studio.disconnect();
    }

    private static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (active != null && event.getEntity() instanceof ServerPlayer player && player.getServer() == active.server
                && player.connection != null && player.connection.connection == active.connection) active.disconnect();
    }

    private static void tick(TickEvent.ServerTickEvent event) {
        if (active != null && event.phase == TickEvent.Phase.END && event.getServer() == active.server
                && active.connection != null && active.connectedOwner() == null) active.disconnect();
    }

    private static void stopping(ServerStoppingEvent event) {
        if (active == null || active.server != event.getServer()) return;
        active.stopping = true;
        active.disconnect();
    }

    private static void stopped(ServerStoppedEvent event) {
        if (active == null || active.server != event.getServer()) return;
        active.stopping = true;
        active.connection = null;
        retire(active.studio);
    }

    static void retire(StudioLifecycle studio) {
        try {
            // clearLevel waits for this server thread to exit, but the Studio worker can outlive it.
            StudioRetirement.track(studio.shutdown());
        } catch (RuntimeException | Error failure) {
            // Never abort dispatch of Forge's gameplay save and cleanup listeners.
            StudioRetirement.track(CompletableFuture.failedFuture(failure));
            StudioShutdown.warn("shutdown failed", failure);
        } finally {
            // Only the server thread mutates active. A late completion from this world must
            // never clear a new world's owner or keep the old server reachable forever.
            active = null;
        }
    }
}
