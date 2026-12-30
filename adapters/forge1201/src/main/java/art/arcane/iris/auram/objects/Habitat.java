package art.arcane.iris.auram.objects;

import art.arcane.iris.auram.engine.AuramEngine.HabitatSample;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;

/** Names are persisted biome paths. Append new entries to keep possible-biome order stable. */
public enum Habitat {
    TEMPERATE_PLAINS(1, Biomes.PLAINS, 66, 96,
            new Band("tidewater", "downs", Double.NEGATIVE_INFINITY, 0.175),
            new Band("tidewater", "foothills", 0.5, 0.675)),
    OSAKA_VIOLET_FOREST(1, Biomes.FOREST, 66, 105,
            new Band("tidewater", "downs", 0.20, 0.375),
            new Band("tidewater", "foothills", 0.80, Double.POSITIVE_INFINITY)),
    CALCITE_PEAKS(1, Biomes.STONY_PEAKS, 86, Integer.MAX_VALUE,
            new Band("highlands", "summits", 0.5, 0.80)),

    UMBRELLA_SAVANNA(2, Biomes.SAVANNA, 66, 104,
            new Band("tidewater", "downs", 0.00, 0.20),
            new Band("highlands", "foothills", 0.20, 0.50)),
    SKYREACH_PINES(2, Biomes.GROVE, 76, 144,
            new Band("tidewater", "downs", 0.20, 0.50),
            new Band("tidewater", "foothills", 0.55, 0.95)),
    CAMBIAN_DRIFT(2, Biomes.DARK_FOREST, 66, 93,
            new Band("tidewater", "downs", 0.15, 0.30),
            new Band("tidewater", "foothills", 0.80, 1.00)),
    TROPICAL_PLAINS(2, Biomes.JUNGLE, 66, 104,
            new Band("tidewater", "downs", 0.00, 0.25),
            new Band("tidewater", "downs", 0.40, 0.50)),
    MESA_HOODOOS(2, Biomes.BADLANDS, 72, 220,
            new Band("tidewater", "foothills", 0.50, 0.80),
            new Band("highlands", "foothills", 0.00, 0.30)),
    AUTUMN_TUNDRA(2, Biomes.TAIGA, 68, 128,
            new Band("tidewater", "downs", 0.05, 0.35),
            new Band("highlands", "summits", 0.50, 0.80));

    private final int sinceVersion;
    private final ResourceKey<Biome> host;
    private final ResourceKey<Biome> biome;
    private final int minGround;
    private final int maxGround;
    private final Band[] bands;

    Habitat(int sinceVersion, ResourceKey<Biome> host, int minGround, int maxGround, Band... bands) {
        this.sinceVersion = sinceVersion;
        this.host = host;
        var id = ResourceLocation.tryBuild("irisworldgen", name().toLowerCase(Locale.ROOT));
        this.biome = ResourceKey.create(Registries.BIOME, Objects.requireNonNull(id));
        this.minGround = minGround;
        this.maxGround = maxGround;
        this.bands = bands;
    }

    public int sinceVersion() { return sinceVersion; }
    public ResourceKey<Biome> host() { return host; }
    public ResourceKey<Biome> biome() { return biome; }
    public String featurePath() { return biome.location().getPath() + "_objects"; }

    /** The source checks native holder identity, wet channels and depth before replacing a quart. */
    public boolean matches(HabitatSample land, int ground) {
        if (ground < minGround || ground > maxGround) return false;
        for (Band band : bands) {
            if (band.matches(land)) return true;
        }
        return false;
    }

    private record Band(String region, String profile, double lowerExclusive, double upperInclusive) {
        boolean matches(HabitatSample land) {
            return region.equals(land.region()) && profile.equals(land.profile())
                    && land.rank() > lowerExclusive && land.rank() <= upperInclusive;
        }
    }
}
