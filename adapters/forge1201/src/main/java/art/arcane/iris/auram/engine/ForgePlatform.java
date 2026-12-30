package art.arcane.iris.auram.engine;

import art.arcane.iris.BuildConstants;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.concurrent.MultiBurst;
import art.arcane.iris.generation.decoration.DecoratorPlatformHooks;
import art.arcane.iris.generation.mantle.CustomBlockOwnership;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineEffects;
import art.arcane.iris.generation.runtime.EngineEffectsProvider;
import art.arcane.iris.generation.runtime.EnginePlatformHooks;
import art.arcane.iris.generation.runtime.EngineWorldManagerProvider;
import art.arcane.iris.generation.runtime.PreservationRegistry;
import art.arcane.iris.spi.IrisPlatform;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.spi.IrisServices;
import art.arcane.iris.spi.LogLevel;
import art.arcane.iris.spi.PlatformBiomeWriter;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.iris.spi.PlatformScheduler;
import art.arcane.iris.spi.PlatformStructureHooks;
import art.arcane.iris.structure.object.IrisObjectRotation;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

final class ForgePlatform implements IrisPlatform, EnginePlatformHooks, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("irisworldgen");
    private final ForgeTerrainRegistries registries;
    private Thread serverThread;
    private final ForgeTasks tasks = new ForgeTasks();
    private final IrisResources resources = new IrisResources();
    private final Path root;
    private final Deque<Runnable> restore = new ArrayDeque<>();
    private boolean closed;

    private ForgePlatform(Path root, RegistryAccess access, Thread serverThread) {
        this.registries = new ForgeTerrainRegistries(access);
        this.serverThread = serverThread;
        this.root = root;
    }

    static MinecraftServer server() {
        return Objects.requireNonNull(ServerLifecycleHooks.getCurrentServer(), "Iris requires a live Forge server");
    }

    static ForgePlatform bind(Path root, RegistryAccess access, Thread serverThread) {
        ForgePlatform platform = new ForgePlatform(root, access, serverThread);
        IrisPlatforms.bind(platform);
        try {
            platform.bindObjectHooks();
            // Settings live under this save, while Iris caches them across integrated server sessions.
            IrisSettings.invalidate();
            platform.bindService(PreservationRegistry.class, platform.resources);
            platform.bindService(EnginePlatformHooks.class, platform);
            platform.bindService(EngineEffectsProvider.class, TerrainEffects::new);
            platform.bindService(EngineWorldManagerProvider.class, engine ->
                    new ForgeWorldManager(engine, platform.resources));
            MultiBurst.burst.reopen();
            MultiBurst.hydrology.reopen();
            MultiBurst.ioBurst.reopen();
            return platform;
        } catch (RuntimeException | Error failure) {
            try {
                platform.close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // Save each prior binding immediately so a partial initialization can unwind too.
    private void bindObjectHooks() {
        var states = new ConcurrentHashMap<BlockState, NativeBlockState>();
        Function<BlockState, NativeBlockState> wrap = state -> states.computeIfAbsent(state,
                value -> registries.block(BlockStateParser.serialize(value)));
        var rotator = IrisObjectRotation.bindPlatformRotator(new ForgeStateRotator(wrap));
        restore.push(() -> IrisObjectRotation.restorePlatformRotator(rotator));
        var reader = TileData.bindPlatformReader(new ForgeTileReader(registries));
        restore.push(() -> TileData.restorePlatformReader(reader));
        var factory = TileData.bindPlatformFactory(
                (state, properties) -> new TileData(state.materialKey(), properties));
        restore.push(() -> TileData.restorePlatformFactory(factory));
        var hooks = new ForgeDecoratorHooks(wrap);
        var decorators = DecoratorPlatformHooks.bind(hooks, hooks);
        restore.push(() -> DecoratorPlatformHooks.restore(decorators));
    }

    private <T> void bindService(Class<T> type, T service) {
        T previous = IrisServices.getOrNull(type);
        IrisServices.register(type, service);
        restore.push(() -> {
            if (previous == null) IrisServices.remove(type);
            else IrisServices.register(type, previous);
        });
    }

    void listen(Engine engine) {
        tasks.start(engine);
    }

    // MultiBurst has close(), but Java 17's ExecutorService does not extend AutoCloseable.
    @FunctionalInterface
    private interface Shutdown extends AutoCloseable {
        @Override void close();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        // IrisEngine has drained generation. Retire these in reverse order while logging is bound.
        try (resources;
             Shutdown io = MultiBurst.ioBurst::close;
             Shutdown hydrology = MultiBurst.hydrology::close;
             Shutdown burst = MultiBurst.burst::close) {
            tasks.close();
        } finally {
            serverThread = null;
            registries.clear();
            while (!restore.isEmpty()) restore.pop().run();
            IrisPlatforms.unbind();
        }
    }

    @Override public String platformName() { return "Forge"; }
    @Override public String minecraftVersion() { return "1.20.1"; }
    @Override public String irisVersion() { return BuildConstants.VERSION; }
    @Override public PlatformRegistries registries() { return registries; }
    @Override public PlatformStructureHooks structureHooks() { return registries; }
    @Override public PlatformBiomeWriter biomeWriter() { return registries; }
    @Override public PlatformScheduler scheduler() { return tasks; }
    @Override public boolean isMainThread() { return Thread.currentThread() == serverThread; }

    @Override
    public File dataFolder() {
        return directory(root).toFile();
    }

    @Override
    public File dataFile(String... path) {
        Path file = root.resolve(String.join(File.separator, path));
        directory(file.getParent());
        return file.toFile();
    }

    private static Path directory(Path path) {
        try {
            return Files.createDirectories(path);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot create Iris data directory " + path, failure);
        }
    }

    @Override
    public File pluginJar() {
        return ModList.get().getModFileById("irisworldgen").getFile().getFilePath().toFile();
    }

    @Override public void callEvent(Object event) { /* Iris platform events belong to the plugin adapter. */ }

    @Override
    public void dispatchConsoleCommand(String command) {
        MinecraftServer server = server();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
    }

    @Override
    public boolean spawnEntity(NativeWorld world, String key, double x, double y, double z) {
        if (world == null || !(world.nativeHandle() instanceof ServerLevel level) || !level.getServer().isSameThread()) {
            return false;
        }
        var type = registries.entity(key);
        if (type == null) {
            return false;
        }
        var entity = ((EntityType<?>) type.nativeHandle()).create(level);
        if (entity == null) {
            return false;
        }
        entity.moveTo(x, y, z);
        return level.addFreshEntity(entity);
    }

    @Override
    public void log(LogLevel level, String message) {
        switch (level) {
            case DEBUG -> LOG.debug(message);
            case WARN -> LOG.warn(message);
            case ERROR -> LOG.error(message);
            default -> LOG.info(message);
        }
    }

    @Override
    public boolean removeCustomBlock(Engine engine, NativeBlockPoint position, CustomBlockOwnership.Entry entry) {
        // A registry block has no separate provider entity to delete after replacement. Release only
        // our receipt. Erasing the live cell could destroy a same-material player or mod replacement.
        return entry.invalidated() && entry.token().equals(ForgeGeneratedEntity.token(position, entry.identifier()))
                && engine.getWorld().platformWorld() instanceof ForgeNativeWorld world
                && world.nativeHandle() instanceof ServerLevel && world.isChunkLoaded(position.x() >> 4, position.z() >> 4);
    }

    @Override public void msg(String message) { LOG.info(message); }
    @Override public void reportError(Throwable error) { reportError("Iris runtime failure", error); }
    @Override public void reportError(String context, Throwable error) { LOG.error(context, error); }

    // The fixed terrain pack declares no Iris player effects. Vanilla controls the player's environment.
    private record TerrainEffects(Engine engine) implements EngineEffects {
        @Override public Engine getEngine() { return engine; }
        @Override public void updatePlayerMap() {}
        @Override public void tickRandomPlayer() {}
    }
}
