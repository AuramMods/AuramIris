package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine.HabitatSample;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.auram.objects.Habitat;
import com.mojang.serialization.Codec;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;

/** Runtime view of the completed Overworld provider for fresh Iris worlds. */
public final class IrisBiomeSource extends BiomeSource implements AutoCloseable {
    private static final String PACK_ROSTER_RESOURCE = "data/irisworldgen/auram/overworld-biomes.json";
    private static final String PACK_DIMENSION = "overworld";
    private static final String PACK_NAMESPACE = "iris";
    private static final String PACK_PHYSICAL_PREFIX = PACK_NAMESPACE + ":biomes/";

    // The generator persists its own opt-in. Direct BiomeSource round trips recover the native source.
    private static final Codec<BiomeSource> RUNTIME_CODEC = BiomeSource.CODEC.fieldOf("delegate")
            .xmap(Function.identity(), source -> source instanceof IrisBiomeSource iris ? iris.delegate : source)
            .codec();

    public static void register(IEventBus bus) {
        DeferredRegister<Codec<? extends BiomeSource>> sources =
                DeferredRegister.create(Registries.BIOME_SOURCE, "irisworldgen");
        sources.register("habitats", () -> RUNTIME_CODEC);
        sources.register(bus);
    }

    /**
     * Immutable, dimension-scoped references exported by the selected Overworld pack.
     *
     * <p>The roster is deliberately read from the packaged export. It is never inferred from
     * the complete biome registry or from a biome tag, so an unrelated Iris biome cannot become
     * a possible biome for this source.</p>
     */
    public static final class PackBiomes {
        private final List<Holder<Biome>> ordered;
        private final List<String> physicalKeys;
        private final Map<String, Holder<Biome>> byKey;
        private final Map<Holder<Biome>, Holder<Biome>> spawnDonors;

        private PackBiomes(List<Holder<Biome>> ordered, List<String> physicalKeys,
                          Map<String, Holder<Biome>> byKey, Map<Holder<Biome>, Holder<Biome>> spawnDonors) {
            this.ordered = List.copyOf(ordered);
            this.physicalKeys = List.copyOf(physicalKeys);
            this.byKey = Map.copyOf(byKey);
            this.spawnDonors = Map.copyOf(spawnDonors);
        }

        /** Resolve the generated Overworld roster from the mod jar. */
        public static PackBiomes resolve(HolderGetter<Biome> biomes) {
            Objects.requireNonNull(biomes, "biomes");
            InputStream input = IrisBiomeSource.class.getClassLoader()
                    .getResourceAsStream(PACK_ROSTER_RESOURCE);
            if (input == null) {
                throw new IllegalStateException("Missing generated Overworld biome roster: "
                        + PACK_ROSTER_RESOURCE);
            }
            try (input; Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                return resolve(biomes, reader);
            } catch (IOException e) {
                throw new IllegalStateException("Unable to read generated Overworld biome roster", e);
            }
        }

