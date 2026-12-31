package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.halls.HallSpawnerEntity;
import art.arcane.iris.auram.halls.HallVaultEntity;
import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.structure.object.IObjectLoot;
import art.arcane.iris.structure.object.IrisObjectPlacement;
import art.arcane.iris.structure.placement.LootResolver;
import art.arcane.iris.structure.placement.PlacedObject;
import art.arcane.iris.world.loot.IrisLootTable;
import art.arcane.iris.world.loot.IrisVanillaLootTable;
import art.arcane.iris.world.loot.KeptLoot;
import art.arcane.iris.world.loot.LootDraw;
import art.arcane.volmlib.nativelib.terrain.NativeBlockPoint;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import art.arcane.volmlib.util.mantle.runtime.MantleChunk;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.matter.Matter;
import art.arcane.volmlib.util.matter.MatterCavern;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.loot.LootDataId;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Forge 1.20.1 callbacks for Iris deferred tile, loot and native update records. */
public final class ForgeTileLootCallbacks {
    private static final String LOOT_TABLE_KEY = RandomizableContainerBlockEntity.LOOT_TABLE_TAG;

    private ForgeTileLootCallbacks() {
    }

    public static DeferredChunkWriteProcessor.Callbacks callbacks(
            DeferredChunkWriteProcessor.CustomApplier custom) {
        return new DeferredChunkWriteProcessor.Callbacks(
                ForgeTileLootCallbacks::applyTile,
                Objects.requireNonNull(custom, "custom"),
                ForgeTileLootCallbacks::applyLoot,
                bindingHooks());
    }

    public static DeferredChunkWriteProcessor.Callbacks callbacks() {
        return callbacks(request -> DeferredChunkWriteProcessor.CustomResult.deferred());
    }

