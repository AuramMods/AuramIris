package art.arcane.iris.auram.mixin;

import art.arcane.iris.auram.engine.ForgeDeferredWrites;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayerGameMode.class)
abstract class MarkerBreakMixin {
    // The neighbor update that drops a carpet runs inside this call. Keep the observation
    // local to the invocation, including recursive player breaks and exceptional exits.
    @Redirect(method = "removeBlock(Lnet/minecraft/core/BlockPos;Z)Z",
            at = @At(value = "INVOKE", remap = false,
                    target = "Lnet/minecraft/world/level/block/state/BlockState;onDestroyedByPlayer("
                            + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                            + "Lnet/minecraft/world/entity/player/Player;ZLnet/minecraft/world/level/material/FluidState;)Z"),
            require = 1, allow = 1, remap = false)
    private boolean irisworldgen$observeSupport(BlockState state, Level level, BlockPos pos, Player player,
                                                boolean harvest, FluidState fluid) {
        var carpet = ForgeDeferredWrites.supportedCarpet(level, pos);
        boolean removed = state.onDestroyedByPlayer(level, pos, player, harvest, fluid);
        if (carpet != null) carpet.complete(removed);
        return removed;
    }

    // Forge 47.4.10 adds this private helper in both namespaces. Its result is the actual
    // onDestroyedByPlayer result, whereas destroyBlock can return true for a failed removal.
    @Inject(method = "removeBlock(Lnet/minecraft/core/BlockPos;Z)Z", at = @At("RETURN"),
            require = 1, remap = false)
    private void irisworldgen$removed(BlockPos pos, boolean harvest, CallbackInfoReturnable<Boolean> result) {
        var level = ((ServerPlayerGameMode) (Object) this).level;
        ForgeDeferredWrites.removalResult(level, pos, result.getReturnValueZ());
    }
}
