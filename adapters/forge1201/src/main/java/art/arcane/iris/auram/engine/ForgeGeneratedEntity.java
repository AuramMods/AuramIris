package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.Callbacks;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.CustomRequest;
import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.CustomResult;
import art.arcane.iris.generation.mantle.CustomBlockOwnership;
import art.arcane.iris.integration.Identifier;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.function.BiFunction;

import static art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult.APPLIED;
import static art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ApplyResult.DEFERRED;

/** Durable provenance travels with the generated entity, not with whatever later occupies its cell. */
public final class ForgeGeneratedEntity {
    private static final String KEY = "irisworldgen:generated";
    private static final String TILE = "tile";
    private static final String LOOT = "loot";

    private ForgeGeneratedEntity() {}

    // DUMMY promotion discards all NBT. Use the registered entity id for known vanilla carriers.
    // No block entity constructors or level reads run on the generation worker.
    public static void stamp(CompoundTag pending, BlockPos pos, BlockState state) {
        var block = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (block == null) return;

        // Hall payloads are the only non-vanilla entities authorized here. Match both
        // registry keys exactly and require the registered type to accept this state.
        if (isHallBlock(block.toString())) {
            for (var type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
                var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
                if (id != null && isAuthorizedHallPair(block.toString(), id.toString()) && type.isValid(state)) {
                    putStamp(pending, pos, block.toString(), id.toString());
                    return;
                }
            }
            return;
        }

        // Preserve the worldhooks vanilla behavior without trusting other Iris or mod IDs.
        if (!"minecraft".equals(block.getNamespace())) return;
        for (var type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
            var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
            if (id != null && "minecraft".equals(id.getNamespace()) && type.isValid(state)) {
                putStamp(pending, pos, block.toString(), id.toString());
                return;
            }
        }
    }

    static boolean isHallBlock(String id) {
        return "irisworldgen:trial_spawner".equals(id) || "irisworldgen:vault".equals(id);
    }

    /** Exact block/type authorization for original Iris proving-hall entities. */
    public static boolean isAuthorizedHallPair(String blockId, String entityId) {
        return ("irisworldgen:trial_spawner".equals(blockId)
                && "irisworldgen:trial_spawner".equals(entityId))
                || ("irisworldgen:vault".equals(blockId)
                && "irisworldgen:vault".equals(entityId));
    }

    private static void putStamp(CompoundTag pending, BlockPos pos, String blockId, String entityId) {
        CompoundTag origin = new CompoundTag();
        origin.putLong("pos", pos.asLong());
        origin.putString("block", blockId);
        CompoundTag data = new CompoundTag();
        data.put(KEY, origin);
        pending.put("ForgeData", data);
        pending.putString("id", entityId);
    }

    /** Provenance and pristine checks used before an authored hall tile payload is loaded. */
    public static boolean authorizedHallEntity(BlockEntity entity, BlockPos pos) {
        if (entity == null || pos == null || entity.isRemoved()
                || !isAuthorizedHallPair(blockId(entity), typeId(entity))) return false;
        return owns(entity, pos) && pristineEntity(entity);
    }

    static boolean pendingHall(BlockPos pos, String block, String type, CompoundTag data) {
        return isAuthorizedHallPair(block, type) && pendingTile(pos, block, data);
    }

    // Storage has its own interaction gate. Hall blocks require their matching key or a
    // visible eligible player. Only vanilla tiles without these triggers use proximity.
    static boolean pendingPassiveTile(BlockPos pos, BlockEntity entity,
                                      BiFunction<BlockPos, BlockEntity, CompoundTag> liveData) {
        var state = entity.getBlockState();
        if (entity.isRemoved() || !pos.equals(entity.getBlockPos()) || ForgeBlock.isStorageChest(state)
                || !entity.getType().isValid(state)) return false;
        var block = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        if (block == null || type == null || !"minecraft".equals(block.getNamespace())
                || !"minecraft".equals(type.getNamespace())) return false;
        var data = liveData.apply(pos, entity);
        return data != null && pendingTile(pos, block.toString(), data);
    }

    private static boolean pendingTile(BlockPos pos, String block, CompoundTag data) {
        if (!data.contains(KEY, Tag.TAG_COMPOUND)) return false;
        var receipt = data.getCompound(KEY);
        return block.equals(receipt.getString("block"))
                && receipt.contains("pos", Tag.TAG_LONG) && receipt.getLong("pos") == pos.asLong()
                && !receipt.getBoolean(TILE) && !receipt.getBoolean(LOOT);
    }

    static String blockId(BlockEntity entity) {
        var id = BuiltInRegistries.BLOCK.getKey(entity.getBlockState().getBlock());
        return id == null ? "" : id.toString();
    }

    static String typeId(BlockEntity entity) {
        var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        return id == null ? "" : id.toString();
    }

