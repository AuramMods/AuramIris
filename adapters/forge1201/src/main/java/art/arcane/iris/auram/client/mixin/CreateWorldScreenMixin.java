package art.arcane.iris.auram.client.mixin;

import art.arcane.iris.auram.client.StudioCreation;
import art.arcane.iris.auram.client.StudioWorldLoad;
import com.mojang.serialization.Lifecycle;
import java.util.Optional;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.server.RegistryLayer;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CreateWorldScreen.class)
abstract class CreateWorldScreenMixin {
    @Shadow(aliases = "m_245184_", remap = false)
    private void createNewWorld(PrimaryLevelData.SpecialWorldProperty property,
                                LayeredRegistryAccess<RegistryLayer> layers, Lifecycle lifecycle) {
        throw new AssertionError();
    }

    // Confirmation has already baked these exact layers. Resume this invocation, never onCreate,
    // which would rebake the world and ask for confirmation a second time.
    @Inject(method = {"createNewWorld", "m_245184_"}, at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1, remap = false)
    private void irisworldgen$beforeAllocation(PrimaryLevelData.SpecialWorldProperty property,
            LayeredRegistryAccess<RegistryLayer> layers, Lifecycle lifecycle, CallbackInfo callback) {
        if (StudioWorldLoad.deferCreation((CreateWorldScreen) (Object) this, layers,
                () -> createNewWorld(property, layers, lifecycle))) callback.cancel();
    }

    // 1.20.1 official and Forge SRG names. Intercept the single Optional store after
    // createNewWorldDirectory and before vanilla discards the temporary datapacks.
    @ModifyVariable(method = {"createNewWorld", "m_245184_"}, at = @At("STORE"), ordinal = 0,
            require = 1, allow = 1, remap = false)
    private Optional<LevelStorageAccess> irisworldgen$publishBeforeSave(Optional<LevelStorageAccess> allocated,
            PrimaryLevelData.SpecialWorldProperty property, LayeredRegistryAccess<RegistryLayer> layers,
            Lifecycle lifecycle) {
        return StudioCreation.beforeSave((CreateWorldScreen) (Object) this, allocated, layers);
    }
}
