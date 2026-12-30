package art.arcane.iris.auram.halls;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.StateDefinition;

/** Opaque, horizontal-facing block shell for an authored proving-hall vault. */
public final class HallVaultBlock extends BaseEntityBlock {
    public HallVaultBlock(BlockBehaviour.Properties properties) {
        super(properties);
        registerDefaultState(defaultBlockState()
                .setValue(ProvingHalls.VAULT_STATE, ProvingHalls.VaultState.INACTIVE)
                .setValue(ProvingHalls.OMINOUS, false)
                .setValue(ProvingHalls.FACING, Direction.NORTH));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(ProvingHalls.VAULT_STATE, ProvingHalls.OMINOUS, ProvingHalls.FACING);
    }

    @Override
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(ProvingHalls.FACING,
                context.getHorizontalDirection().getOpposite());
    }

    @Override
    public BlockState rotate(BlockState state, Rotation rotation) {
        return state.setValue(ProvingHalls.FACING, rotation.rotate(state.getValue(ProvingHalls.FACING)));
    }

    @Override
    public BlockState mirror(BlockState state, Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(ProvingHalls.FACING)));
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        return RenderShape.MODEL;
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new HallVaultEntity(pos, state);
    }

    @Override
    public InteractionResult use(BlockState state, Level level, BlockPos pos, Player player,
                                 InteractionHand hand, net.minecraft.world.phys.BlockHitResult hit) {
        // Client prediction only succeeds for the key matching this vault's ominous branch.
        // Returning PASS for the other hand keeps an offhand matching key reachable.
        if (level.isClientSide) {
            var expected = state.getValue(ProvingHalls.OMINOUS)
                    ? ProvingHalls.OMINOUS_KEY.get() : ProvingHalls.KEY.get();
            return player.getItemInHand(hand).is(expected)
                    ? InteractionResult.SUCCESS : InteractionResult.PASS;
        }
        BlockEntity entity = level.getBlockEntity(pos);
        if (!(entity instanceof HallVaultEntity vault)) return InteractionResult.PASS;
        return vault.unlock(player, hand);
    }
}