    private static boolean pristineEntity(BlockEntity entity) {
        // Promotion loads a minimal stamped tag. Constructor defaults can differ after load
        // (vanilla spawner Delay, Veil tooltip data). Reproduce that transition off-world.
        var pos = entity.getBlockPos();
        var state = entity.getBlockState();
        var pending = new CompoundTag();
        pending.putInt("x", pos.getX());
        pending.putInt("y", pos.getY());
        pending.putInt("z", pos.getZ());
        stamp(pending, pos, state);
        if (!stamped(pending) || !typeId(entity).equals(pending.getString("id"))) return false;

        var blank = entity.getType().create(pos, state);
        if (blank == null || blank == entity || blank.getLevel() != null || blank.getType() != entity.getType()) {
            return false;
        }
        blank.load(pending);
        // Compare the entire save, including the original receipt and all foreign fields.
        return entity.saveWithoutMetadata().equals(blank.saveWithoutMetadata());
    }

    static Callbacks callbacks(ForgeDeferredWrites.Budget budget) {
        return new Callbacks(
                request -> budget.take() ? guarded(request.world(), request.position(), TILE,
                        () -> ForgeTileLootCallbacks.applyTile(request)) : DEFERRED,
                request -> budget.take() ? custom(request) : CustomResult.deferred(),
                request -> budget.take() ? guarded(request.world(), request.position(), LOOT,
                        () -> ForgeTileLootCallbacks.applyLoot(request)) : DEFERRED,
                ForgeTileLootCallbacks.bindingHooks(budget::take));
    }

    // A bare identifier is not evidence that an ordinary live block still belongs to Iris.
    // Resolve only registered targets on unchanged, generated and unconfigured carriers.
    private static CustomResult custom(CustomRequest request) {
        if (!(request.world().nativeHandle() instanceof ServerLevel level) || !level.getServer().isSameThread()
                || request.existingOwnership() != null || !request.state().hasTileEntity()
                || request.state().isStorage()) return CustomResult.deferred();
        var p = request.position();
        var pos = new BlockPos(p.x(), p.y(), p.z());
        var replacement = resolve(level.registryAccess().registryOrThrow(Registries.BLOCK), request.identifier());
        if (replacement == null || replacement.nativeHandle() == request.state().nativeHandle()) {
            return CustomResult.deferred();
        }
        var carrier = target(request.world(), level, pos);
        if (carrier == null || carrier.entity.getBlockState() != request.state().nativeHandle()
                || carrier.done(TILE) || carrier.done(LOOT) || !carrier.pristine()) return CustomResult.deferred();
        synchronized (request.chunk()) {
            var original = request.chunk().get(p.x() & 15, p.y() - request.world().minHeight(), p.z() & 15,
                    NativeBlockState.class);
            if (original == null || original.nativeHandle() != request.state().nativeHandle()
                    || !request.identifier().equals(request.chunk().get(p.x() & 15,
                    p.y() - request.world().minHeight(), p.z() & 15, Identifier.class))) return CustomResult.deferred();
        }
        if (carrier.chunk.getBlockState(pos) != request.state().nativeHandle()
                || carrier.chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) != carrier.entity) return CustomResult.deferred();
        request.world().setBlock(p.x(), p.y(), p.z(), replacement, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        if (carrier.chunk.getBlockState(pos) != replacement.nativeHandle()) return CustomResult.deferred();
        return CustomResult.applied(new CustomBlockOwnership.Entry(request.identifier(),
                token(p, request.identifier()), false));
    }

    static ForgeBlock resolve(Registry<Block> registry, Identifier identifier) {
        ForgeBlock block = ForgeBlock.parse(registry, identifier.toString());
        return block == null || block.isAir() ? null : block;
    }

    static String token(NativeBlockPoint p, Identifier identifier) {
        return "irisworldgen:native/" + p.x() + "/" + p.y() + "/" + p.z() + "/" + identifier;
    }

    @FunctionalInterface
    private interface Apply {
        ApplyResult run() throws Exception;
    }

    private static ApplyResult guarded(NativeWorld world, NativeBlockPoint point, String pass, Apply write)
            throws Exception {
        if (!(world.nativeHandle() instanceof ServerLevel level) || !level.getServer().isSameThread()) return DEFERRED;
        BlockPos pos = new BlockPos(point.x(), point.y(), point.z());
        var target = target(world, level, pos);
        if (target == null) {
            // A pending same-material replacement can outlive a break/place event (logout,
            // shutdown or a mod editing the world directly). Never write into the new entity.
            return unownedVanilla(world, level, pos) ? APPLIED : DEFERRED;
        }
        if (target.done(pass) || target.done(LOOT)) return APPLIED;
        var state = target.entity.getBlockState();
        Target partner = null;
        if (LOOT.equals(pass) && state.getBlock() instanceof ChestBlock
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
            partner = target(world, level, other);
            if (partner == null) {
                if (!unownedVanilla(world, level, other)) return DEFERRED;
                target.finish(LOOT);
                return APPLIED;
            }
            if (pos.getX() > other.getX() || pos.getX() == other.getX() && pos.getZ() > other.getZ()) {
                // The canonical half commits both receipts, even if this half ran first.
                return APPLIED;
            }
            if (partner.done(pass)) {
                target.finish(LOOT);
                return APPLIED;
            }
        }
        // Loading tile data can clear a container even if the payload has no Items list.
        // Inspect NBT first because Container.isEmpty can unpack a native loot table.
        if (target.occupied() || partner != null && partner.occupied()
                || TILE.equals(pass) && !target.pristine()) {
            // Retire a protected record without writing. A receipt alone cannot prove configuration.
            target.finish(pass);
            if (partner != null) partner.finish(pass);
            return APPLIED;
        }
        ApplyResult result = DEFERRED;
        try {
            result = write.run();
            return result;
        } finally {
            // A native callback may fail after filling some slots. Do not allow a later retry
            // to refill an inventory that has since been emptied.
            if (result == APPLIED || target.occupied() || partner != null && partner.occupied()) {
                target.finish(pass);
                if (partner != null) partner.finish(pass);
            }
        }
    }

