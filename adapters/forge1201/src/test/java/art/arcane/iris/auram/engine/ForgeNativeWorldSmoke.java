package art.arcane.iris.auram.engine;

import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Exercises the same NativeWorld methods as gameplay, with real 1.20.1 chunks behind a finite lookup. */
public final class ForgeNativeWorldSmoke {
    private static final LevelHeightAccessor BOUNDS = LevelHeightAccessor.create(-64, 1088);
    private static final long SEED = -104729L;

    private ForgeNativeWorldSmoke() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var access = AuramEngineSmoke.vanillaRegistries();
        var registry = new ForgeTerrainRegistries(access);
        var live = new Fixture(access.registryOrThrow(Registries.BIOME));
        var manager = new BiomeManager((x, y, z) -> {
            throw new AssertionError("Consulted a generating noise source");
        }, BiomeManager.obfuscateSeed(SEED));
        NativeWorld world = new ForgeNativeWorld(live, "auram:test_world", SEED, BOUNDS, access, manager);
        metadata(world);
        check(world.nativeHandle() == live, "Wrong native owner");
        live.time = -1;
        check(world.getTime() == 23999 && !world.isStorming() && !world.isThundering(), "Initial climate");
        live.time = 48037;
        live.rain = true;
        check(world.getTime() == 37 && world.isStorming() && !world.isThundering(), "Stale day or rain");
        live.thunder = true;
        check(world.isThundering(), "Stale thunder");

        var stairs = registry.block("oak_stairs[facing=east,half=top,waterlogged=true]");
        var stone = registry.block("stone");
        int quiet = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        check(!world.isChunkLoaded(-2, -1), "Absent chunk reported loaded");
        unavailable(() -> world.getBlock(-17, -64, -5));
        unavailable(() -> world.getBiome(-17, -64, -5));
        unavailable(() -> world.setBlock(-17, -64, -5, stairs, quiet));
        check(live.writes == 0 && live.chunks.isEmpty(), "Absent lookup mutated the level");
        var chunk = live.add(-2, -1);
        check(world.isChunkLoaded(-2, -1) && !world.isChunkLoaded(-1, -1), "Signed chunk address");
        check(world.getBlock(-17, -64, -5).isAir(), "Loaded air was unavailable");
        world.setBlock(-17, -64, -5, stairs, quiet);
        check(live.writes == 1 && live.flags == quiet, "Write flags changed");
        check(chunk.getBlockState(new BlockPos(-17, -64, -5)) == stairs.nativeHandle(), "Wrong target block");
        check(world.getBlock(-17, -64, -5).nativeHandle() == stairs.nativeHandle(), "Lost stair properties");
        world.setBlock(-17, -64, -5, stairs, quiet);
        check(live.writes == 1, "Repeated same-state write");
        world.setBlock(-32, 1023, -16, stone, quiet);
        check(world.getBlock(-32, 1023, -16).nativeHandle() == stone.nativeHandle(), "High signed corner");
        outside(() -> world.getBlock(-17, -65, -5));
        outside(() -> world.setBlock(-17, 1024, -5, stone, quiet));
        outside(() -> world.getBiome(-17, 1024, -5));
        live.add(-1875000, 1874999);
        world.setBlock(-30000000, 0, 29999999, stone, quiet);
        check(world.getBlock(-30000000, 0, 29999999).equals(stone), "Horizontal world limits");
        outside(() -> world.getBlock(-30000001, 0, 0));
        outside(() -> world.getBlock(0, 0, 30000000));
        check(!world.isChunkLoaded(Integer.MAX_VALUE, Integer.MIN_VALUE), "Chunk overflow");
        outside(() -> world.setBlock(-17, 0, -5, null, quiet));

        // Shape updates, notifications and comparator reads can cross an unloaded seam.
        unavailable(() -> world.setBlock(-17, -64, -5, stone, Block.UPDATE_CLIENTS));
        unavailable(() -> world.setBlock(-17, -64, -5, stone, Block.UPDATE_ALL));
        unavailable(() -> world.setBlock(-18, 1, -5, registry.block("chest"), Block.UPDATE_ALL));
        check(live.writes == 3 && world.getBlock(-17, -64, -5).equals(stairs), "Partial edge write");
        live.add(-1, -1);
        world.setBlock(-17, -64, -5, stone, Block.UPDATE_ALL);
        check(live.writes == 4 && live.flags == Block.UPDATE_ALL, "Loaded neighbor rejected");
        live.reject = true;
        unavailable(() -> world.setBlock(-17, -64, -5, stairs, quiet));
        live.reject = false;
        check(world.getBlock(-17, -64, -5).equals(stone), "Rejected native write changed state");

