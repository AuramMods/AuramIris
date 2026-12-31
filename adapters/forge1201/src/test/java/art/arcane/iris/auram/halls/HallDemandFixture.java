package art.arcane.iris.auram.halls;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;

/** Use the real entities and readiness gates with vanilla carriers on the mapped smoke classpath. */
public final class HallDemandFixture {
    private final HallVaultEntity vault;
    private final HallSpawnerEntity spawner;
    private final ItemStack key = new ItemStack(Items.STICK);

    public HallDemandFixture(BlockPos pos, String id) {
        vault = id.equals("irisworldgen:vault") ? new HallVaultEntity(BlockEntityType.BARREL, pos,
                Blocks.BARREL.defaultBlockState(), BarrelBlock.OPEN) : null;
        spawner = id.equals("irisworldgen:trial_spawner") ? new HallSpawnerEntity(BlockEntityType.MOB_SPAWNER,
                pos, Blocks.SPAWNER.defaultBlockState()) : null;
    }

    public boolean ready(boolean interested, Runnable request) {
        if (spawner != null) return spawner.readyForWave(() -> interested, request);
        boolean ready = vault.readyForKey(HallVaultClaims.Tier.NORMAL, key,
                interested ? Items.STICK : Items.BLAZE_ROD, request);
        if (key.getCount() != 1) throw new AssertionError("pending vault spent a key");
        return ready;
    }

    public boolean apply(CompoundTag payload) {
        return spawner != null ? spawner.applyGeneratedConfig(payload) : vault.applyGeneratedConfig(payload);
    }
}
