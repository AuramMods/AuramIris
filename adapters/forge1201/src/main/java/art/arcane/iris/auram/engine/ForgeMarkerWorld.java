package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.engine.DeferredChunkWriteProcessor.ChunkKey;
import art.arcane.iris.configuration.IrisSettings;
import art.arcane.iris.generation.decoration.IrisSurface;
import art.arcane.iris.generation.runtime.BiomeEnvironment;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.EngineMaintenance;
import art.arcane.iris.generation.runtime.MarkerSpot;
import art.arcane.iris.pack.value.IrisPosition;
import art.arcane.iris.world.WorldMaintenance;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.mantle.runtime.Mantle;
import art.arcane.volmlib.util.math.RNG;
import art.arcane.volmlib.util.matter.Matter;
import com.google.common.collect.Iterators;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Owner-thread live queries. Even a block's collision shape sees only resident neighbors. */
final class ForgeMarkerWorld implements RepeatMarkerPass.World, BlockGetter {
    private final ServerLevel level;
    private final ForgeNativeWorld world;
    private final Engine engine;
    private final ForgeWorldManager manager;
    private final Mantle<Matter> mantle;
    private final MarkerBreaks breaks;
    private final BooleanSupplier attached;
    private final long session;
    private final LinkedHashMap<ChunkKey, Long> recent = new LinkedHashMap<>();
    private long tick;
    private List<ChunkPos> offsets = List.of();
    private int distance;
    private int player;
    private int offset;
    private Method visibleHolders;

    ForgeMarkerWorld(ServerLevel level, ForgeNativeWorld world, Engine engine, ForgeWorldManager manager,
                     MarkerBreaks breaks, BooleanSupplier attached) {
        this.level = level;
        this.world = world;
        this.engine = engine;
        this.manager = manager;
        this.mantle = engine.getMantle().getMantle();
        this.breaks = breaks;
        this.attached = attached;
        this.session = engine.getGenerationSessionId();
    }