        /** Package-private fixture seam for the standalone source smoke. */
        static PackBiomes resolve(HolderGetter<Biome> biomes, Reader roster) {
            Objects.requireNonNull(biomes, "biomes");
            Objects.requireNonNull(roster, "roster");
            JsonObject root = JsonParser.parseReader(roster).getAsJsonObject();
            require(root.get("schema").getAsInt() == 1, "Unsupported biome roster schema");
            require(PACK_DIMENSION.equals(root.get("dimension").getAsString()),
                    "Biome roster is not for the Overworld");
            require("1.20.1".equals(root.get("minecraft_version").getAsString())
                            && root.get("world_data_version").getAsInt() == 3465
                            && root.get("pack_format").getAsInt() == 15,
                    "Biome roster version does not match Forge 1.20.1");
            require(root.get("content_gate_ready").getAsBoolean(),
                    "Biome roster was produced without a ready content gate");
            String fingerprint = root.get("generation_pack_fingerprint").getAsString();
            require(fingerprint.matches("[0-9a-f]{64}"), "Invalid biome roster fingerprint");

            JsonArray rows = root.getAsJsonArray("biomes");
            require(rows != null && !rows.isEmpty(), "Empty Overworld biome roster");
            var ordered = new ArrayList<Holder<Biome>>();
            var physicalKeys = new ArrayList<String>();
            var spawnDonors = new LinkedHashMap<Holder<Biome>, Holder<Biome>>();
            var byKey = new LinkedHashMap<String, Holder<Biome>>();
            String previous = "";
            for (JsonElement element : rows) {
                JsonObject row = element.getAsJsonObject();
                String physical = required(row, "physical_key");
                require(physical.startsWith(PACK_PHYSICAL_PREFIX)
                                && physical.substring(PACK_PHYSICAL_PREFIX.length()).matches("[0-9a-f]{64}"),
                        "Invalid physical biome key " + physical);
                require(previous.compareTo(physical) < 0, "Biome roster is not strictly sorted");
                previous = physical;
                String resource = required(row, "resource");
                require(resource.equals("data/iris/worldgen/biome/biomes/"
                                + physical.substring(PACK_PHYSICAL_PREFIX.length()) + ".json"),
                        "Physical biome resource does not match " + physical);
                require(required(row, "logical_key").contains(":"), "Missing logical biome key");
                require(!required(row, "custom_id").isBlank(), "Missing custom biome id");
                require(!required(row, "source_biome").isBlank(), "Missing source biome key");
                validateTags(row);

                Holder<Biome> custom = requireHolder(biomes, physical);
                require(byKey.putIfAbsent(physical, custom) == null, "Duplicate physical biome " + physical);
                ordered.add(custom);
                physicalKeys.add(physical);

                // A derivative may be a native target used by the pack sampler. Resolve it now and
                // retain the registered reference, while deduplicating it against the custom roster.
                String derivative = required(row, "vanilla_derivative");
                if (!derivative.isEmpty()) {
                    Holder<Biome> nativeTarget = requireHolder(biomes, derivative);
                    spawnDonors.put(custom, nativeTarget);
                    if (byKey.putIfAbsent(derivative, nativeTarget) == null) ordered.add(nativeTarget);
                }
            }
            return new PackBiomes(ordered, physicalKeys, byKey, spawnDonors);
        }

        IrisSpawnTables spawnTables() {
            return new IrisSpawnTables(spawnDonors);
        }

        public List<Holder<Biome>> ordered() {
            return ordered;
        }

        public List<String> physicalKeys() {
            return physicalKeys;
        }

        Holder<Biome> holder(String key) {
            return byKey.get(key);
        }

        private static Holder<Biome> requireHolder(HolderGetter<Biome> biomes, String key) {
            var location = ResourceLocation.tryParse(key);
            require(location != null && key.equals(location.toString()), "Invalid biome key " + key);
            return biomes.getOrThrow(ResourceKey.create(Registries.BIOME, location));
        }

        private static String required(JsonObject row, String field) {
            require(row.has(field) && !row.get(field).isJsonNull(), "Missing biome roster field " + field);
            return row.get(field).getAsString();
        }

        private static void validateTags(JsonObject row) {
            require(row.has("tags") && row.get("tags").isJsonArray(), "Missing biome roster tags");
            String previous = "";
            for (JsonElement element : row.getAsJsonArray("tags")) {
                String tag = element.getAsString();
                var id = ResourceLocation.tryParse(tag);
                require(id != null && tag.equals(id.toString()) && previous.compareTo(tag) < 0,
                        "Biome roster tags are not sorted");
                previous = tag;
            }
        }

        private static void require(boolean condition, String message) {
            if (!condition) throw new IllegalArgumentException(message);
        }
    }

    @FunctionalInterface
    public interface PackSampler {
        Holder<Biome> sample(int quartX, int quartY, int quartZ, Holder<Biome> nativeWinner,
                             Function<String, Holder<Biome>> resolve);
    }

