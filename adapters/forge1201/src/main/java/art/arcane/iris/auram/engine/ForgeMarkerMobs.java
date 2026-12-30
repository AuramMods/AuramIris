package art.arcane.iris.auram.engine;

import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.structure.placement.LootResolver;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.loot.IrisLoot;
import art.arcane.iris.world.loot.MinecraftLootTable;
import art.arcane.volmlib.util.math.RNG;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Panda;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.event.ForgeEventFactory;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

/** One already selected Iris marker ordinal. The caller owns eligibility, exhaustion and claims. */
public final class ForgeMarkerMobs {
    private ForgeMarkerMobs() {}

    /**
     * The predicate may bind the configured mob's UUID and veto addition. False or an exception
     * after that point does not undo the binding and must never trigger a blind retry.
     */
    public static boolean spawn(ServerLevel level, BlockPos spawn, IrisEntity definition, RNG rng,
                                Predicate<Mob> beforeInsert) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Marker spawn off server thread");
        if (definition == null || definition.isCompatExcluded() || !level.isInWorldBounds(spawn)) return false;
        if (definition.isSpecialType()) {
            IrisLogging.warnOnce("auram-special-mob:" + definition.getSpecialType(),
                    "Iris marker requires an external mob provider for " + definition.getSpecialType());
            return false;
        }
        var type = type(definition.getType());
        if (type == null) {
            IrisLogging.warnOnce("auram-marker-type:" + definition.getType(),
                    "Unknown Iris marker entity type " + definition.getType());
            return false;
        }
        if (level.getDifficulty() == Difficulty.PEACEFUL && !allowedInPeaceful(type)) return false;
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        for (int x = cx - 1; x <= cx + 1; x++) {
            for (int z = cz - 1; z <= cz + 1; z++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) return false;
            }
        }

        // Use the raw factory. EntityType.spawn would also finalize and insert before binding.
        if (!(type.create(level) instanceof Mob mob)) return false;
        try {
            double y = spawn.getY() + (definition.getSurface().isFluid() ? 0.5 : 0);
            mob.moveTo(spawn.getX() + 0.5, y, spawn.getZ() + 0.5, 0F, 0F);
            mob.yHeadRot = mob.yBodyRot = mob.getYRot();
            ForgeEventFactory.onFinalizeSpawn(mob, level, level.getCurrentDifficultyAt(spawn),
                    reason(definition.getReason()), null, null);
            // A null group or canceled initialization is legal. Forge tracks spawn veto separately.
            if (!pending(mob, level, spawn)) return false;
            configure(mob, definition, rng);
            if (!pending(mob, level, spawn)) return false;
            var uuid = mob.getUUID();
            if (!beforeInsert.test(mob) || !pending(mob, level, spawn) || !uuid.equals(mob.getUUID())) return false;

            // tryAddFreshEntityWithPassengers only reports a duplicate UUID, losing a join veto.
            if (!level.addFreshEntity(mob) || !mob.isAddedToWorld() || mob.isRemoved()) return false;
            addNativePassengers(level, mob);
            mob.playAmbientSound();
            return uuid.equals(mob.getUUID()) && mob.isAddedToWorld() && !mob.isRemoved();
        } finally {
            // Vanilla initialization can attach a baby zombie to an already live chicken.
            if (!mob.isAddedToWorld()) mob.unRide();
        }
    }

    private static boolean pending(Mob mob, ServerLevel level, BlockPos spawn) {
        return !mob.isSpawnCancelled() && !mob.isAddedToWorld() && mob.isAlive()
                && mob.level() == level && spawn.equals(mob.blockPosition());
    }

    // Only passengers produced by native initialization. They never inherit the marker binding.
    private static void addNativePassengers(ServerLevel level, Entity parent) {
        for (var rider : parent.getPassengers()) {
            if (rider.isAddedToWorld() || rider.getVehicle() != parent) continue;
            if (rider.level() != level || rider.isRemoved() || !level.addFreshEntity(rider)) {
                rider.stopRiding();
            } else {
                addNativePassengers(level, rider);
            }
        }
    }

    static EntityType<?> type(String name) {
        var key = key(name);
        return key == null ? null : BuiltInRegistries.ENTITY_TYPE.getOptional(key).orElse(null);
    }

    private static ResourceLocation key(String name) {
        return name == null || name.isBlank() ? null : ResourceLocation.tryParse(name.trim().toLowerCase(Locale.ROOT));
    }

    // VolmLib's MobSpawnType adapter predates EntityType.isAllowedInPeaceful.
    static boolean allowedInPeaceful(EntityType<?> type) {
        return type.getCategory().isFriendly() || type == EntityType.PIGLIN || type == EntityType.HOGLIN
                || type == EntityType.SHULKER || type == EntityType.ENDER_DRAGON;
    }

    static MobSpawnType reason(String name) {
        if (name == null) return MobSpawnType.NATURAL;
        return switch (name.trim().toUpperCase(Locale.ROOT)) {
            case "JOCKEY", "MOUNT" -> MobSpawnType.JOCKEY;
            case "CHUNK_GEN" -> MobSpawnType.CHUNK_GENERATION;
            case "SPAWNER", "TRIAL_SPAWNER" -> MobSpawnType.SPAWNER;
            case "EGG", "BUILD_SNOWMAN", "BUILD_IRONGOLEM", "BUILD_COPPERGOLEM", "BUILD_WITHER",
                    "SLIME_SPLIT", "SILVERFISH_BLOCK", "TRAP", "ENDER_PEARL", "EXPLOSION", "ENCHANTMENT",
                    "OMINOUS_ITEM_SPAWNER", "POTION_EFFECT", "REANIMATE" -> MobSpawnType.TRIGGERED;
            case "SPAWNER_EGG" -> MobSpawnType.SPAWN_EGG;
            case "LIGHTNING", "VILLAGE_INVASION", "RAID", "CUSTOM", "SHOULDER_ENTITY", "BEEHIVE" -> MobSpawnType.EVENT;
            case "VILLAGE_DEFENSE", "SPELL" -> MobSpawnType.MOB_SUMMONED;
            case "BREEDING", "OCELOT_BABY", "DUPLICATION", "REHYDRATION" -> MobSpawnType.BREEDING;
            case "REINFORCEMENTS" -> MobSpawnType.REINFORCEMENT;
            case "NETHER_PORTAL" -> MobSpawnType.STRUCTURE;
            case "DISPENSE_EGG" -> MobSpawnType.DISPENSER;
            case "INFECTION", "CURED", "DROWNED", "SHEARED", "PIGLIN_ZOMBIFIED", "FROZEN",
                    "METAMORPHOSIS" -> MobSpawnType.CONVERSION;
            case "PATROL" -> MobSpawnType.PATROL;
            case "COMMAND" -> MobSpawnType.COMMAND;
            case "BUCKET" -> MobSpawnType.BUCKET;
            default -> MobSpawnType.NATURAL;
        };
    }

    static Component authoredName(String name) {
        return name == null || name.isBlank() ? null : Component.literal(MinecraftLootTable.colored(name));
    }

    private static void configure(Mob mob, IrisEntity definition, RNG rng) {
        // A blank custom component hides native titles, including villager professions.
        var name = authoredName(definition.getCustomName());
        if (name != null) {
            mob.setCustomName(name);
            mob.setCustomNameVisible(definition.isCustomNameVisible());
        }
        mob.setGlowingTag(definition.isGlowing());
        mob.setNoGravity(!definition.isGravity());
        mob.setInvulnerable(definition.isInvulnerable());
        mob.setSilent(definition.isSilent());
        if (definition.isKeepEntity() || IrisSettings.get().getWorld().isForcePersistEntities()
                || !definition.isRemovable() || mob instanceof Villager) {
            mob.setPersistenceRequired();
        }
        if (!mob.getType().canSerialize()) {
            IrisLogging.warnOnce("auram-marker-save:" + definition.getType(),
                    "Iris marker mob cannot be serialized: " + definition.getType());
        }

        attributes(mob, definition, rng);
        // This adapter has no separate awareness tick hook. Unaware mobs stay passive via NoAI.
        mob.setNoAi(!definition.isAi() || !definition.isAware());
        mob.setCanPickUpLoot(definition.isPickupItems());
        if (definition.isFireproof()) {
            mob.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, MobEffectInstance.INFINITE_DURATION,
                    0, false, false));
        }
        equip(mob, EquipmentSlot.HEAD, definition.getHelmet(), rng);
        equip(mob, EquipmentSlot.CHEST, definition.getChestplate(), rng);
        equip(mob, EquipmentSlot.LEGS, definition.getLeggings(), rng);
        equip(mob, EquipmentSlot.FEET, definition.getBoots(), rng);
        equip(mob, EquipmentSlot.MAINHAND, definition.getMainHand(), rng);
        equip(mob, EquipmentSlot.OFFHAND, definition.getOffHand(), rng);
        if (definition.isBaby()) mob.setBaby(true);
        if (mob instanceof Panda panda) {
            panda.setMainGene(gene(definition.getPandaMainGene()));
            panda.setHiddenGene(gene(definition.getPandaHiddenGene()));
        }
    }

    private static Panda.Gene gene(String value) {
        return value == null ? Panda.Gene.NORMAL : Panda.Gene.byName(value.trim().toLowerCase(Locale.ROOT));
    }

    private static void equip(Mob mob, EquipmentSlot slot, IrisLoot gear, RNG rng) {
        var stack = equipment(gear, rng);
        if (stack != null && !stack.isEmpty()) mob.setItemSlot(slot, stack);
    }

    static ItemStack equipment(IrisLoot gear, RNG rng) {
        return gear != null && LootResolver.oneIn(rng, gear.getRarity()) ? ForgeIrisLoot.stack(gear, rng) : null;
    }

    static Attribute attribute(String name) {
        var key = key(name);
        if (key == null) return null;
        var exact = BuiltInRegistries.ATTRIBUTE.getOptional(key);
        if (exact.isPresent()) return exact.get();
        return "minecraft:max_health".equals(key.toString()) ? Attributes.MAX_HEALTH : null;
    }

    private static void attributes(Mob mob, IrisEntity definition, RNG rng) {
        int index = 0;
        for (var modifier : definition.getAttributes()) {
            index++;
            if (rng.nextDouble() >= modifier.getChance()) continue;
            var attribute = attribute(modifier.getAttribute());
            if (attribute == null) {
                IrisLogging.warnOnce("auram-marker-attribute:" + modifier.getAttribute(),
                        "Unknown Iris marker attribute " + modifier.getAttribute());
                continue;
            }
            var instance = mob.getAttribute(attribute);
            if (instance == null) continue;
            var name = modifier.getName();
            if (name == null || name.isBlank()) name = "modifier";
            String id = "iris:" + name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9/._-]", "_") + "_" + index;
            var uuid = UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8));
            var operation = modifier.getOperation();
            var mode = switch (operation == null ? "" : operation.trim().toUpperCase(Locale.ROOT)) {
                case "ADD_SCALAR", "ADD_MULTIPLIED_BASE" -> AttributeModifier.Operation.MULTIPLY_BASE;
                case "MULTIPLY_SCALAR_1", "ADD_MULTIPLIED_TOTAL" -> AttributeModifier.Operation.MULTIPLY_TOTAL;
                default -> AttributeModifier.Operation.ADDITION;
            };
            instance.removeModifier(uuid);
            instance.addPermanentModifier(new AttributeModifier(uuid, id, modifier.getAmount(rng), mode));
        }
    }
}