    @Override public boolean enabled() {
        return attached.getAsBoolean() && engine.getGenerationSessionId() == session
                && engine.getWorldManager() == manager && engine.getWorld().platformWorld() == world
                && !engine.isStudio() && !engine.isPreview() && engine.getMantle().getMantle() == mantle
                && !mantle.isClosed() && IrisSettings.get().getWorld().isMarkerEntitySpawningSystem()
                && level.getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING)
                && !EngineMaintenance.pregeneratorTargets(engine) && !engine.getPlatformHooks().isPregeneratorActive(engine)
                && !WorldMaintenance.isWorldMaintenanceActive(engine.getWorld().identity());
    }

    // The shared player/forced cursor gives the immediate 3x3 priority. Also work outwards
    // through the send distance so a player can see a populated site before walking into it.
    void tick(InitialMarkerPass pass, ChunkKey nearby) {
        if (!enabled()) return;
        tick++;
        offer(pass, nearby);
        var players = level.players();
        if (!players.isEmpty() && pass.acceptsDistant()) {
            int radius = Math.min(32, level.getServer().getPlayerList().getViewDistance());
            if (distance != radius) {
                distance = radius;
                offsets = ChunkPos.rangeClosed(new ChunkPos(0, 0), radius)
                        .filter(p -> Math.abs(p.x) > 1 || Math.abs(p.z) > 1)
                        .sorted(Comparator.comparingInt(p -> p.x * p.x + p.z * p.z)).toList();
                offset = 0;
            }
            for (int probes = 0; probes < 2 && !offsets.isEmpty(); probes++) {
                if (player >= players.size()) {
                    player = 0;
                    offset = (offset + 1) % offsets.size();
                }
                var next = players.get(player++);
                if (next.isRemoved() || next.level() != level) continue;
                var center = next.chunkPosition();
                var delta = offsets.get(offset);
                int x = center.x + delta.x;
                int z = center.z + delta.z;
                offer(pass, new ChunkKey(x, z));
            }
        }
        pass.tick();
    }

    // Hints can arrive every tick even for a stationary player or a single forced chunk.
    // Suppress fresh submissions for one second. The queue keeps advancing any unfinished scan.
    private void offer(InitialMarkerPass pass, ChunkKey key) {
        if (key == null || tick - recent.getOrDefault(key, -20L) < 20 || !loaded(key.x(), key.z())) return;
        recent.put(key, tick);
        if (recent.size() > 64) recent.remove(recent.keySet().iterator().next());
        pass.offer(key);
    }

    @Override public boolean loaded(int x, int z) {
        return world.isChunkLoaded(x, z);
    }

    @Override public void prefetch(ChunkKey key) {
        manager.prefetch(mantle, key.x(), key.z());
    }

    @Override public void warm(ChunkKey key) {
        manager.warm(mantle, key.x(), key.z());
    }

    @Override public BiomeEnvironment environment(int x, int relativeY, int z) {
        return engine.getBiomeEnvironment(x, relativeY, z);
    }

    @Override public boolean pendingBreak(BlockPos marker) {
        return breaks.pending(marker);
    }

    @Override public boolean matches(BlockPos marker, NativeBlockState carrier) {
        return carrier.materialKey().equals(world.getBlock(marker.getX(), marker.getY(), marker.getZ()).materialKey());
    }

    @Override public MarkerSpot.Room at(IrisPosition at) {
        BlockPos pos = new BlockPos(at.getX(), at.getY(), at.getZ());
        BlockState state = getBlockState(pos);
        if (state.getBlock() instanceof LiquidBlock) return MarkerSpot.Room.FLUID;
        return solid(state) && !state.getCollisionShape(this, pos).isEmpty()
                ? MarkerSpot.Room.BLOCKED : MarkerSpot.Room.DRY;
    }

    @SuppressWarnings("deprecation")
    private static boolean solid(BlockState state) {
        return state.getBlock().defaultBlockState().blocksMotion();
    }

    @Override public boolean fluid(BlockPos spawn, IrisEntity entity) {
        if (entity.isSpecialType()) return matchesFluid(getBlockState(spawn), entity.getSurface());
        String key = entity.getType();
        var id = key == null ? null : ResourceLocation.tryParse(key.strip().toLowerCase(Locale.ROOT));
        var type = id == null ? null : BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
        if (type == null) return false;
        return fluidArea(this::getBlockState, spawn, entity.getSurface(), type.getWidth(), type.getHeight());
    }

    // Fluid mobs are centered vertically as well as horizontally. The upper face is exclusive.
    static boolean fluidArea(Function<BlockPos, BlockState> blocks, BlockPos spawn, IrisSurface surface, float width, float height) {
        double x = spawn.getX() + 0.5;
        double z = spawn.getZ() + 0.5;
        double half = width / 2D;
        int lastX = (int) Math.floor(Math.nextDown(x + half));
        int lastY = (int) Math.floor(Math.nextDown(spawn.getY() + 0.5 + height));
        int lastZ = (int) Math.floor(Math.nextDown(z + half));
        for (int bx = (int) Math.floor(x - half); bx <= lastX; bx++) {
            for (int by = spawn.getY(); by <= lastY; by++) {
                for (int bz = (int) Math.floor(z - half); bz <= lastZ; bz++) {
                    if (!matchesFluid(blocks.apply(new BlockPos(bx, by, bz)), surface)) return false;
                }
            }
        }
        return true;
    }

    private static boolean matchesFluid(BlockState state, IrisSurface surface) {
        if (solid(state)) return false;
        if (surface == IrisSurface.LAVA) return state.is(Blocks.LAVA);
        return state.is(Blocks.WATER) || state.getOptionalValue(BlockStateProperties.WATERLOGGED).orElse(false)
                || state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS)
                || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT);
    }

    @Override public void spawn(BlockPos marked, BlockPos spawn, IrisEntity entity, RNG rng, int ordinal) {
        // Finalization can call other mods before this predicate, including unloading the destination.
        // A veto or failed join is terminal. The initial receipt predates every native callback.
        ForgeMarkerMobs.spawn(level, spawn, entity, rng, mob ->
                !pendingBreak(marked) && safe(spawn.getX() >> 4, spawn.getZ() >> 4)
                && ForgeMarkerLoot.bind(level, engine, mob, entity.getLoadKey(), marked, spawn, ordinal));
    }

    @Override public boolean hasPlayers() { return !level.players().isEmpty(); }

    @Override public RepeatMarkerPass.Population population() {
        var state = level.getChunkSource().getLastSpawnState();
        if (state == null) return null;
        int mobs = state.getMobCategoryCounts().values().intStream().sum();
        return new RepeatMarkerPass.Population(mobs, state.getSpawnableChunkCount());
    }

    // ChunkMap.getChunks is protected. Forge maps its SRG name in development too.
    // Each promotion publishes a clone, so a bounded cursor can finish the old snapshot.
    @Override @SuppressWarnings("unchecked")
    public Iterator<ChunkPos> visibleChunks() {
        if (visibleHolders == null) visibleHolders = ObfuscationReflectionHelper.findMethod(ChunkMap.class, "m_140416_");
        try {
            var holders = (Iterable<ChunkHolder>) visibleHolders.invoke(level.getChunkSource().chunkMap);
            return Iterators.transform(holders.iterator(), holder -> {
                // 1.20.1 uses this nonblocking result for player delivery. A null still costs a probe.
                var ready = holder.getTickingChunk();
                return ready == null ? null : ready.getPos();
            });
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot sample Forge's visible chunks", failure);
        }
    }

    @Override public int living(ChunkKey key, String category, int limit) {
        int x = key.x() << 4;
        int z = key.z() << 4;
        var bounds = new AABB(x, getMinBuildHeight(), z, x + 16, level.getMaxBuildHeight(), z + 16);
        // The local cap includes persistent mobs. A hit box across the seam is insufficient.
        var hits = new ArrayList<LivingEntity>();
        level.getEntities(EntityTypeTest.forClass(LivingEntity.class), bounds,
                living -> !(living instanceof Player) && (living.blockPosition().getX() >> 4) == key.x()
                        && (living.blockPosition().getZ() >> 4) == key.z()
                        && category.equals(living.getType().getCategory().getName()), hits, limit);
        return hits.size();
    }

    @Override public int light(BlockPos feet) { return level.getMaxLocalRawBrightness(feet); }

    @Override public boolean trySpawnRepeat(BlockPos marked, BlockPos feet, IrisEntity entity, RNG rng, int ordinal) {
        // These repeat pools have no Iris death tables. Never reuse an initial loot claim.
        return ForgeMarkerMobs.spawn(level, feet, entity, rng, mob -> !pendingBreak(marked)
                && hasPlayers() && safe(feet.getX() >> 4, feet.getZ() >> 4));
    }

    private LevelChunk chunk(BlockPos pos) {
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        var chunk = loaded(x, z) ? level.getChunkSource().getChunkNow(x, z) : null;
        if (chunk == null) throw new IllegalStateException("Unavailable marker block at " + pos);
        return chunk;
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        return chunk(pos).getBlockState(pos);
    }

    @Override public BlockEntity getBlockEntity(BlockPos pos) {
        return chunk(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
    }

    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public int getHeight() { return level.getHeight(); }
    @Override public int getMinBuildHeight() { return level.getMinBuildHeight(); }
}
