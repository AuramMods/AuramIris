package art.arcane.iris.generation.procedural.part;

import art.arcane.iris.generation.procedural.ProceduralInputs;
import art.arcane.iris.generation.terrain.IrisMaterialPalette;
import art.arcane.volmlib.util.collection.KList;
import art.arcane.volmlib.util.noise.CNG;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.util.math.RNG;
import com.google.gson.Gson;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/** Offline probe only. Uses the AuramTerrain tools/redwoods/GrowRedwoods.java role-grid technique.
 * Inputs are one expanded Iris definition per line. Outputs painted names and grid coordinates before platform finishing. */
public final class GrowObjects {
    private static NativeBlockState role(String name) {
        boolean leaf = name.equals("oak_leaves");
        boolean wood = name.equals("oak_wood");
        return (NativeBlockState) Proxy.newProxyInstance(GrowObjects.class.getClassLoader(),
                new Class<?>[]{NativeBlockState.class}, (self, method, args) -> switch (method.getName()) {
                    case "key", "materialKey" -> "minecraft:" + name;
                    case "namespace" -> "minecraft";
                    case "isLeaves", "isFoliage" -> leaf;
                    case "isLog" -> wood;
                    case "isSolid", "isOccluding" -> !leaf;
                    case "isTreeBlock" -> leaf || wood;
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> false;
                });
    }

    // MaterialPainter subset for 4024. No block registry, rules use only height and UP.
    // Sample the same weighted block names as IrisMaterialPalette.get on an unseeded style.
    private record Palette(KList<String> choices, IrisMaterialPalette source, long seed,
                           Map<Integer, CNG> generators) {
        static Palette of(IrisMaterialPalette source, long seed) {
            KList<String> names = new KList<>();
            for (var block : source.getPalette()) {
                for (int i = 0; i < block.getWeight(); i++) names.add(block.getBlock());
            }
            if (source.getStyle().isSeeded()) throw new IllegalArgumentException("World seed required");
            return new Palette(names, source, seed - 23_498_896L + names.size(), new HashMap<>());
        }

        // BlockChoice.at gives each stratum a distinct seed and samples at its band index.
        String at(int x, int y, int z, int bands) {
            int band = bands > 0 ? Math.floorDiv(y, bands) : 0;
            if (bands > 0) y = band;
            double zoom = source.getZoom();
            CNG noise = generators.computeIfAbsent(band, b -> source.createLayerGenerator(seed + b * 31L, null));
            return noise.fit(choices, x / zoom, y / zoom, z / zoom);
        }
    }

    private static final class Paint {
        final Map<String, ProceduralMaterial> roles = new HashMap<>();
        final Map<String, Palette> palettes = new HashMap<>();
        final int low, span;
        final long seed;

        Paint(VariantRecipe recipe, PartCanvas grid, long seed) {
            this.seed = seed;
            for (var m : recipe.materials()) {
                roles.put(m.role(), m);
                if (m.choice().palette() != null) {
                    palettes.put(m.role(), Palette.of(m.choice().palette(), recipe.definition().seed()));
                }
            }
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
            for (long p : grid.cells().keySet()) {
                min = Math.min(min, PartCanvas.y(p));
                max = Math.max(max, PartCanvas.y(p));
            }
            low = min;
            span = Math.max(1, max - min);
        }

        String at(PartCanvas grid, long p) {
            int x = PartCanvas.x(p), y = PartCanvas.y(p), z = PartCanvas.z(p);
            var m = roles.get(grid.roleName(grid.get(p).role()));
            double h = (y - low) / (double) span;
            for (int i = 0; i < m.rules().size(); i++) {
                var r = m.rules().get(i);
                if (r.along() != null || r.face() != null && r.face() != RuleFace.UP || r.choice().palette() != null)
                    throw new IllegalArgumentException("Unsupported rule");
                if (r.height() != null && !r.height().contains(h)) continue;
                if (r.face() == RuleFace.UP && grid.has(x, y + 1, z)) continue;
                if (PartNoise.passes(r.pattern(), r.chance().at(h), r.scale(), x, y, z, seed + 4111L + i * 7907L))
                    return r.choice().block();
            }
            var palette = palettes.get(m.role());
            return palette == null ? m.choice().block() : palette.at(x, y, z, m.choice().bands());
        }
    }

    public static void main(String[] args) throws Exception {
        // Use the painted material, including rule replacements, to distinguish firm cells from leaves.
        var wood = role("oak_wood");
        var leaves = role("oak_leaves");
        var stone = role("stone");
        var gson = new Gson();
        var input = new BufferedReader(new InputStreamReader(System.in));
        for (String line; (line = input.readLine()) != null;) {
            var source = gson.fromJson(line, ProceduralObject.class);
            var filler = new ParamFiller(source);
            var outline = PartOutline.of(source);
            for (int i = 0; i < source.variants(); ++i) {
                var recipe = VariantRecipe.draw(source, outline, ProceduralInputs.NONE,
                        new VariantRolls(source.seed(), i, source.variants()), filler::filled);
                var grid = new PartCanvas();
                long seed = new RNG(source.seed() + 7919L * i).nextLong();
                new PartGrower(grid, recipe, null).growRoots(seed);
                var paint = new Paint(recipe, grid, seed);
                var painted = new Long2ObjectOpenHashMap<NativeBlockState>();
                for (long p : grid.cells().keySet()) {
                    String name = paint.at(grid, p);
                    painted.put(p, name.endsWith("_leaves") ? leaves : name.endsWith("_wood") ? wood : stone);
                }
                int joins = EdgeJoiner.join(grid, painted).size();
                System.out.println(source.seed()+" "+i+" "+seed+" "+joins+" "+recipe.params().getOrDefault("leaf", 0.0));
                for (long p : grid.cells().keySet()) {
                    var cell = grid.get(p);
                    System.out.println(PartCanvas.x(p)+" "+PartCanvas.y(p)+" "+PartCanvas.z(p)+" "
                            +grid.roleName(cell.role())+" "+cell.axis().name()+" "+paint.at(grid, p));
                }
                System.out.println();
            }
        }
    }
}
