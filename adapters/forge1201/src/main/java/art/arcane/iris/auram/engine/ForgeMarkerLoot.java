package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.AuramIris;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineLifecycleTasks;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.iris.world.loot.IrisLootTable;
import art.arcane.iris.world.loot.LootDraw;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraftforge.eventbus.api.IEventBus;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Replaces only the base loot table of a mob created from an authored Iris marker. */
public final class ForgeMarkerLoot {
    private static final ResourceLocation TABLE = new ResourceLocation(AuramIris.MOD_ID, "entities/authored_marker");
    private static final String RECEIPT = AuramIris.MOD_ID + ":marker_loot";

    private ForgeMarkerLoot() {}

    public static void register(IEventBus bus) {
        MarkerLootEntry.register(bus);
    }

    // A saved mob can die before any new markers run, so register at engine startup.
    record Session(Engine engine, ForgeNativeWorld world, IrisChunkGenerator generator) {
        static Session open(Engine engine, ForgeNativeWorld world) {
            return world.nativeHandle() instanceof ServerLevel level
                    && level.getChunkSource().getGenerator() instanceof IrisChunkGenerator iris && iris.irisPackSelected()
                    ? new Session(engine, world, iris) : null;
        }

        boolean current(ServerLevel level) {
            return world.nativeHandle() == level && level.getChunkSource().getGenerator() == generator
                    && !engine.isShuttingDown() && !engine.hasFailed() && !engine.isStudio() && !engine.isPreview()
                    && engine.getWorld().platformWorld() == world;
        }
    }

    private static Engine current(ServerLevel level) {
        if (level == null || !level.getServer().isSameThread() || level.getServer().overworld() != level
                || !(IrisPlatforms.getOrNull() instanceof ForgePlatform platform)
                || !(platform.scheduler() instanceof ForgeTasks tasks)) return null;
        Session session = tasks.markerLoot();
        return session != null && session.current(level) ? session.engine() : null;
    }

    /** Called exactly once in the marker's gameplay lease, after finalization and before native insertion. */
    public static boolean bind(ServerLevel level, Engine engine, Mob mob, String definitionKey,
                               BlockPos marker, BlockPos spawn, int ordinal) {
        if (engine == null || current(level) != engine || mob == null || mob.level() != level
                || mob.isAddedToWorld() || mob.isRemoved() || mob.isSpawnCancelled() || !mob.isAlive()
                || marker == null || spawn == null || ordinal < 0 || !level.isInWorldBounds(marker)
                || !level.isInWorldBounds(spawn) || !spawn.equals(mob.blockPosition())) return false;
        try {
            IrisData data = engine.getData();
            var type = EntityType.getKey(mob.getType());
            List<String> keys = declared(data, definitionKey, type);
            if (keys == null) return false;
            if (keys.isEmpty()) return true;
            if (mob.lootTable != null || !mob.getType().getDefaultLootTable().equals(mob.getLootTable())
                    || mob.getPersistentData().contains(RECEIPT)
                    || level.getServer().getLootData().getLootTable(TABLE) == LootTable.EMPTY
                    || resolve(data, keys) == null) return false;

            var claim = new MarkerLootClaims.Claim(mob.getUUID(), type, definitionKey, marker, spawn, ordinal,
                    data.generationPackFingerprint(), engine.getSeedManager().getLoot(), keys);
            CompoundTag receipt = MarkerLootClaims.forLevel(level).reserve(claim);
            if (receipt == null) return false;
            mob.getPersistentData().put(RECEIPT, receipt);
            mob.lootTable = TABLE;
            return true;
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Could not bind Iris marker loot for " + definitionKey + " at " + marker, failure);
            return false;
        }
    }

    static List<String> declared(IrisData data, String definition, ResourceLocation type) {
        if (definition == null || definition.isBlank() || type == null) return null;
        var entity = data.getEntityLoader().load(definition);
        if (entity == null || entity.isCompatExcluded() || !definition.equals(entity.getLoadKey())
                || entity.getType() == null || !type.equals(ResourceLocation.tryParse(entity.getType()))
                || entity.getLoot() == null || entity.getLoot().getTables() == null) return null;
        return List.copyOf(entity.getLoot().getTables());
    }

    private static List<IrisLootTable> resolve(IrisData data, List<String> keys) {
        var tables = new ArrayList<IrisLootTable>();
        for (String key : keys) {
            if (key.isBlank()) return null;
            var table = data.getLootLoader().load(key);
            if (table == null || table.isCompatExcluded() || !key.equals(table.getLoadKey())) return null;
            tables.add(table);
        }
        return tables;
    }

    static List<ItemStack> drops(LootContext context) {
        ServerLevel level = context.getLevel();
        Engine engine = current(level);
        if (engine == null || !(context.getParamOrNull(LootContextParams.THIS_ENTITY) instanceof Mob mob)
                || mob.level() != level || !mob.isDeadOrDying() || mob.isRemoved() || mob.captureDrops() == null
                || level.getEntity(mob.getUUID()) != mob || !TABLE.equals(mob.getLootTable())
                || !level.getGameRules().getBoolean(GameRules.RULE_DOMOBLOOT)
                || context.getParamOrNull(LootContextParams.DAMAGE_SOURCE) == null
                || !mob.position().equals(context.getParamOrNull(LootContextParams.ORIGIN))) return List.of();

        // Forge assigns queriedLootTableId later, in modifyLoot. Check the executing table instead.
        LootTable table = level.getServer().getLootData().getLootTable(TABLE);
        if (table == LootTable.EMPTY || !context.hasVisitedElement(LootContext.createVisitedEntry(table))) {
            return List.of();
        }
        CompoundTag receipt = mob.getPersistentData().getCompound(RECEIPT);
        if (receipt.isEmpty()) return List.of();
        try {
            return EngineLifecycleTasks.call(engine, "auram_marker_loot", () -> {
                if (current(level) != engine) return List.of();
                return redeem(engine.getData(), engine.getSeedManager().getLoot(), MarkerLootClaims.forLevel(level),
                        mob.getUUID(), EntityType.getKey(mob.getType()), receipt);
            }, List.of());
        } catch (RuntimeException failure) {
            IrisLogging.reportError("Could not resolve Iris marker loot for " + mob.getUUID(), failure);
            return List.of();
        }
    }

    static List<ItemStack> redeem(IrisData data, long lootSeed, MarkerLootClaims ledger,
                                  UUID mob, ResourceLocation type, CompoundTag receipt) {
        var claim = ledger.pending(mob, type, receipt, data.generationPackFingerprint(), lootSeed);
        if (claim == null || !claim.tables().equals(declared(data, claim.definition(), type))) return List.of();
        var tables = resolve(data, claim.tables());
        if (tables == null || !ledger.consume(claim)) return List.of();

        // The original ModdedDeathLoot replaces base loot even for ADD. It uses the integer
        // spawn site and engine loot seed, with no player luck, inventory spreading or reroll.
        BlockPos pos = claim.spawn();
        var drops = new ArrayList<ItemStack>();
        for (var table : tables) {
            drops.addAll(LootDraw.draw(table, lootSeed, pos.getX(), pos.getY(), pos.getZ(),
                    (entry, index, random) -> ForgeIrisLoot.stack(entry, random)));
        }
        return drops;
    }
}
