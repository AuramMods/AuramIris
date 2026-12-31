package art.arcane.iris.auram.halls;

import art.arcane.iris.auram.engine.ForgeDeferredWrites;
import art.arcane.iris.auram.halls.ProvingHalls.TrialSpawnerState;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.ArrayList;
import java.util.UUID;
import java.util.function.BooleanSupplier;

@Mod.EventBusSubscriber(modid = ProvingHalls.MOD_ID)
public final class HallSpawnerEntity extends BlockEntity {
    private static final String NORMAL = "normal_config";
    private static final String OMINOUS = "ominous_config";
    private static final String WAVE = "irisworldgen:wave";
    private static final int RANGE = 14;

    private CompoundTag authored;
    private HallWaveConfig normal;
    private HallWaveConfig ominous;
    private HallWave wave;

    public HallSpawnerEntity(BlockPos pos, BlockState state) {
        this(ProvingHalls.SPAWNER_TYPE.get(), pos, state);
    }

    HallSpawnerEntity(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        clearConfig();
        if (!readConfig(tag) || !tag.contains(WAVE)) return;
        if (!tag.contains("ForgeData", Tag.TAG_COMPOUND) || !generated()) {
            clearConfig();
            return;
        }
        try {
            wave = HallWave.load(tag.getCompound(WAVE), normal, ominous);
        } catch (IllegalArgumentException invalid) {
            // Invalid receipts must never start a fresh payout cycle.
            clearConfig();
        }
    }

    /** Called only after the generated tile's ownership and pristine checks. */
    public boolean applyGeneratedConfig(CompoundTag payload) {
        if (authored != null || wave != null || payload.contains(WAVE) || !readConfig(payload)) return false;
        boolean retained = false;
        try {
            CompoundTag saved = saveWithoutMetadata();
            retained = authored.get(NORMAL).equals(saved.get(NORMAL))
                    && authored.get(OMINOUS).equals(saved.get(OMINOUS));
            return retained;
        } finally {
            if (!retained) clearConfig();
        }
    }

    private boolean readConfig(CompoundTag tag) {
        if (!tag.contains(NORMAL, Tag.TAG_COMPOUND) || !tag.contains(OMINOUS, Tag.TAG_COMPOUND)) return false;
        try {
            var normalConfig = HallWaveConfig.read(tag.getCompound(NORMAL), false);
            var ominousConfig = HallWaveConfig.read(tag.getCompound(OMINOUS), true);
            authored = new CompoundTag();
            authored.put(NORMAL, tag.getCompound(NORMAL).copy());
            authored.put(OMINOUS, tag.getCompound(OMINOUS).copy());
            normal = normalConfig;
            ominous = ominousConfig;
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void clearConfig() {
        authored = null;
        normal = null;
        ominous = null;
        wave = null;
    }

    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        // Until the guarded callback applies the tile this must match a pristine entity.
        if (authored == null) return;
        tag.merge(authored);
        if (wave != null) tag.put(WAVE, wave.save());
    }

    private boolean generated() {
        var owner = getPersistentData().getCompound("irisworldgen:generated");
        return owner.getBoolean("tile") && owner.contains("pos", Tag.TAG_LONG)
                && owner.getLong("pos") == worldPosition.asLong()
                && "irisworldgen:trial_spawner".equals(owner.getString("block"));
    }

    public static void tick(Level world, BlockPos pos, BlockState state, HallSpawnerEntity spawner) {
        if (!(world instanceof ServerLevel level) || spawner.isRemoved()
                || level.getDifficulty() == Difficulty.PEACEFUL || !level.getServer().isSameThread()) return;
        long now = level.getGameTime();
        if ((now + pos.asLong()) % 10 != 0) return;
        if (!spawner.readyForWave(() -> !spawner.nearby(level).isEmpty(),
                () -> ForgeDeferredWrites.requestHallConfig(level, spawner)) || !spawner.generated()) return;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) != spawner) return;
        if (spawner.advance(level, now)) chunk.setUnsaved(true);
        if (spawner.isRemoved() || chunk.getBlockState(pos) != state) return;
        BlockState display = state.setValue(ProvingHalls.TRIAL_SPAWNER_STATE, spawner.phase(now))
                .setValue(ProvingHalls.OMINOUS, spawner.wave != null && spawner.wave.ominous);
        if (display != state) level.setBlock(pos, display, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
    }