    /** Resolve references during registry decode, leaving biome values untouched until freeze. */
    public static final class Habitats {
        static final int LATEST_VERSION = 2;

        private record Bound(Habitat definition, Holder<Biome> target) {}

        private final int version;
        private final List<Holder<Biome>> ordered;
        private final Map<ResourceKey<Biome>, Bound> byHost;

        private Habitats(HolderGetter<Biome> biomes, int version) {
            if (version < 1 || version > LATEST_VERSION) {
                throw new IllegalArgumentException("Unsupported Iris habitat version: " + version);
            }
            this.version = version;
            var routes = new LinkedHashMap<ResourceKey<Biome>, Bound>();
            for (Habitat definition : Habitat.values()) {
                if (definition.sinceVersion() > version) continue;
                var bound = new Bound(definition, biomes.getOrThrow(definition.biome()));
                if (routes.putIfAbsent(definition.host(), bound) != null) {
                    throw new IllegalStateException("Duplicate habitat host: " + definition.host());
                }
            }
            ordered = routes.values().stream().map(Bound::target).toList();
            byHost = Map.copyOf(routes);
        }

        public static Habitats resolve(HolderGetter<Biome> biomes) {
            return resolve(biomes, LATEST_VERSION);
        }

        public static Habitats resolve(HolderGetter<Biome> biomes, int version) {
            return new Habitats(biomes, version);
        }

        public int version() { return version; }
        public List<Holder<Biome>> ordered() { return ordered; }

        public Holder<Biome> holder(Habitat definition) {
            Bound bound = byHost.get(definition.host());
            if (bound == null || bound.definition() != definition) {
                throw new IllegalArgumentException("Habitat unavailable in version " + version + ": " + definition);
            }
            return bound.target();
        }

        public Holder<Biome> plains() { return holder(Habitat.TEMPERATE_PLAINS); }
        public Holder<Biome> osaka() { return holder(Habitat.OSAKA_VIOLET_FOREST); }
        public Holder<Biome> calcite() { return holder(Habitat.CALCITE_PEAKS); }

        private Bound route(Holder<Biome> winner) {
            ResourceKey<Biome> key = winner.unwrapKey().orElse(null);
            return key == null ? null : byHost.get(key);
        }
    }

    @FunctionalInterface
    public interface SurfaceSampler {
        /** Signed block origins. An unbound generator returns null. */
        HabitatSample sample(int x, int z);
    }

    private final BiomeSource delegate;
    private final Habitats habitats;
    private volatile SurfaceCache surface;
    private final PackBiomes packBiomes;
    private final Map<String, Holder<Biome>> packResolver;
    private final Set<Holder<Biome>> packPossible;
    private volatile PackSampler packSampler;

    public IrisBiomeSource(BiomeSource delegate, Habitats habitats, SurfaceSampler sampler) {
        this.delegate = Objects.requireNonNull(delegate);
        this.habitats = Objects.requireNonNull(habitats);
        this.surface = new SurfaceCache(Objects.requireNonNull(sampler));
        this.packBiomes = null;
        this.packResolver = Map.of();
        this.packPossible = Set.of();
        this.packSampler = null;
    }

    /** Runtime source for an explicitly selected, baked Overworld pack. */
    public IrisBiomeSource(BiomeSource delegate, PackBiomes biomes, PackSampler sampler) {
        this.delegate = Objects.requireNonNull(delegate);
        this.habitats = null;
        this.surface = null;
        this.packBiomes = Objects.requireNonNull(biomes);
        this.packSampler = Objects.requireNonNull(sampler);
        var resolver = new LinkedHashMap<String, Holder<Biome>>();
        for (Holder<Biome> holder : delegate.possibleBiomes()) {
            holder.unwrapKey().ifPresent(key -> resolver.putIfAbsent(key.location().toString(), holder));
        }
        for (Holder<Biome> holder : biomes.ordered()) {
            holder.unwrapKey().ifPresent(key -> resolver.putIfAbsent(key.location().toString(), holder));
        }
        this.packResolver = Map.copyOf(resolver);
        this.packPossible = Set.copyOf(resolver.values());
    }

