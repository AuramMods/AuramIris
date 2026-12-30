package art.arcane.iris.auram.halls;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.monster.AbstractSkeleton;
import net.minecraft.world.entity.monster.Slime;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.ForgeEventFactory;

import java.util.UUID;

final class HallWaveMobs {
    private static final String OWNER = "irisworldgen:hall_spawner";

    private HallWaveMobs() {}

    static BlockPos owner(Mob mob) {
        if (!mob.getTags().contains(OWNER)) return null;
        var data = mob.getPersistentData();
        return data.contains(OWNER, Tag.TAG_LONG) ? BlockPos.of(data.getLong(OWNER)) : null;
    }

    static boolean present(ServerLevel level, BlockPos origin, UUID id) {
        if (!(level.getEntity(id) instanceof Mob mob) || !origin.equals(owner(mob))) return false;
        if (mob.distanceToSqr(Vec3.atCenterOf(origin)) <= 48 * 48) return true;
        mob.discard();
        return false;
    }

    static boolean visible(ServerLevel level, BlockPos origin, ServerPlayer player) {
        return loaded(level, origin, player.blockPosition(), 1)
                && seesSpawner(level, origin, player.getEyePosition(), player);
    }

    private static boolean seesSpawner(ServerLevel level, BlockPos origin, Vec3 eye, ServerPlayer player) {
        var ray = new ClipContext(eye, Vec3.atCenterOf(origin), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, player);
        return level.clip(ray).getBlockPos().equals(origin);
    }

    // Ray tracing and collision checks can read adjacent cells. Never request a missing chunk.
    private static boolean loaded(ServerLevel level, BlockPos from, BlockPos to, int margin) {
        int minX = (Math.min(from.getX(), to.getX()) - margin) >> 4;
        int minZ = (Math.min(from.getZ(), to.getZ()) - margin) >> 4;
        int maxX = (Math.max(from.getX(), to.getX()) + margin) >> 4;
        int maxZ = (Math.max(from.getZ(), to.getZ()) + margin) >> 4;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) return false;
            }
        }
        return true;
    }

    static boolean spawn(ServerLevel level, BlockPos origin, HallWave wave, ServerPlayer target, long now) {
        var random = level.getRandom();
        var choice = wave.config.pick(random.nextInt(wave.config.weight()));
        for (int attempt = 0; attempt < 8; attempt++) {
            BlockPos feet = origin.offset(random.nextInt(9) - 4, random.nextInt(4) - 2, random.nextInt(9) - 4);
            if (!level.isInWorldBounds(feet.below()) || !level.isInWorldBounds(feet.above(2))
                    || !level.getWorldBorder().isWithinBounds(feet) || !level.isPositionEntityTicking(feet)
                    || !loaded(level, origin, feet, 3) || !level.getBlockState(feet).isAir()
                    || !level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
                    || !seesSpawner(level, origin, Vec3.atCenterOf(feet), target)) continue;
            EntityType<? extends Mob> type = switch (choice.kind()) {
                case ZOMBIE -> EntityType.ZOMBIE;
                case HUSK -> EntityType.HUSK;
                case SKELETON, BREEZE, BOGGED -> EntityType.SKELETON;
                case STRAY -> EntityType.STRAY;
                case SLIME -> EntityType.SLIME;
                case SPIDER -> EntityType.SPIDER;
                case CAVE_SPIDER -> EntityType.CAVE_SPIDER;
                case SILVERFISH -> EntityType.SILVERFISH;
            };
            Mob mob = type.create(level);
            if (mob == null) return false;
            mob.moveTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, random.nextFloat() * 360, 0);
            var group = mob instanceof Zombie ? new Zombie.ZombieGroupData(choice.baby(), false) : null;
            ForgeEventFactory.onFinalizeSpawn(mob, level, level.getCurrentDifficultyAt(feet),
                    MobSpawnType.SPAWNER, group, null);
            if (mob.isSpawnCancelled() || mob.isRemoved()) return false;
            if (mob instanceof Slime slime) slime.setSize(choice.slimeSize(), true);
            if (mob instanceof Zombie zombie) zombie.setBaby(choice.baby());
            if (!feet.equals(mob.blockPosition()) || !level.noCollision(mob)
                    || !ForgeEventFactory.checkSpawnPosition(mob, level, MobSpawnType.SPAWNER)) return false;
            // Random jockeys are not part of the selected profile or its accounting.
            mob.ejectPassengers();
            mob.setCanPickUpLoot(false);
            equip(mob, choice);
            mob.setTarget(target);
            if (!mob.addTag(OWNER)) return false;
            mob.getPersistentData().putLong(OWNER, origin.asLong());
            if (!level.addFreshEntity(mob)) return false;
            if (!wave.spawned(mob.getUUID(), now)) {
                mob.discard();
                return false;
            }
            mob.spawnAnim();
            return true;
        }
        return false;
    }

    private static void equip(Mob mob, HallWaveConfig.Choice choice) {
        if (choice.gear() != HallWaveConfig.Gear.NONE) {
            mob.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.CHAINMAIL_HELMET));
            mob.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.CHAINMAIL_CHESTPLATE));
        }
        if (mob instanceof AbstractSkeleton) {
            var bow = new ItemStack(Items.BOW);
            if (choice.gear() == HallWaveConfig.Gear.RANGED) bow.enchant(Enchantments.POWER_ARROWS, 1);
            if (choice.kind() == HallWaveConfig.Kind.BREEZE) bow.enchant(Enchantments.PUNCH_ARROWS, 2);
            if (choice.kind() == HallWaveConfig.Kind.BOGGED) {
                mob.setItemSlot(EquipmentSlot.OFFHAND, PotionUtils.setPotion(new ItemStack(Items.TIPPED_ARROW), Potions.POISON));
            }
            mob.setItemSlot(EquipmentSlot.MAINHAND, bow);
        } else if (choice.gear() == HallWaveConfig.Gear.MELEE) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
        }
        for (var slot : EquipmentSlot.values()) mob.setDropChance(slot, choice.dropChance());
    }
}