    boolean readyForWave(BooleanSupplier hasPlayer, Runnable requestConfig) {
        if (authored != null) return true;
        if (hasPlayer.getAsBoolean()) requestConfig.run();
        return false;
    }

    private TrialSpawnerState phase(long now) {
        if (wave == null) return TrialSpawnerState.WAITING_FOR_PLAYERS;
        if (wave.cooling()) return TrialSpawnerState.COOLDOWN;
        if (!wave.complete()) return TrialSpawnerState.ACTIVE;
        return wave.ready(now + 10) ? TrialSpawnerState.EJECTING_REWARD : TrialSpawnerState.WAITING_FOR_REWARD_EJECTION;
    }

    private static boolean eligible(ServerLevel level, ServerPlayer player) {
        return !(player instanceof FakePlayer) && !player.hasDisconnected() && player.isAlive()
                && !player.isCreative() && !player.isSpectator() && player.level() == level
                && level.getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private ArrayList<ServerPlayer> nearby(ServerLevel level) {
        var nearby = new ArrayList<ServerPlayer>();
        var center = Vec3.atCenterOf(worldPosition);
        level.getEntities(EntityTypeTest.forClass(ServerPlayer.class), new AABB(worldPosition).inflate(RANGE),
                player -> eligible(level, player) && player.distanceToSqr(center) <= RANGE * RANGE, nearby, HallWave.LIMIT);
        nearby.removeIf(player -> !HallWaveMobs.visible(level, worldPosition, player));
        return nearby;
    }

    private boolean advance(ServerLevel level, long now) {
        if (wave != null && wave.cooling()) {
            if (!wave.ready(now)) return false;
            wave = null;
            return true;
        }
        if (wave != null && wave.complete()) {
            return wave.eject(now, (player, key) -> eject(level, player, key));
        }

        var nearby = nearby(level);
        if (nearby.isEmpty()) return false;

        boolean changed = false;
        if (wave == null) {
            boolean hard = nearby.stream().anyMatch(player -> player.hasEffect(MobEffects.BAD_OMEN)
                    && player.removeEffect(MobEffects.BAD_OMEN));
            wave = new HallWave(hard ? ominous : normal, hard, level.getRandom().nextLong(), nearby.get(0).getUUID(), now);
            changed = true;
        }
        ServerPlayer target = null;
        for (ServerPlayer player : nearby) {
            changed |= wave.join(player.getUUID());
            if (target == null && wave.participating(player.getUUID())) target = player;
        }
        changed |= wave.reconcile(id -> HallWaveMobs.present(level, worldPosition, id));
        if (target != null && wave.canSpawn(now)) {
            changed |= HallWaveMobs.spawn(level, worldPosition, wave, target, now);
        }
        return changed;
    }

    private boolean eject(ServerLevel level, UUID player, boolean key) {
        var stack = key ? new ItemStack((wave.ominous ? ProvingHalls.OMINOUS_KEY : ProvingHalls.KEY).get())
                : new ItemStack(wave.ominous ? Items.GOLDEN_APPLE : Items.COOKED_BEEF, wave.ominous ? 1 : 4);
        var drop = new ItemEntity(level, worldPosition.getX() + 0.5, worldPosition.getY() + 1.1,
                worldPosition.getZ() + 0.5, stack);
        drop.setTarget(player);
        drop.setDefaultPickUpDelay();
        return level.addFreshEntity(drop);
    }

    // Forge posts this after death cancellation has resolved, even with doMobLoot off.
    // Canceling drops suppresses items only. Credit now, before removal loses the attacker.
    @SubscribeEvent(receiveCanceled = true)
    public static void onDrops(LivingDropsEvent event) {
        if (!(event.getEntity() instanceof Mob mob) || !(mob.level() instanceof ServerLevel level)
                || !mob.isDeadOrDying()
                || level.getDifficulty() == Difficulty.PEACEFUL || !level.getServer().isSameThread()) return;
        BlockPos pos = HallWaveMobs.owner(mob);
        if (pos == null || !(mob.getKillCredit() instanceof ServerPlayer killer)
                || !eligible(level, killer)) return;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk != null && chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) instanceof HallSpawnerEntity hall
                && !hall.isRemoved() && hall.wave != null && hall.generated()
                && hall.wave.killed(mob.getUUID(), killer.getUUID(), level.getGameTime())) {
            chunk.setUnsaved(true);
        }
    }
}
