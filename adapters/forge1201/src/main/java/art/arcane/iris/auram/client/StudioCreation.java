package art.arcane.iris.auram.client;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.generator.StudioWorldPin;
import com.mojang.logging.LogUtils;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.RegistryLayer;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import net.minecraftforge.fml.loading.FMLPaths;

/** Client-only handoff from the confirmed Create action, never used when opening a world. */
public final class StudioCreation {
    private StudioCreation() {}

    public static Optional<LevelStorageAccess> beforeSave(CreateWorldScreen screen,
            Optional<LevelStorageAccess> allocated, LayeredRegistryAccess<RegistryLayer> layers) {
        if (allocated.isEmpty()) return allocated;
        var state = screen.getUiState();
        var context = state.getSettings();
        var selected = context.selectedDimensions().overworld();
        var live = layers.compositeAccess().registryOrThrow(Registries.LEVEL_STEM)
                .getOrThrow(LevelStem.OVERWORLD).generator();
        var client = Minecraft.getInstance();
        return StudioWorldPin.publish(allocated, selected, live, client.getUser().getProfileId(),
                context.options().seed(), () -> FMLPaths.GAMEDIR.get().resolve("iris"), failure -> {
                    LogUtils.getLogger().error("Stopped world creation before saving the Iris Studio selection", failure);
                    if (selected instanceof IrisChunkGenerator iris && iris.irisPackSelected()) {
                        state.updateDimensions((access, dims) ->
                                dims.replaceOverworldGenerator(access, iris.withBundledOverworld()));
                    }
                    client.setScreen(new AlertScreen(() -> {
                        // Recompute the target folder. The failed allocation and any datapacks
                        // copied into it stay untouched, and the draft creation settings survive.
                        try {
                            state.setName(state.getName());
                        } catch (RuntimeException unavailable) {
                            LogUtils.getLogger().error("Cannot allocate another world directory", unavailable);
                            screen.popScreen();
                            return;
                        }
                        client.setScreen(screen);
                    }, Component.translatable("generator.irisworldgen.auram"),
                            Component.translatable("irisworldgen.customize.publishFailed")));
                });
    }
}
