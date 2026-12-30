package art.arcane.iris.studio.editor;

import art.arcane.iris.configuration.IrisSettings.IrisSettingsEditor;
import art.arcane.iris.spi.IrisPlatform;
import art.arcane.iris.spi.LogLevel;
import art.arcane.iris.spi.PlatformBiomeWriter;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.iris.spi.PlatformScheduler;
import art.arcane.iris.spi.PlatformStructureHooks;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.editor.DurableFiles;
import art.arcane.volmlib.util.editor.EditorIdentity;
import art.arcane.volmlib.util.editor.service.EditorHost;
import art.arcane.volmlib.util.editor.service.EditorService;
import art.arcane.volmlib.util.editor.service.EditorServiceSettings;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * A view for IrisEditorModule only. The catalog reads the bound Forge registries, but every
 * workspace lookup resolves below the Studio root. This view is never bound to IrisPlatforms.
 */
public record LocalEditorHost(IrisPlatform forge, Path studio, UUID owner, String name,
                              BooleanSupplier connected) implements EditorHost, IrisPlatform {
    public EditorService<IrisEditorScope> create(Path session, String key, URI site, OpenStudios studios,
                                                  StudioChunkRoute chunks) throws IOException {
        // Never inherit the gameplay server's listener, relay, proxies, or settings listeners.
        IrisSettingsEditor local = new IrisSettingsEditor();
        local.editorUrl = site.toString();
        local.allowedOrigins = List.of(local.editorUrl);
        local.listenAddress = "127.0.0.1";
        local.port = 0;
        local.relayEnabled = false;
        local.relayUrl = "";
        EditorServiceSettings settings = IrisEditorSettings.read(local, this::warn);
        UnfinishedChange.recover(packsFolderNoCreate().toPath(), this);
        // The browser identifies a draft by site origin, editor fingerprint and pack key.
        // Reuse only the identity. Never read tokens or uploads from any prior session.
        Path identity = studio.resolve(".studio-identity-" + key + ".json");
        if (Files.exists(identity, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(identity, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid Studio identity file.");
        }
        EditorIdentity.loadOrCreate(identity, "Iris", DurableFiles::replace);
        Path state = Files.createDirectory(session.resolve(IrisEditor.SPEC.state()));
        Files.copy(identity, state.resolve("identity.json"), StandardCopyOption.COPY_ATTRIBUTES);
        return new EditorService<>(IrisEditor.SPEC, session, this, settings, DurableFiles::replace,
                context -> {
                    var editor = new IrisEditorModule(context, () -> this, studios, List::of);
                    return chunks == null ? editor : new LocalPreviewModule(editor, context, this, chunks);
                }, Clock.systemUTC());
    }

    @Override public String platform() { return "forge"; }
    @Override public String serverName() { return "Auram Studio"; }
    @Override public String version() { return irisVersion(); }
    @Override public String playerName(UUID player) { return owner.equals(player) ? name : player.toString(); }
    @Override public void log(String line) { log(LogLevel.INFO, line); }
    @Override public void warn(String line) { log(LogLevel.WARN, line); }
    @Override public void notice(Optional<UUID> player, String line) { log(line); }

    @Override
    public void permission(UUID player, String node, Consumer<Admin> result) {
        result.accept(owner.equals(player) && IrisEditor.PAIR.equals(node) && connected.getAsBoolean()
                ? Admin.ADMIN : Admin.NOT_ADMIN);
    }

    @Override public String platformName() { return forge.platformName(); }
    @Override public String minecraftVersion() { return forge.minecraftVersion(); }
    @Override public String irisVersion() { return forge.irisVersion(); }
    @Override public PlatformRegistries registries() { return forge.registries(); }
    @Override public PlatformStructureHooks structureHooks() { return forge.structureHooks(); }
    @Override public PlatformBiomeWriter biomeWriter() { return forge.biomeWriter(); }
    @Override public PlatformScheduler scheduler() { return forge.scheduler(); }
    @Override public File dataFolder() { return studio.toFile(); }
    @Override public File dataFile(String... path) { return dataFolderNoCreate(path); }
    @Override public File pluginJar() { return forge.pluginJar(); }
    @Override public void log(LogLevel level, String line) { forge.log(level, line); }
    @Override public void msg(String line) { log(line); }
    @Override public void reportError(Throwable error) { forge.reportError(error); }

    @Override public void callEvent(Object event) { throw new UnsupportedOperationException("Studio has no world"); }
    @Override public void dispatchConsoleCommand(String command) { throw new UnsupportedOperationException("Studio cannot run commands"); }
    @Override public boolean spawnEntity(NativeWorld world, String key, double x, double y, double z) { return false; }
}
