package art.arcane.iris.auram.halls;

import art.arcane.iris.auram.engine.ForgeDeferredWrites;
import art.arcane.iris.auram.halls.HallVaultClaims.Result;
import art.arcane.iris.auram.halls.HallVaultClaims.Tier;
import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

/** Server-authoritative, personal rewards for a materialized Iris vault. */
public final class HallVaultEntity extends BlockEntity {
    private static final Logger LOGGER = LogUtils.getLogger();
    private final HallVaultClaims claims = new HallVaultClaims();
    private final BooleanProperty ominous;

    public HallVaultEntity(BlockPos pos, BlockState state) {
        this(ProvingHalls.VAULT_TYPE.get(), pos, state, ProvingHalls.OMINOUS);
    }

    HallVaultEntity(BlockEntityType<?> type, BlockPos pos, BlockState state, BooleanProperty ominous) {
        super(type, pos, state);
        this.ominous = ominous;
    }

    /** Keep the generated receipt, capabilities and other mods' live fields untouched. */
    public boolean applyGeneratedConfig(CompoundTag payload) {
        return claims.applyGeneratedConfig(payload, tier(), this::saveWithoutMetadata);
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        claims.load(tag, tier(), worldPosition);
    }

    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        claims.save(tag);
    }

    private Tier tier() {
        if (!getType().isValid(getBlockState())) return null;
        return getBlockState().getValue(ominous) ? Tier.OMINOUS : Tier.NORMAL;
    }

    public InteractionResult unlock(Player player, InteractionHand hand) {
        if (!(level instanceof ServerLevel owner) || !owner.getServer().isSameThread()
                || !(player instanceof ServerPlayer user) || isRemoved()) return InteractionResult.PASS;
        Tier tier = tier();
        if (tier == null) return InteractionResult.PASS;
        Item required = tier == Tier.OMINOUS ? ProvingHalls.OMINOUS_KEY.get() : ProvingHalls.KEY.get();
        ItemStack held = user.getItemInHand(hand);
        if (!readyForKey(tier, held, required, () -> {
            if (user.level() == owner && user.isAlive() && !user.isSpectator() && user.canReach(worldPosition, 1.5)) {
                ForgeDeferredWrites.requestHallConfig(owner, this);
            }
        })) return InteractionResult.PASS;
        Inventory inventory = user.getInventory();
        UUID id = user.getUUID();
        Result result;
        try {
            result = claims.claim(id, held, required, inventory.items,
                    () -> live(owner, user, id, tier) && user.getInventory() == inventory
                            && user.getItemInHand(hand) == held,
                    () -> roll(owner, user, id, tier));
        } catch (RuntimeException failure) {
            LOGGER.warn("Failed to prepare vault reward {} at {}", tier.table, worldPosition, failure);
            result = Result.EMPTY;
        }
        switch (result) {
            case PASS -> { return InteractionResult.PASS; }
            case DUPLICATE -> user.displayClientMessage(Component.translatableWithFallback(
                    "message.irisworldgen.vault.claimed", "You already claimed this vault."), true);
            case FULL -> user.displayClientMessage(Component.translatableWithFallback(
                    "message.irisworldgen.vault.full", "Free inventory slots for the rewards, then try again."), true);
            case EMPTY -> user.displayClientMessage(Component.translatableWithFallback(
                    "message.irisworldgen.vault.empty", "Vault rewards unavailable. Your key was kept."), true);
            case AWARDED -> {
                setChanged();
                inventory.setChanged();
                user.containerMenu.broadcastChanges();
            }
        }
        return InteractionResult.CONSUME;
    }

    boolean readyForKey(Tier tier, ItemStack held, Item required, Runnable requestConfig) {
        if (claims.configured(tier)) return true;
        if (held.is(required)) requestConfig.run();
        return false;
    }

    private boolean live(ServerLevel owner, ServerPlayer user, UUID id, Tier tier) {
        if (level != owner || owner.getServer().getLevel(owner.dimension()) != owner
                || user.level() != owner || user.isRemoved() || !user.isAlive() || user.isSpectator()
                || user.hasDisconnected() || user.isChangingDimension() || !user.getUUID().equals(id)
                || owner.getServer().getPlayerList().getPlayer(id) != user || !user.canReach(worldPosition, 1.5)
                || isRemoved() || tier() != tier || !claims.configured(tier)) return false;
        LevelChunk chunk = owner.getChunkSource().getChunkNow(worldPosition.getX() >> 4, worldPosition.getZ() >> 4);
        return chunk != null && chunk.getLevel() == owner && chunk.getBlockState(worldPosition) == getBlockState()
                && chunk.getBlockEntity(worldPosition, LevelChunk.EntityCreationType.CHECK) == this
                && HallVaultClaims.materialized(getPersistentData(), worldPosition);
    }

    private List<ItemStack> roll(ServerLevel owner, ServerPlayer user, UUID id, Tier tier) {
        LootTable table = owner.getServer().getLootData().getElement(LootDataType.TABLE, tier.table);
        if (table == null) return List.of();
        LootParams params = new LootParams.Builder(owner)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(worldPosition))
                .withParameter(LootContextParams.THIS_ENTITY, user)
                .withLuck(user.getLuck())
                .create(LootContextParamSets.CHEST);
        // Keep the same base draw when the player comes back with free inventory space.
        long seed = owner.getSeed() ^ worldPosition.asLong() ^ id.getLeastSignificantBits() ^ id.getMostSignificantBits();
        return table.getRandomItems(params, seed == 0 ? 1 : seed);
    }
}
