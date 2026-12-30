package art.arcane.iris.auram.client;

import art.arcane.iris.auram.AuramIris;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterPresetEditorsEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(modid = AuramIris.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class IrisPresetEditor {
    private static final ResourceKey<WorldPreset> AURAM = ResourceKey.create(Registries.WORLD_PRESET,
            ResourceLocation.fromNamespaceAndPath(AuramIris.MOD_ID, "auram"));

    private IrisPresetEditor() {}

    @SubscribeEvent
    public static void register(RegisterPresetEditorsEvent event) {
        event.register(AURAM, (parent, context) -> {
            if (context.selectedDimensions().overworld() instanceof IrisChunkGenerator iris
                    && iris.auramPack().isPresent()) {
                return new StudioPackScreen(parent, iris);
            }
            return notice(parent, "unsupported");
        });
        MinecraftForge.EVENT_BUS.addListener(IrisPresetEditor::opening);
    }

    // Re-Create and datapack reload both decode dimensions, but only the former creates a
    // new screen. Opening runs before either screen can accept Create (including Enter).
    private static void opening(ScreenEvent.Opening event) {
        if (!(event.getNewScreen() instanceof CreateWorldScreen parent)) return;
        var state = parent.getUiState();
        var original = state.getSettings().selectedDimensions();
        if (!(original.overworld() instanceof IrisChunkGenerator iris)
                || !StudioSelection.needsReset(iris.auramPack(),
                        iris.hasStudioRequest(Minecraft.getInstance().getUser().getProfileId()))) return;

        // Vanilla reports Re-Created noise worlds as Custom and disables Customize.
        // Restore the named entry when offered, without discarding other dimension stems.
        if (!isAuram(parent)) {
            state.getNormalPresetList().stream()
                    .filter(entry -> entry.preset() != null && entry.preset().is(AURAM))
                    .findFirst().ifPresent(state::setWorldType);
        }
        state.updateDimensions((access, ignored) ->
                original.replaceOverworldGenerator(access, iris.withBundledOverworld()));
        event.setNewScreen(notice(parent, isAuram(parent) ? "reset" : "unavailable"));
    }

    static boolean isAuram(CreateWorldScreen parent) {
        var preset = parent.getUiState().getWorldType().preset();
        return preset != null && preset.is(AURAM);
    }

    private static AlertScreen notice(CreateWorldScreen parent, String message) {
        return new AlertScreen(() -> Minecraft.getInstance().setScreen(parent),
                Component.translatable("generator.irisworldgen.auram"),
                Component.translatable("irisworldgen.customize." + message), CommonComponents.GUI_OK, false);
    }
}