    public BiomeSource delegate() {
        return delegate;
    }

    @Override
    protected Codec<BiomeSource> codec() {
        return RUNTIME_CODEC;
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        var ordered = new LinkedHashMap<Object, Holder<Biome>>();
        Stream.concat(delegate.possibleBiomes().stream(),
                        packBiomes != null ? packBiomes.ordered().stream() : habitats.ordered().stream())
                .forEach(holder -> ordered.putIfAbsent(holder.unwrapKey().<Object>map(key -> key)
                        .orElse(holder), holder));
        return ordered.values().stream();
    }

    private static final int MIN_GROUND = 66;
    private static final int BELOW_SURFACE_QUARTS = 2;

    @Override
    public Holder<Biome> getNoiseBiome(int qx, int qy, int qz, Climate.Sampler sampler) {
        Holder<Biome> host = delegate.getNoiseBiome(qx, qy, qz, sampler);
        PackSampler activePack = packSampler;
        if (activePack != null) {
            Holder<Biome> sampled = Objects.requireNonNull(activePack.sample(qx, qy, qz, host,
                    this::resolvePackBiome), "PackSampler returned null");
            if (sampled != host && !packPossible.contains(sampled)) {
                throw new IllegalStateException("PackSampler returned a holder outside the scoped biome roster: "
                        + sampled.unwrapKey().map(Object::toString).orElse("unkeyed"));
            }
            return sampled;
        }
        if (habitats == null) return host;
        if (qy < QuartPos.fromBlock(MIN_GROUND) - BELOW_SURFACE_QUARTS) return host;
        SurfaceCache active = surface;
        if (active == null) return host;
        var route = habitats.route(host);
        if (route == null) return host;
        HabitatSample land = active.get(QuartPos.toBlock(qx), QuartPos.toBlock(qz));
        if (land == null || TerrainColumn.channel(land.column())) return host;
        int ground = TerrainColumn.groundY(land.column());
        int qGround = QuartPos.fromBlock(ground);
        if (ground < MIN_GROUND || qy < qGround - BELOW_SURFACE_QUARTS) return host;

        if (!route.definition().matches(land, ground)) return host;
        // Keep sky searches over the same host. Never advertise an island above a different ground winner.
        if (qy != qGround && delegate.getNoiseBiome(qx, qGround, qz, sampler) != host) {
            return host;
        }
        return route.target();
    }

    @Override
    public void addDebugInfo(List<String> lines, BlockPos pos, Climate.Sampler sampler) {
        delegate.addDebugInfo(lines, pos, sampler);
    }

    @Override
    public void close() {
        packSampler = null;
        surface = null;
    }

    private Holder<Biome> resolvePackBiome(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Missing physical biome key");
        }
        Holder<Biome> holder = packResolver.get(key);
        if (holder == null) throw new IllegalArgumentException("Biome key is outside scoped roster: " + key);
        if (!holder.isBound()) throw new IllegalStateException("Biome holder is not bound: " + key);
        return holder;
    }

    // Cache only immutable terrain. Dropping the instance detaches both the callback and racing writes.
    private static final class SurfaceCache {
        private record Entry(int x, int z, HabitatSample sample) {}

        private final SurfaceSampler sampler;
        private final AtomicReferenceArray<Entry> entries = new AtomicReferenceArray<>(8192);

        SurfaceCache(SurfaceSampler sampler) {
            this.sampler = sampler;
        }

        HabitatSample get(int x, int z) {
            int hash = ChunkPos.hash(x, z);
            int slot = (hash ^ (hash >>> 16)) & (entries.length() - 1);
            Entry entry = entries.get(slot);
            if (entry != null && entry.x == x && entry.z == z) return entry.sample;
            HabitatSample sample = sampler.sample(x, z);
            if (sample != null) entries.set(slot, new Entry(x, z, sample));
            return sample;
        }
    }
}
