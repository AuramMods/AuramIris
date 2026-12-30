package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.bake.ChunkBakeCache;
import art.arcane.iris.generation.biome.IrisBiome;
import art.arcane.iris.generation.context.IrisContext;
import art.arcane.iris.generation.hydrology.raster.WaterRole;
import art.arcane.iris.generation.runtime.Engine;
import art.arcane.iris.generation.runtime.GenerationSessionException;
import art.arcane.iris.generation.runtime.IrisEngine;
import art.arcane.iris.generation.terrain.InferredType;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.volmlib.util.math.RNG;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.RandomSupport;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Function;

/** Full-pack visible biomes. The owning adapter must hold its lifecycle read lock throughout a query. */
public final class PackBiomePolicy {
    enum Host { PROTECTED, WATER, SHORE, LAND }

    // This is only installed on an Overworld source. Exclude foreign dimensions even in synthetic sources.
    static Host host(ResourceKey<Biome> key) {
        var id = key.location();
        return id.getNamespace().equals("minecraft") ? vanillaHost(id.getPath()) : Host.PROTECTED;
    }

    private static Host vanillaHost(String path) {
        return switch (path) {
            case "deep_dark", "dripstone_caves", "lush_caves", "the_void",
                    "the_end", "end_barrens", "end_highlands", "end_midlands", "small_end_islands",
                    "basalt_deltas", "crimson_forest", "nether_wastes", "soul_sand_valley", "warped_forest"
                    -> Host.PROTECTED;
            case "beach", "snowy_beach", "stony_shore" -> Host.SHORE;
            case "river", "frozen_river", "ocean", "deep_ocean", "cold_ocean", "deep_cold_ocean",
                    "frozen_ocean", "deep_frozen_ocean", "lukewarm_ocean", "deep_lukewarm_ocean",
                    "warm_ocean", "deep_warm_ocean" -> Host.WATER;
            default -> Host.LAND;
        };
    }

    private PackBiomePolicy() {}

    /** The resolver is scoped to the source's predeclared registered holders. Never look up a world biome here. */
    public static Holder<Biome> sample(IrisEngine engine, int quartX, int quartY, int quartZ,
                                       Holder<Biome> nativeWinner, Function<String, Holder<Biome>> resolve) {
        requireActive(engine);
        Objects.requireNonNull(resolve, "resolve");
        if (!nativeWinner.isBound()) throw new IllegalStateException("Unbound native biome holder");
        var nativeKey = nativeWinner.unwrapKey();
        Host host = nativeKey.map(PackBiomePolicy::host).orElse(Host.PROTECTED);
        if (host == Host.PROTECTED || refuge(engine.getWorld().getRawWorldSeed(), quartX, quartZ)) {
            return nativeWinner;
        }

        Choice choice = choice(engine, quartX, quartY, quartZ);
        if (!choice.matches(host)) return nativeWinner;
        String key = choice.key();
        if (key.equals(nativeKey.orElseThrow().location().toString())) return nativeWinner;
        Holder<Biome> selected = resolve.apply(key);
        if (selected == null || !selected.isBound()
                || selected.unwrapKey().filter(id -> id.location().toString().equals(key)).isEmpty()) {
            throw new IllegalStateException("Expected registered Iris biome " + key + " at quart "
                    + quartX + "," + quartY + "," + quartZ);
        }
        return selected;
    }

    // Smooth fields on rotated grids with knot spacings of 384, 164 and 68 blocks.
    // A column shares the same decision at every Y. No retained state or dependence on traversal order.
    static boolean refuge(long seed, int quartX, int quartZ) {
        long salt = RandomSupport.mixStafford13(seed ^ 0x6a09e667f3bcc909L);
        double x = quartX;
        double z = quartZ;
        double region = noise(salt, (4 * x + 3 * z) / 480, (4 * z - 3 * x) / 480);
        double hills = noise(salt ^ 0xbb67ae8584caa73bL, (12 * x - 5 * z) / 533, (12 * z + 5 * x) / 533);
        double edge = noise(salt ^ 0x3c6ef372fe94f82bL, (8 * x + 15 * z) / 289, (8 * z - 15 * x) / 289);
        return region + 0.5 * hills + 0.22 * edge > 0.34;
    }

    private static double noise(long seed, double x, double z) {
        int i = Mth.floor(x);
        int j = Mth.floor(z);
        return Mth.lerp2(smooth(x - i), smooth(z - j),
                knot(seed, i, j), knot(seed, i + 1, j), knot(seed, i, j + 1), knot(seed, i + 1, j + 1));
    }

    private static double smooth(double t) {
        return t * t * (3.0 - 2.0 * t);
    }

    private static double knot(long seed, int x, int z) {
        return (RandomSupport.mixStafford13(seed ^ ChunkPos.asLong(x, z)) >>> 11) * 0x1.0p-52 - 1.0;
    }

    // An opaque custom key carries the profile's inferred role, even if its vanilla color donor differs.
    // A wet inland channel can retain a LAND profile in IrisComplex.resolveHydrologySurfaceBiome.
    enum Target { LAND, SEA, SHORE, CAVE, HISTORICAL, KEEP_NATIVE }

    record Choice(String key, Target target) {
        boolean matches(Host host) {
            if (host == Host.PROTECTED) return false;
            return switch (target) {
                case LAND -> host == Host.LAND;
                case SEA -> host == Host.WATER || host == Host.LAND;
                case SHORE -> host == Host.SHORE || host == Host.LAND;
                case CAVE, HISTORICAL -> true;
                case KEEP_NATIVE -> false;
            };
        }
    }

