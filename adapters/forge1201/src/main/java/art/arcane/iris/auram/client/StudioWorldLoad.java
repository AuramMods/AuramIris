package art.arcane.iris.auram.client;

import art.arcane.iris.auram.studio.StudioShutdown;
import java.util.Objects;
import java.util.function.Supplier;
import net.minecraft.CrashReport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.WorldStem;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;

/** Wait before fresh allocation, or before writing metadata for an already open save. */
public final class StudioWorldLoad extends GenericDirtMessageScreen {
    private final Minecraft client;
    private final StudioLaunch launch;
    private final Supplier<Screen> back;

    private StudioWorldLoad(Minecraft client, StudioLaunch launch, Supplier<Screen> back) {
        super(Component.translatable("irisworldgen.studio.wait"));
        this.client = client;
        this.launch = launch;
        this.back = back;
    }

    public static boolean deferCreation(CreateWorldScreen screen, LayeredRegistryAccess<RegistryLayer> layers,
                                        Runnable confirmed) {
        var pending = StudioLaunch.creation(() -> layers.compositeAccess()
                .registryOrThrow(Registries.LEVEL_STEM).getOrThrow(LevelStem.OVERWORLD).generator());
        if (pending.isEmpty()) return false;

        var client = Minecraft.getInstance();
        var owner = client.getUser().getProfileId();
        var settings = screen.getUiState().getSettings();
        var wait = new StudioWorldLoad(client, pending.get(), () -> screen);
        wait.show(true, () -> {
            // A different selection or player must confirm their own creation before allocation.
            if (screen.getUiState().getSettings() != settings || !Objects.equals(owner, client.getUser().getProfileId())) {
                client.setScreen(screen);
                return;
            }
            confirmed.run();
        });
        return true;
    }

    public static boolean defer(Minecraft client, String id, LevelStorageAccess storage, PackRepository packs,
                                WorldStem stem, boolean fresh) {
        var pending = StudioLaunch.pending(() -> stem.registries().compositeAccess()
                .registryOrThrow(Registries.LEVEL_STEM).getOrThrow(LevelStem.OVERWORLD).generator(),
                () -> release(client, storage, stem));
        if (pending.isEmpty()) return false;

        var wait = new StudioWorldLoad(client, pending.get(), TitleScreen::new);
        wait.show(fresh, () -> client.doWorldLoad(id, storage, packs, stem, fresh));
        return true;
    }

    private void show(boolean fresh, Runnable confirmed) {
        // Vanilla spins until loadLevel creates its progress listener. Keep the client ticking here.
        client.setScreen(this);
        if (client.screen != this) {
            launch.close();
            return;
        }
        launch.resume(client::tell, () -> client.screen == this, () -> {
            try {
                confirmed.run();
            } catch (Throwable error) {
                client.delayCrash(CrashReport.forThrowable(error, "Load world"));
            }
        }, failure -> {
            StudioShutdown.warn("could not resume world launch", failure);
            client.setScreen(new AlertScreen(this::onClose,
                    Component.translatable("generator.irisworldgen.auram"),
                    Component.translatable(fresh ? "irisworldgen.studio.recreate" : "irisworldgen.studio.retry")));
        });
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    public void onClose() {
        client.setScreen(back.get());
    }

    @Override
    public void removed() {
        launch.close();
    }

    private static void release(Minecraft client, LevelStorageAccess storage, WorldStem stem) {
        // Same ownership as the rejected bundled resource pack path in WorldOpenFlows.
        try (storage; stem) {
            // Close both even on failure. Never remove or repair any world files.
        } catch (Exception failure) {
            StudioShutdown.warn("could not release unopened world", failure);
        }
        client.getDownloadedPackSource().clearServerPack().whenComplete((ignored, failure) -> {
            if (failure != null) StudioShutdown.warn("could not clear the unopened world resource pack", failure);
        });
    }
}