    static boolean pendingOwner(NativeWorld world, ServerLevel level, BlockPos pos) {
        var live = liveTarget(world, level, pos);
        return live != null && pendingOwner(live.entity, pos);
    }

    static boolean pendingOwner(BlockEntity entity, BlockPos pos) {
        return owns(entity, pos) && !entity.getPersistentData().getCompound(KEY).getBoolean(LOOT);
    }

    private static boolean unownedVanilla(NativeWorld world, ServerLevel level, BlockPos pos) {
        var live = liveTarget(world, level, pos);
        if (live == null) return false;
        var block = BuiltInRegistries.BLOCK.getKey(live.entity.getBlockState().getBlock());
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(live.entity.getType());
        return block != null && type != null && "minecraft".equals(block.getNamespace())
                && "minecraft".equals(type.getNamespace()) && !owns(live.entity, pos);
    }

    static boolean lootTarget(NativeWorld world, ServerLevel level, BlockPos pos, BlockState expected) {
        var first = target(world, level, pos);
        if (first == null || first.done(LOOT) || first.entity.getBlockState() != expected) return false;
        if (!(expected.getBlock() instanceof ChestBlock) || expected.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return true;
        }
        BlockPos other = pos.relative(ChestBlock.getConnectedDirection(expected));
        var second = target(world, level, other);
        if (second == null || second.done(LOOT)) return false;
        var state = second.entity.getBlockState();
        return state.is(expected.getBlock()) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && state.getValue(ChestBlock.TYPE) != expected.getValue(ChestBlock.TYPE)
                && other.relative(ChestBlock.getConnectedDirection(state)).equals(pos);
    }

    static boolean stamped(CompoundTag previous) {
        return previous != null && previous.getCompound("ForgeData").contains(KEY, Tag.TAG_COMPOUND);
    }

    private static Target target(NativeWorld world, ServerLevel level, BlockPos pos) {
        var live = liveTarget(world, level, pos);
        return live != null && owns(live.entity, pos) ? live : null;
    }

    private static Target liveTarget(NativeWorld world, ServerLevel level, BlockPos pos) {
        if (!world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return null;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || chunk.getLevel() != level) return null;
        var entity = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        if (entity == null || entity.isRemoved() || entity.getLevel() != level
                || entity.getBlockState() != chunk.getBlockState(pos)) return null;
        return new Target(chunk, entity);
    }

    static boolean owns(BlockEntity entity, BlockPos pos) {
        var receipt = entity.saveWithoutMetadata().getCompound("ForgeData").getCompound(KEY);
        var block = BuiltInRegistries.BLOCK.getKey(entity.getBlockState().getBlock());
        return block != null && entity.getBlockPos().equals(pos) && receipt.contains("pos", Tag.TAG_LONG)
                && receipt.getLong("pos") == pos.asLong() && receipt.getString("block").equals(block.toString());
    }

    record Target(LevelChunk chunk, BlockEntity entity) {
        boolean done(String pass) {
            return entity.getPersistentData().getCompound(KEY).getBoolean(pass);
        }

        boolean pristine() {
            return pristineEntity(entity);
        }

        boolean occupied() {
            var tag = entity.saveWithoutMetadata();
            return tag.contains("LootTable") || !tag.getList("Items", Tag.TAG_COMPOUND).isEmpty();
        }

        void finish(String pass) {
            if (entity.isRemoved() || chunk.getBlockEntity(entity.getBlockPos(), LevelChunk.EntityCreationType.CHECK) != entity) return;
            var receipt = entity.getPersistentData().getCompound(KEY);
            receipt.putBoolean(pass, true);
            // A TILE payload may itself contain items or a native table. Persist that fact now,
            // before a player can empty it while UPDATE is waiting on a later chunk pass.
            if (TILE.equals(pass) && occupied()) receipt.putBoolean(LOOT, true);
            chunk.setUnsaved(true);
        }
    }
}
