package art.arcane.iris.auram.engine;

import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * One gameplay level. Capture on its server thread. Only the immutable dimension, seed and bounds
 * are available to generation workers. Unavailable live data must never look like air or plains.
 */
public final class ForgeNativeWorld implements NativeWorld {
    private final Thread owner;
    private final Access access;
    private final String name;
    private final long seed;
    private final int minY;
    private final int maxY;
    private final ForgeTerrainRegistries registries;
    private final BiomeManager biomes;
    private final Map<BlockState, NativeBlockState> states = new IdentityHashMap<>();

    public ForgeNativeWorld(ServerLevel level) {
        this(new Live(level), level.dimension().location().toString(), level.getSeed(), level,
                level.registryAccess(), level.getBiomeManager());
    }

    ForgeNativeWorld(Access access, String name, long seed, LevelHeightAccessor bounds,
                     RegistryAccess registries, BiomeManager manager) {
        this.owner = Thread.currentThread();
        this.access = access;
        this.name = name;
        this.seed = seed;
        this.minY = bounds.getMinBuildHeight();
        this.maxY = bounds.getMaxBuildHeight();
        this.registries = new ForgeTerrainRegistries(registries);
        this.biomes = manager.withDifferentSource((qx, qy, qz) ->
                requireChunk(QuartPos.toSection(qx), QuartPos.toSection(qz)).getNoiseBiome(qx, qy, qz));
    }

    @Override public String name() { return name; }
    @Override public long seed() { return seed; }
    @Override public int minHeight() { return minY; }
    @Override public int maxHeight() { return maxY; }
    @Override public Object nativeHandle() { return available() ? access.handle() : null; }

    @Override
    public boolean isChunkLoaded(int chunkX, int chunkZ) {
        return available() && inRange(chunkX) && inRange(chunkZ) && access.loaded(chunkX, chunkZ) != null;
    }

    @Override
    public NativeBlockState getBlock(int x, int y, int z) {
        BlockPos pos = position(x, y, z);
        BlockState state = requireChunk(x >> 4, z >> 4).getBlockState(pos);
        return states.computeIfAbsent(state, value -> registries.block(BlockStateParser.serialize(value)));
    }

    @Override
    public NativeBiome getBiome(int x, int y, int z) {
        BlockPos pos = position(x, y, z);
        requireChunk(x >> 4, z >> 4);
        // The winning quart can be in a neighboring chunk. Never use Level's generating fallback.
        var holder = biomes.getBiome(pos);
        var key = holder.unwrapKey().orElseThrow(() -> new IllegalStateException("Unregistered biome at " + pos));
        var biome = registries.biome(key.location().toString());
        if (biome == null || biome.nativeHandle() != holder.value()) {
            throw new IllegalStateException("Biome outside " + name + " registry at " + pos + ": " + key.location());
        }
        return biome;
    }

    @Override
    public void setBlock(int x, int y, int z, NativeBlockState block, int flags) {
        BlockPos pos = position(x, y, z);
        ChunkAccess chunk = requireChunk(x >> 4, z >> 4);
        if (block == null || !(block.nativeHandle() instanceof BlockState state)) {
            throw new IllegalArgumentException("Expected a native Minecraft block state at " + pos);
        }
        if (chunk.getBlockState(pos) == state) return;

        // Level.markAndNotifyBlock can read across a seam even without UPDATE_NEIGHBORS.
        boolean notify = (flags & Block.UPDATE_NEIGHBORS) != 0;
        if (notify || (flags & Block.UPDATE_KNOWN_SHAPE) == 0) {
            int reach = notify && state.hasAnalogOutputSignal() ? 2 : 1;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                int cx = (x + side.getStepX() * reach) >> 4;
                int cz = (z + side.getStepZ() * reach) >> 4;
                if (cx != (x >> 4) || cz != (z >> 4)) requireChunk(cx, cz);
            }
        }
        if (!access.write(pos, state, flags)) {
            throw new IllegalStateException("Block write rejected in " + name + " at " + pos);
        }
    }

    @Override public long getTime() { requireLive(); return Math.floorMod(access.dayTime(), 24000L); }
    @Override public boolean isStorming() { requireLive(); return access.raining(); }
    @Override public boolean isThundering() { requireLive(); return access.thundering(); }

    private boolean available() {
        return Thread.currentThread() == owner && access.current();
    }

    private void requireLive() {
        if (!available()) throw new IllegalStateException("Live " + name + " requires its active server thread");
    }

    private BlockPos position(int x, int y, int z) {
        requireLive();
        if (y < minY || y >= maxY || !inRange(x >> 4) || !inRange(z >> 4)) {
            throw new IllegalArgumentException("Outside " + name + " bounds: " + x + "," + y + "," + z);
        }
        return new BlockPos(x, y, z);
    }

    private static boolean inRange(int chunk) {
        return chunk >= (-Level.MAX_LEVEL_SIZE >> 4) && chunk <= ((Level.MAX_LEVEL_SIZE - 1) >> 4);
    }

    private ChunkAccess requireChunk(int cx, int cz) {
        var chunk = inRange(cx) && inRange(cz) ? access.loaded(cx, cz) : null;
        if (chunk == null) throw new IllegalStateException("Unavailable " + name + " chunk " + cx + "," + cz);
        return chunk;
    }

    interface Access {
        Object handle();
        boolean current();
        ChunkAccess loaded(int cx, int cz);
        boolean write(BlockPos pos, BlockState state, int flags);
        long dayTime();
        boolean raining();
        boolean thundering();
    }

    private record Live(ServerLevel handle) implements Access {
        Live {
            if (!handle.getServer().isSameThread()) {
                throw new IllegalStateException("Capture ForgeNativeWorld on the server thread");
            }
        }

        @Override
        public boolean current() {
            var server = handle.getServer();
            return server.isRunning() && server.getLevel(handle.dimension()) == handle;
        }

        @Override
        public LevelChunk loaded(int cx, int cz) {
            var source = handle.getChunkSource();
            var chunk = source.getChunkNow(cx, cz);
            // Forge exposes currentlyLoading during ChunkEvent.Load. The nonblocking lighting
            // lookup returns this same LevelChunk only once its FULL future has completed.
            return chunk != null && chunk.getLevel() == handle && chunk.getFullStatus().isOrAfter(FullChunkStatus.FULL)
                    && source.getChunkForLighting(cx, cz) == chunk ? chunk : null;
        }

        @Override public boolean write(BlockPos pos, BlockState state, int flags) { return handle.setBlock(pos, state, flags); }
        @Override public long dayTime() { return handle.getDayTime(); }
        @Override public boolean raining() { return handle.isRaining(); }
        @Override public boolean thundering() { return handle.isThundering(); }
    }
}
