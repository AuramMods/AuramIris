package art.arcane.iris.auram.client.mixin;

import art.arcane.iris.auram.client.StudioWorldLoad;
import net.minecraft.client.Minecraft;
import net.minecraft.server.WorldStem;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftWorldLoadMixin {
    // Both Create and Open reach this point before saveDataTag and the integrated server thread.
    @Inject(method = {"doWorldLoad", "m_261031_"}, at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1, remap = false)
    private void irisworldgen$awaitStudio(String id, LevelStorageAccess storage, PackRepository packs,
                                         WorldStem stem, boolean fresh, CallbackInfo callback) {
        if (StudioWorldLoad.defer((Minecraft) (Object) this, id, storage, packs, stem, fresh)) callback.cancel();
    }
}
