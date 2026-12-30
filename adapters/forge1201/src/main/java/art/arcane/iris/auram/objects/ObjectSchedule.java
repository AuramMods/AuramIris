package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.objects.ObjectAtlas.Family;
import art.arcane.iris.auram.objects.ObjectAtlas.Shape;
import art.arcane.iris.generation.procedural.part.PartNoise;
import net.minecraft.world.level.ChunkPos;

/** Independent 4024 recipe rolls. More draws for sparse, small patches, capped at one success. */
enum ObjectSchedule {
    PLAINS(3, 0, Mode.COMPETING, new Recipe(Family.FIELD_OAK, .035, 1),
            new Recipe(Family.BOULDER_NEST, .03, 1), new Recipe(Family.BARE_ROCK, .03, 1)),
    OSAKA(1, 4, Mode.COMPETING, new Recipe(Family.WISTERIA, .95, 2),
            new Recipe(Family.LEANING_WISTERIA, .50, 2)),
    PEAKS(8, 0, Mode.LOCAL_SHELF, new Recipe(Family.CHALK_NEEDLES, .02, 1),
            new Recipe(Family.CHALK_OUTCROP, .04, 1)),
    UMBRELLA_SAVANNA(2, 4, Mode.COMPETING, new Recipe(Family.UMBRELLA_THORN, .11, 1),
            new Recipe(Family.YOUNG_UMBRELLA_THORN, .15, 1)),
    SKYREACH_PINES(1, 4, Mode.COMPETING, new Recipe(Family.SKYREACH_PINE, .60, 2),
            new Recipe(Family.HIGHLAND_NEEDLES, .03, 1)),
    CAMBIAN_DRIFT(1, 4, Mode.COMPETING, new Recipe(Family.DRIFT_MAST, .65, 2),
            new Recipe(Family.SNAPPED_DRIFT_MAST, .12, 1)),
    TROPICAL_PLAINS(1, 4, Mode.COMPETING, new Recipe(Family.MANGO_TREE, .60, 1),
            new Recipe(Family.JUNGLE_STONES, .10, 1)),
    MESA_HOODOOS(8, 4, Mode.COMPETING, new Recipe(Family.HOODOOS, .05, 1),
            new Recipe(Family.WINDOW_ARCH, .012, 1)),
    AUTUMN_TUNDRA(1, 4, Mode.COMPETING, new Recipe(Family.GOLDEN_LARCH, .75, 1),
            new Recipe(Family.YOUNG_LARCH, .50, 1));

    private enum Mode { COMPETING, LOCAL_SHELF }

    private final int draws;
    private final int margin;
    private final Mode mode;
    private final Recipe[] recipes;

    ObjectSchedule(int draws, int margin, Mode mode, Recipe... recipes) {
        this.draws = draws;
        this.margin = margin;
        this.mode = mode;
        this.recipes = recipes;
    }

    static ObjectSchedule forHabitat(Habitat habitat) {
        return switch (habitat) {
            case TEMPERATE_PLAINS -> PLAINS;
            case OSAKA_VIOLET_FOREST -> OSAKA;
            case CALCITE_PEAKS -> PEAKS;
            case UMBRELLA_SAVANNA -> UMBRELLA_SAVANNA;
            case SKYREACH_PINES -> SKYREACH_PINES;
            case CAMBIAN_DRIFT -> CAMBIAN_DRIFT;
            case TROPICAL_PLAINS -> TROPICAL_PLAINS;
            case MESA_HOODOOS -> MESA_HOODOOS;
            case AUTUMN_TUNDRA -> AUTUMN_TUNDRA;
        };
    }

    boolean place(long seed, ChunkPos center, ObjectFit.Site site) {
        Candidate pick = candidate(seed, center.x, center.z);
        if (pick == null) return false;
        if (mode == Mode.LOCAL_SHELF) {
            // Every rotation in this mode must fit inside its owner. Wider arches compete across chunks.
            Shape s = pick.shape;
            for (int attempt = 0; attempt < 6; attempt++) {
                int x = center.getMinBlockX() - s.minX() + pick.index(2 * attempt, 16 - s.maxX() + s.minX());
                int z = center.getMinBlockZ() - s.minZ() + pick.index(2 * attempt + 1, 16 - s.maxZ() + s.minZ());
                if (ObjectFit.place(site, center, s, x, z)) return true;
            }
            return false;
        }
        // The largest radius is 15. Only two chunks each way can compete, by arithmetic alone.
        // Suppress a losing footprint even when the winner later fails its own ground checks.
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                Candidate other = candidate(seed, center.x + dx, center.z + dz);
                if (other != null && other.before(pick) && other.overlaps(pick)) return false;
            }
        }
        return ObjectFit.place(site, center, pick.shape, pick.x, pick.z);
    }

    private Candidate candidate(long seed, int cx, int cz) {
        Candidate best = null;
        for (Recipe recipe : recipes) {
            Family family = recipe.family;
            long salt = seed ^ family.seed();
            for (int i = 0; i < draws; i++) {
                int slot = i * 16;
                if (PartNoise.hash(cx, slot, cz, salt) >= recipe.chance) continue;
                for (int n = 0; n < recipe.density; n++) {
                    int start = slot + 1 + 5 * n;
                    double priority = PartNoise.hash(cx, start, cz, salt);
                    if (best != null && priority >= best.priority) continue;
                    int variant = (int) (PartNoise.hash(cx, start + 1, cz, salt) * family.variants());
                    int turns = (int) (PartNoise.hash(cx, start + 2, cz, salt) * 4);
                    int x = cx * 16 + margin + (int) (PartNoise.hash(cx, start + 3, cz, salt) * (16 - margin * 2));
                    int z = cz * 16 + margin + (int) (PartNoise.hash(cx, start + 4, cz, salt) * (16 - margin * 2));
                    best = new Candidate(ObjectAtlas.shape(family, variant, turns), x, z, priority);
                }
            }
        }
        return best;
    }

    private record Recipe(Family family, double chance, int density) {}

    private record Candidate(Shape shape, int x, int z, double priority) {
        int index(int slot, int length) {
            return (int) (PartNoise.hash(x, slot, z, Double.doubleToLongBits(priority)) * length);
        }

        boolean before(Candidate other) {
            return priority < other.priority || (priority == other.priority
                    && (x < other.x || (x == other.x && z < other.z)));
        }

        boolean overlaps(Candidate other) {
            return x + shape.minX() <= other.x + other.shape.maxX()
                    && x + shape.maxX() >= other.x + other.shape.minX()
                    && z + shape.minZ() <= other.z + other.shape.maxZ()
                    && z + shape.maxZ() >= other.z + other.shape.minZ();
        }
    }
}