    static Choice surface(String key, InferredType profile, WaterRole water) {
        boolean sea = profile == InferredType.SEA;
        boolean shore = profile == InferredType.SHORE;
        if (key.startsWith("minecraft:")) {
            Host literal = vanillaHost(key.substring("minecraft:".length()));
            if ((sea && literal != Host.WATER) || (shore && literal != Host.SHORE)) {
                return new Choice(key, Target.KEEP_NATIVE);
            }
            sea = literal == Host.WATER;
            shore = literal == Host.SHORE;
        }
        if (water.wet() && !sea) return new Choice(key, Target.KEEP_NATIVE);
        return new Choice(key, sea ? Target.SEA : shore ? Target.SHORE : Target.LAND);
    }

    /** Physical Iris answer before native reservations. Cold main-thread hydrology answers are provisional. */
    public static String authoredKey(IrisEngine engine, int quartX, int quartY, int quartZ) {
        return choice(engine, quartX, quartY, quartZ).key();
    }

    private static Choice choice(IrisEngine engine, int quartX, int quartY, int quartZ) {
        requireActive(engine);
        int x = quartX << 2;
        int y = quartY << 2;
        int z = quartZ << 2;
        try (var history = engine.openGenerationHistoryCoordinateScope(x, z);
             var lease = engine.acquireGenerationLease("auram_visible_biome");
             var context = IrisContext.open(engine, lease.sessionId(), null)) {
            ChunkBakeCache.enterSparse();
            try {
                return visibleChoice(engine, x, y, z);
            } finally {
                ChunkBakeCache.exitSparse();
            }
        } catch (GenerationSessionException | IOException failure) {
            throw new IllegalStateException("Could not sample Iris biome at quart "
                    + quartX + "," + quartY + "," + quartZ, failure);
        }
    }

    private static void requireActive(IrisEngine engine) {
        if (engine.isShuttingDown() || engine.hasFailed() || engine.getComplex() == null) {
            throw new IllegalStateException("Iris biome engine is unavailable");
        }
    }

    // ModdedBiomePolicy.resolveBiomeResolution and resolveVisibleBiome, using the owning IrisData's mapping.
    private static Choice visibleChoice(IrisEngine engine, int x, int y, int z) {
        var complex = engine.getComplex();
        if (complex.getTerrainTransform() != null || complex.getLand() != null) {
            // LandCells.biome and transformed height queries can request an entire finished chunk.
            throw new UnsupportedOperationException("Sparse Iris biomes do not support imported land or terrain transforms");
        }
        var historical = complex.historicalPhysicalBiomeKeyAt(x, y, z);
        if (historical.isPresent()) {
            if (historical.get().isBlank()) throw missing("historical key", x, y, z);
            return new Choice(historical.get(), Target.HISTORICAL);
        }

        int minimum = engine.getMinHeight();
        int localY = y - minimum;
        IrisDimension dimension = engine.getDimension();
        IrisData data = engine.getData();
        IrisBiome biome = engine.getSubterrainBiome(x, localY, z);
        boolean underground = biome != null;
        if (biome == null) {
            var stack = engine.getDimensionStackContext();
            var layer = stack == null ? null : stack.getLayerAt(x, localY, z);
            if (layer != null) {
                var owner = layer.terrainContext();
                dimension = owner.getDimension();
                data = owner.getData();
                biome = layer.biome();
                underground = owner.isSelfReferencing() && localY <= layer.surfaceY() - 8;
                if (underground) {
                    IrisBiome cave = engine.getCaveBiome(x, localY, z, null, biome, layer.surfaceY());
                    if (cave != null) biome = cave;
                }
            } else {
                underground = localY <= Math.max(-8 - minimum, 40)
                        && localY <= Engine.hostHeight(engine, x, z, true) - 8;
                if (underground) biome = engine.getCaveBiome(x, localY, z);
                // A cave with no profile uses the surface profile's ground derivative.
                if (biome == null) biome = engine.getHostSurfaceBiome(x, z);
            }
        }
        if (biome == null) throw missing("profile", x, y, z);
        RNG random = new RNG(resolutionSeed(engine.getWorld().getRawWorldSeed(), x, y, z));
        String key;
        if (biome.isCustom()) {
            var custom = biome.getCustomBiome(random, engine, x, y, z);
            if (custom == null) throw missing("custom derivative for " + biome.getLoadKey(), x, y, z);
            key = data.customBiomeResourceKey(dimension, custom);
        } else {
            key = underground ? biome.getGroundBiomeKey(random, engine, x, y, z)
                    : biome.getSkyBiomeKey(random, engine, x, y, z);
        }
        if (key == null || key.isBlank()) throw missing("physical key", x, y, z);
        if (underground) return new Choice(key, Target.CAVE);
        WaterRole water = dimension == engine.getDimension() && complex.getHydrologyRuntime().enabled()
                ? complex.getWaterRoleStream().get(x, z) : WaterRole.NONE;
        return surface(key, biome.getInferredType(), water);
    }

    static long resolutionSeed(long worldSeed, int x, int y, int z) {
        return worldSeed ^ ((long) x * 341873128712L) ^ ((long) y * 132897987541L) ^ ((long) z * 42317861L);
    }

    private static IllegalStateException missing(String what, int x, int y, int z) {
        return new IllegalStateException("Missing Iris " + what + " at block " + x + "," + y + "," + z);
    }
}