        zoom(world, manager, live);
        int before = live.lookups;
        var worker = new FutureTask<Void>(() -> {
            metadata(world);
            check(world.nativeHandle() == null && !world.isChunkLoaded(-2, -1), "Worker gained live access");
            unavailable(() -> world.getBlock(-17, -64, -5));
            unavailable(() -> world.getBiome(-17, 0, -5));
            unavailable(() -> world.setBlock(-17, -64, -5, stairs, quiet));
            unavailable(world::getTime);
            unavailable(world::isStorming);
            unavailable(world::isThundering);
            return null;
        });
        var thread = new Thread(worker, "iris-worldview-worker");
        thread.setDaemon(true);
        thread.start();
        worker.get(5, TimeUnit.SECONDS);
        check(live.lookups == before, "Worker touched a chunk");
        live.chunks.remove(new ChunkPos(-2, -1));
        unavailable(() -> world.getBlock(-17, -64, -5));
        live.add(-2, -1);
        check(world.getBlock(-17, -64, -5).isAir(), "Held a stale chunk after reload");
        live.current = false;
        check(world.nativeHandle() == null && !world.isChunkLoaded(-2, -1), "Retired level exposed");
        unavailable(() -> world.getBlock(-17, -64, -5));
        unavailable(() -> world.setBlock(-17, -64, -5, stone, quiet));
        unavailable(world::getTime);
        System.out.println("PASS ForgeNativeWorld signed blocks, native writes, biome zoom, worker and retirement");
    }

    private static void metadata(NativeWorld world) {
        check("auram:test_world".equals(world.name()) && world.seed() == SEED
                && world.minHeight() == -64 && world.maxHeight() == 1024, "Wrong world snapshot");
    }

    private static void zoom(NativeWorld world, BiomeManager manager, Fixture live) {
        BlockPos[] sample = new BlockPos[1];
        var vanilla = manager.withDifferentSource((x, y, z) -> {
            sample[0] = new BlockPos(x, y, z);
            return live.biomes.getHolderOrThrow(Biomes.FOREST);
        });
        boolean crossed = false;
        for (int y : new int[]{-64, -1, 70, 1023}) {
            for (int x = -18; x <= -14; x++) {
                vanilla.getBiome(new BlockPos(x, y, -1));
                var quart = sample[0];
                var selected = new ChunkPos(QuartPos.toSection(quart.getX()), QuartPos.toSection(quart.getZ()));
                var query = new ChunkPos(x >> 4, -1);
                if (!selected.equals(query)) {
                    crossed = true;
                    var removed = live.chunks.remove(selected);
                    int blockX = x;
                    unavailable(() -> world.getBiome(blockX, y, -1));
                    if (removed != null) live.chunks.put(selected, removed);
                    else live.add(selected.x, selected.z);
                }
                live.sample = null;
                var actual = world.getBiome(x, y, -1);
                check(quart.equals(live.sample) && selected.equals(live.selected), "Wrong zoomed quart or chunk");
                var expected = y < -8 ? Biomes.DEEP_DARK : Biomes.FOREST;
                check(actual.key().equals(expected.location().toString())
                        && actual.nativeHandle() == live.biomes.getHolderOrThrow(expected).value(), "Wrong physical biome");
            }
        }
        check(crossed, "Did not sample a neighbor");
    }

    private static final class Fixture implements ForgeNativeWorld.Access {
        final Thread owner = Thread.currentThread();
        final Registry<Biome> biomes;
        final Map<ChunkPos, ProtoChunk> chunks = new HashMap<>();
        BlockPos sample;
        ChunkPos selected;
        boolean current = true;
        boolean rain, thunder, reject;
        long time;
        int lookups, writes, flags;

        Fixture(Registry<Biome> biomes) { this.biomes = biomes; }

        ProtoChunk add(int cx, int cz) {
            var pos = new ChunkPos(cx, cz);
            var chunk = new ProtoChunk(pos, UpgradeData.EMPTY, BOUNDS, biomes, null) {
                @Override public Holder<Biome> getNoiseBiome(int x, int y, int z) {
                    sample = new BlockPos(x, y, z);
                    selected = getPos();
                    return super.getNoiseBiome(x, y, z);
                }
            };
            chunk.fillBiomesFromNoise((x, y, z, sampler) ->
                    biomes.getHolderOrThrow(y < -2 ? Biomes.DEEP_DARK : Biomes.FOREST), null);
            chunk.setStatus(ChunkStatus.BIOMES);
            chunks.put(pos, chunk);
            return chunk;
        }

        @Override public Object handle() { return this; }
        @Override public boolean current() {
            check(Thread.currentThread() == owner, "Consulted level from worker");
            return current;
        }
        @Override public ProtoChunk loaded(int cx, int cz) {
            check(Thread.currentThread() == owner, "Chunk lookup from worker");
            lookups++;
            return chunks.get(new ChunkPos(cx, cz));
        }
        @Override public boolean write(BlockPos pos, BlockState state, int flags) {
            check(Thread.currentThread() == owner, "Write from worker");
            if (reject) return false;
            writes++;
            this.flags = flags;
            chunks.get(new ChunkPos(pos)).setBlockState(pos, state, false);
            return true;
        }
        @Override public long dayTime() { return time; }
        @Override public boolean raining() { return rain; }
        @Override public boolean thundering() { return thunder; }
    }

    private static void unavailable(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Unavailable live operation succeeded");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("auram:test_world"), "Unexpected failure " + expected);
        }
    }

    private static void outside(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Invalid input accepted");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage() != null, "Missing invalid input diagnostic");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