    public static DeferredChunkWriteProcessor.ApplyResult applyTile(
            DeferredChunkWriteProcessor.TileRequest request) {
        if (request == null || request.position() == null) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        ServerLevel level = liveLevel(request.world());
        if (level == null || request.state() == null || request.tile() == null) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        BlockPos pos = blockPos(request.position());
        if (!level.isInWorldBounds(pos) || !level.isLoaded(pos)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        BlockState live = level.getBlockState(pos);
        if (!(request.state().nativeHandle() instanceof BlockState expected) || !live.equals(expected)
                || !sameMaterial(request.tile(), live)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        BlockEntity entity = level.getBlockEntity(pos);
        if (entity == null || !entity.getBlockState().equals(live)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }

        // Proving-hall tiles are an explicit, closed registry surface. A same-position
        // entity from another block or namespace must never receive hall configuration.
        ResourceLocation liveBlockId = BuiltInRegistries.BLOCK.getKey(live.getBlock());
        boolean hallBlock = liveBlockId != null && ForgeGeneratedEntity.isHallBlock(liveBlockId.toString());
        ResourceLocation liveEntityId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        if (hallBlock && (liveEntityId == null
                || !ForgeGeneratedEntity.isAuthorizedHallPair(liveBlockId.toString(), liveEntityId.toString())
                || !ForgeGeneratedEntity.authorizedHallEntity(entity, pos))) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }

        CompoundTag payload;
        try {
            payload = compound(request.tile().getProperties());
        } catch (RuntimeException malformed) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        ResourceLocation entityId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        if (entityId == null) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        String expectedId = entityId.toString();
        String payloadId = payload.contains("id") ? payload.getString("id") : "";
        if (hallBlock && (!payload.contains("id") || !expectedId.equals(payloadId))) {
            // Hall payloads are authored Iris data and must carry the full registered ID.
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (!payloadId.isBlank() && !expectedId.equals(normalizeId(payloadId))) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (hasNativeLootTable(entity) || entity instanceof Container container && !container.isEmpty()) {
            // A player or another mod owns the inventory now. Consume this stale Iris record
            // without replacing the live contents.
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        if (live.getBlock() instanceof ChestBlock && ChestBlockEntity.getOpenCount(level, pos) > 0) {
            // Never deserialize a chest while a player can be viewing it.
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        try {
            if (hallBlock) {
                // This is a configuration delta, not a disk image. A partial load would
                // also run other mods' load hooks with their metadata missing.
                boolean retained = entity instanceof HallSpawnerEntity spawner
                        ? spawner.applyGeneratedConfig(payload)
                        : entity instanceof HallVaultEntity vault && vault.applyGeneratedConfig(payload);
                if (!retained) return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
            } else {
                loadVanillaTile(entity, pos, expectedId, payload);
            }
            entity.setChanged();
            level.sendBlockUpdated(pos, live, live, Block.UPDATE_CLIENTS);
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        } catch (RuntimeException failure) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
    }

    static void loadVanillaTile(BlockEntity entity, BlockPos pos, String expectedId, CompoundTag payload) {
        // Never replace a mod's capabilities or the generated provenance.
        payload.remove("ForgeData");
        payload.remove("ForgeCaps");
        payload.putString("id", expectedId);
        payload.putInt("x", pos.getX());
        payload.putInt("y", pos.getY());
        payload.putInt("z", pos.getZ());
        entity.load(payload);
    }

    public static DeferredChunkWriteProcessor.ApplyResult applyLoot(
            DeferredChunkWriteProcessor.UpdateRequest request) {
        if (request == null || request.position() == null || request.engine() == null
                || request.engine().getDimension() == null) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        ServerLevel level = liveLevel(request.world());
        if (level == null || request.state() == null || !request.state().isStorageChest()) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (!(request.state().nativeHandle() instanceof BlockState expected)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        BlockPos pos = blockPos(request.position());
        if (!level.isInWorldBounds(pos) || !level.isLoaded(pos) || !level.getBlockState(pos).equals(expected)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (!canonicalChest(level, pos, expected)) {
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        BlockEntity entity = level.getBlockEntity(pos);
        if (!(entity instanceof RandomizableContainerBlockEntity randomizable)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (openChest(level, pos, expected) || hasNativeLootTable(entity)
                || connectedHalfHasNativeLootTable(level, pos, expected)) {
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        Container container = container(level, pos, expected, entity);
        if (container == null || !container.isEmpty()) {
            return container == null
                    ? DeferredChunkWriteProcessor.ApplyResult.DEFERRED
                    : DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }

        List<IrisLootTable> sources = resolveSources(request.engine(), request.chunk(),
                request.position(), request.state());
        if (sources == null) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (sources.isEmpty()) {
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        MinecraftServer server = level.getServer();
        long baseSeed = LootDraw.containerSeed(request.engine().getSeedManager().getLoot(),
                pos.getX(), pos.getY(), pos.getZ());
        // Resolve every selected table before filling the first slot. A temporarily missing
        // later table must not leave a half-filled container to be acknowledged on retry.
        record Draw(ResourceLocation key, LootTable table) {}
        List<Draw> draws = new ArrayList<>();
        List<IrisLootTable> authored = new ArrayList<>();
        for (IrisLootTable source : sources) {
            if (source == null) {
                continue;
            }
            ResourceLocation id = ResourceLocation.tryParse(source.minecraftKey(request.engine().getDimension().getLoadKey()));
            if (id == null) {
                return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
            }
            LootTable table = server.getLootData().getElement(new LootDataId<>(LootDataType.TABLE, id));
            if (table != null) draws.add(new Draw(id, table));
            else if (source instanceof IrisVanillaLootTable) return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
            else authored.add(source);
        }
        boolean keep = draws.size() == 1 && sources.size() == 1 && sources.get(0).isRerollable();
        var staged = new SimpleContainer(container.getContainerSize());
        ForgeIrisLoot.fill(staged, authored, request.engine().getSeedManager().getLoot(), pos);
        for (Draw draw : draws) {
            if (keep) break;
            var table = draw.table();
            LootParams params;
            try {
                params = new LootParams.Builder(level)
                        .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos))
                        .withParameter(LootContextParams.BLOCK_STATE, expected)
                        .withParameter(LootContextParams.BLOCK_ENTITY, entity)
                        .create(LootContextParamSets.CHEST);
                fillNative(table, staged, params, mixSeed(baseSeed, draw.key()));
            } catch (RuntimeException failure) {
                return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
            }
        }
        // Table generation can call mod hooks. Revalidate both halves before the first
        // live write, and never let a failed draw or a retry append to a populated inventory.
        if (!level.isLoaded(pos) || level.getBlockState(pos) != expected || level.getBlockEntity(pos) != entity
                || hasNativeLootTable(entity) || connectedHalfHasNativeLootTable(level, pos, expected)
                || !ForgeGeneratedEntity.lootTarget(request.world(), level, pos, expected)) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        var destination = container(level, pos, expected, entity);
        if (destination == null || destination.getContainerSize() != staged.getContainerSize()) {
            return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
        }
        if (openChest(level, pos, expected) || !destination.isEmpty()) {
            return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
        }
        if (keep) {
            // Let Minecraft (and Forge loot modifiers) roll a real registered table on first use.
            randomizable.setLootTable(draws.get(0).key(), KeptLoot.seed(request.engine().getSeedManager().getLoot(),
                    pos.getX(), pos.getY(), pos.getZ()));
            entity.setChanged();
        } else if (commitItems(destination, staged)) {
            entity.setChanged();
            level.sendBlockUpdated(pos, expected, expected, Block.UPDATE_CLIENTS);
        }
        return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
    }

    // A mod can synchronously populate another slot in response to setItem. Once that
    // happens, stop. The caller spends the receipt even if only part of the roll fit.
    static boolean commitItems(Container destination, SimpleContainer staged) {
        if (staged.isEmpty() || !destination.isEmpty()
                || destination.getContainerSize() != staged.getContainerSize()) return false;
        boolean changed = false;
        for (int i = 0; i < staged.getContainerSize(); i++) {
            if (staged.getItem(i).isEmpty()) continue;
            if (!destination.getItem(i).isEmpty()) break;
            destination.setItem(i, staged.getItem(i).copy());
            changed = true;
        }
        return changed;
    }

    private static void fillNative(LootTable table, SimpleContainer container, LootParams params, long seed) {
        table.fill(container, params, seed);
    }

    public static DeferredChunkWriteProcessor.BindingHooks bindingHooks() {
        return bindingHooks(() -> true);
    }

    static DeferredChunkWriteProcessor.BindingHooks bindingHooks(java.util.function.BooleanSupplier permit) {
        return new DeferredChunkWriteProcessor.BindingHooks() {
            @Override
            public boolean isExposedFluid(NativeWorld world, NativeBlockPoint position, MatterCavern cavern) {
                ServerLevel level = liveLevel(world);
                if (level == null || cavern == null || cavern.isAir()) {
                    return false;
                }
                BlockPos pos = blockPos(position);
                if (!level.isInWorldBounds(pos) || !level.isLoaded(pos)) {
                    return false;
                }
                FluidState fluid = level.getFluidState(pos);
                if (cavern.isWater() && !fluid.is(net.minecraft.world.level.material.Fluids.WATER)) {
                    return false;
                }
                if (cavern.isLava() && !fluid.is(net.minecraft.world.level.material.Fluids.LAVA)) {
                    return false;
                }
                return isAir(level, pos.below()) || isAir(level, pos.west()) || isAir(level, pos.east())
                        || isAir(level, pos.north()) || isAir(level, pos.south());
            }

            @Override
            public boolean isStorage(NativeBlockState state) {
                return state != null && state.isStorage();
            }

            @Override
            public boolean isStorageChest(NativeBlockState state) {
                return state != null && state.isStorageChest();
            }

            @Override
            public DeferredChunkWriteProcessor.ApplyResult refresh(
                    DeferredChunkWriteProcessor.UpdateRequest request) {
                if (!permit.getAsBoolean()) return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
                ServerLevel level = liveLevel(request.world());
                if (level == null || request.state() == null
                        || !(request.state().nativeHandle() instanceof BlockState expected)) {
                    return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
                }
                BlockPos pos = blockPos(request.position());
                if (!level.isInWorldBounds(pos) || !level.isLoaded(pos)
                        || !level.getBlockState(pos).equals(expected)) {
                    return DeferredChunkWriteProcessor.ApplyResult.DEFERRED;
                }
                level.blockUpdated(pos, expected.getBlock());
                return DeferredChunkWriteProcessor.ApplyResult.APPLIED;
            }
        };
    }

    private static ServerLevel liveLevel(NativeWorld world) {
        if (world == null || !(world.nativeHandle() instanceof ServerLevel level)
                || !level.getServer().isSameThread()) {
            return null;
        }
        return level;
    }

    private static BlockPos blockPos(NativeBlockPoint position) {
        return new BlockPos(position.x(), position.y(), position.z());
    }

    private static boolean isAir(ServerLevel level, BlockPos pos) {
        return level.isLoaded(pos) && level.getBlockState(pos).isAir();
    }

    private static boolean sameMaterial(TileData tile, BlockState live) {
        String material = normalizeId(tile.getMaterialKey());
        ResourceLocation actual = BuiltInRegistries.BLOCK.getKey(live.getBlock());
        return actual != null && actual.toString().equals(material);
    }

    private static String normalizeId(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String normalized = value.strip().toLowerCase(java.util.Locale.ROOT);
        return normalized.indexOf(':') < 0 ? "minecraft:" + normalized : normalized;
    }

    static CompoundTag compound(Map<?, ?> source) {
        CompoundTag result = new CompoundTag();
        if (source == null) {
            return result;
        }
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException("Tile NBT keys must be non-empty strings");
            }
            result.put(key, tag(entry.getValue()));
        }
        return result;
    }

    private static Tag tag(Object value) {
        if (value instanceof String string) return StringTag.valueOf(string);
        if (value instanceof Boolean bool) return ByteTag.valueOf(bool);
        if (value instanceof Byte number) return ByteTag.valueOf(number);
        if (value instanceof Short number) return ShortTag.valueOf(number);
        if (value instanceof Integer number) return IntTag.valueOf(number);
        if (value instanceof Long number) return LongTag.valueOf(number);
        if (value instanceof Float number) return FloatTag.valueOf(number);
        if (value instanceof Double number) return DoubleTag.valueOf(number);
        if (value instanceof Number number) {
            double decimal = number.doubleValue();
            long integral = number.longValue();
            return decimal == integral ? LongTag.valueOf(integral) : DoubleTag.valueOf(decimal);
        }
        if (value instanceof Map<?, ?> map) return compound(map);
        if (value instanceof Collection<?> collection) return list(collection);
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> values = new ArrayList<>(length);
            for (int index = 0; index < length; index++) values.add(Array.get(value, index));
            return list(values);
        }
        throw new IllegalArgumentException("Unsupported tile NBT value " + value);
    }

    private static ListTag list(Collection<?> values) {
        ListTag result = new ListTag();
        byte type = Tag.TAG_END;
        for (Object value : values) {
            Tag converted = tag(value);
            if (type == Tag.TAG_END) type = converted.getId();
            if (converted.getId() != type) {
                throw new IllegalArgumentException("Mixed tile NBT list types");
            }
            result.add(converted);
        }
        return result;
    }

    private static boolean hasNativeLootTable(BlockEntity entity) {
        CompoundTag saved = entity.saveWithoutMetadata();
        return saved.contains(LOOT_TABLE_KEY, Tag.TAG_STRING);
    }

    private static boolean openChest(ServerLevel level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof ChestBlock)) return false;
        if (ChestBlockEntity.getOpenCount(level, pos) > 0) return true;
        BlockPos other = ForgeDeferredWrites.partner(state, pos);
        return other != null && level.isLoaded(other) && ChestBlockEntity.getOpenCount(level, other) > 0;
    }

    private static boolean connectedHalfHasNativeLootTable(ServerLevel level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof ChestBlock) || !state.hasProperty(ChestBlock.TYPE)
                || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return false;
        }
        BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
        if (!level.isLoaded(other)) {
            return false;
        }
        BlockEntity otherEntity = level.getBlockEntity(other);
        return otherEntity != null && hasNativeLootTable(otherEntity);
    }

    private static boolean canonicalChest(ServerLevel level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof ChestBlock) || !state.hasProperty(ChestBlock.TYPE)
                || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return true;
        }
        BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
        return pos.getX() < other.getX() || pos.getX() == other.getX() && pos.getZ() <= other.getZ();
    }

    private static Container container(ServerLevel level, BlockPos pos, BlockState state, BlockEntity entity) {
        if (state.getBlock() instanceof ChestBlock chest) {
            return ChestBlock.getContainer(chest, state, level, pos, false);
        }
        return entity instanceof Container value ? value : null;
    }

    private static List<IrisLootTable> resolveSources(Engine engine, MantleChunk<Matter> chunk,
                                                       NativeBlockPoint local, NativeBlockState state) {
        try {
            int x = local.x();
            int y = local.y();
            int z = local.z();
            int relativeY = y - engine.getMinHeight();
            RNG rng = LootDraw.containerRng(
                    engine.getSeedManager().getLoot(), x, y, z);
            List<IrisLootTable> sources = new ArrayList<>();
            IrisLootTable own = null;
            boolean objectLootDefined = false;
            PlacedObject placed = engine.getObjectPlacement(x, relativeY, z, chunk);
            if (placed != null && placed.getPlacement() != null) {
                IrisObjectPlacement placement = placed.getPlacement();
                objectLootDefined = !placement.getLoot().isEmpty() || !placement.getVanillaLoot().isEmpty();
                own = pickPlacement(placement, engine.getData(), state, rng);
                if (own != null) {
                    sources.add(own);
                    if (placement.isOverrideGlobalLoot()) {
                        return new ArrayList<>(KeptLoot.of(sources, own, IrisLootTable::isRerollable, rng));
                    }
                }
            }
            LootResolver.resolveEnvironmentSources(sources, engine, rng, x, relativeY, z,
                    objectLootDefined, table -> table);
            return new ArrayList<>(KeptLoot.of(sources, own, IrisLootTable::isRerollable, rng));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    // IrisObjectPlacement.getTable expects Bukkit BlockData. Match ModdedLootApplier's
    // exact, material and global pools using the current Forge registry and native state.
    private record Candidate(String name, boolean vanilla, int weight) {}

    static IrisLootTable pickPlacement(IrisObjectPlacement placement, IrisData data, NativeBlockState state, RNG rng) {
        List<Candidate> exact = new ArrayList<>();
        List<Candidate> basic = new ArrayList<>();
        List<Candidate> global = new ArrayList<>();
        for (var option : placement.getLoot()) {
            bucket(option, false, data, state, exact, basic, global);
        }
        for (var option : placement.getVanillaLoot()) {
            bucket(option, true, data, state, exact, basic, global);
        }
        var pool = !exact.isEmpty() ? exact : !basic.isEmpty() ? basic : global;
        var selected = LootResolver.pickWeighted(pool, Candidate::weight, rng);
        if (selected == null) return null;
        // Reloading a table must not reroll the pool or consume an unresolved selection as empty.
        if (selected.vanilla()) return new IrisVanillaLootTable(selected.name());
        return Objects.requireNonNull(data.getLootLoader().load(selected.name()), selected.name());
    }

    private static void bucket(IObjectLoot option, boolean vanilla, IrisData data, NativeBlockState state,
                               List<Candidate> exact, List<Candidate> basic, List<Candidate> global) {
        if (option == null || option.getWeight() <= 0) return;
        var candidate = new Candidate(option.getName(), vanilla, option.getWeight());
        if (option.getFilter().isEmpty()) {
            global.add(candidate);
            return;
        }
        for (var filter : option.getFilter(data)) {
            if (option.isExact() ? state.matches(filter) : state.materialKey().equals(filter.materialKey())) {
                (option.isExact() ? exact : basic).add(candidate);
                return;
            }
        }
    }

    private static long mixSeed(long seed, ResourceLocation id) {
        long hash = 1125899906842597L;
        String value = id.toString();
        for (int index = 0; index < value.length(); index++) {
            hash = 31L * hash + value.charAt(index);
        }
        long mixed = seed ^ hash;
        mixed ^= mixed >>> 33;
        mixed *= 0xff51afd7ed558ccdL;
        mixed ^= mixed >>> 33;
        mixed *= 0xc4ceb9fe1a85ec53L;
        return mixed ^ (mixed >>> 33);
    }
}
