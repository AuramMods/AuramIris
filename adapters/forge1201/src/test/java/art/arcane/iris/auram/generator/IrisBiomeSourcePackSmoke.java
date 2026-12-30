package art.arcane.iris.auram.generator;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;

/** Focused bound-registry smoke for the explicit Overworld pack source. */
public final class IrisBiomeSourcePackSmoke {
    private static final String ROSTER = "data/irisworldgen/auram/overworld-biomes.json";

    private IrisBiomeSourcePackSmoke() {}

    public static void run() throws Exception {
        var vanilla = VanillaRegistries.createLookup();
        var biomes = copyVanillaBiomes(vanilla);
        var authored = registerAuthoredBiomes(vanilla, biomes);
        biomes.freeze();
        var lookup = biomes.asLookup();

        var roster = IrisBiomeSource.PackBiomes.resolve(lookup);
        require(roster.physicalKeys().size() == authored.size() && !authored.isEmpty(),
                "bound roster does not match authored registrations");
        require(roster.physicalKeys().get(0).compareTo(roster.physicalKeys().get(roster.physicalKeys().size() - 1)) < 0,
                "roster order changed");

        Holder<Biome> nativeWinner = lookup.getOrThrow(Biomes.PLAINS);
        Holder<Biome> authoredWinner = authored.get(0);
        var calls = new AtomicInteger();
        var source = new IrisBiomeSource(new FixedBiomeSource(nativeWinner), roster,
                (qx, qy, qz, winner, resolve) -> {
                    require(qx == -7 && qy == -9 && qz == 11, "quart coordinates were rewritten");
                    require(winner == nativeWinner, "native winner was not forwarded");
                    require(resolve.apply("minecraft:plains") == nativeWinner,
                            "bound native lookup returned a different holder");
                    require(resolve.apply(roster.physicalKeys().get(0)) == authoredWinner,
                            "bound authored lookup returned a different holder");
                    expectMissing(resolve, "iris:biomes/ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff");
                    calls.incrementAndGet();
                    return authoredWinner;
                });
        require(source.possibleBiomes().contains(nativeWinner), "lost native possible holder");
        require(source.possibleBiomes().containsAll(authored), "lost authored possible holders");
        require(source.getNoiseBiome(-7, -9, 11, Climate.empty()) == authoredWinner,
                "pack callback result was not returned");
        require(calls.get() == 1, "pack callback was not called once");

        source.close();
        require(source.getNoiseBiome(-7, -9, 11, Climate.empty()) == nativeWinner,
                "closed source did not fall back to native winner");
        System.out.println("PASS bound pack roster, strict lookup, signed quart routing, missing key rejection and close fallback");
    }

    private static MappedRegistry<Biome> copyVanillaBiomes(HolderLookup.Provider vanilla) {
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        vanilla.lookupOrThrow(Registries.BIOME).listElements()
                .forEach(holder -> biomes.register(holder.key(), holder.value(), Lifecycle.stable()));
        return biomes;
    }

    private static List<Holder<Biome>> registerAuthoredBiomes(HolderLookup.Provider vanilla,
                                                               MappedRegistry<Biome> biomes) throws IOException {
        JsonObject roster = json(ROSTER);
        var rows = roster.getAsJsonArray("biomes");
        require(rows != null && !rows.isEmpty(), "missing generated biome roster");
        var ops = RegistryOps.create(JsonOps.INSTANCE, vanilla);
        var authored = new ArrayList<Holder<Biome>>();
        for (var element : rows) {
            var row = element.getAsJsonObject();
            var id = ResourceLocation.tryParse(row.get("physical_key").getAsString());
            require(id != null, "invalid physical key");
            var biome = Biome.DIRECT_CODEC.parse(ops, json(row.get("resource").getAsString()))
                    .getOrThrow(false, error -> new AssertionError("Invalid biome " + id + " " + error));
            authored.add(biomes.register(ResourceKey.create(Registries.BIOME, id), biome, Lifecycle.stable()));
        }
        return authored;
    }

    private static void expectMissing(java.util.function.Function<String, Holder<Biome>> resolve, String key) {
        try {
            resolve.apply(key);
            throw new AssertionError("accepted missing scoped key " + key);
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("outside scoped roster"), "wrong missing-key error");
        }
    }

    private static JsonObject json(String path) throws IOException {
        try (var input = IrisBiomeSourcePackSmoke.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Missing resource " + path);
            return JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
