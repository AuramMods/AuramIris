package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.biome.IrisBiomeCustom;
import art.arcane.iris.generation.terrain.IrisDimension;
import art.arcane.iris.pack.loading.IrisData;
import art.arcane.iris.spi.PlatformGenerationRegistry;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

import static art.arcane.iris.world.history.GenerationRegistryContractFactory.BIOME_REGISTRY;
import static art.arcane.iris.world.history.GenerationRegistryContractFactory.DIMENSION_TYPE_REGISTRY;

/** Read-only view of the registry access that owns this engine's native holders. */
public final class ForgeGenerationRegistry implements PlatformGenerationRegistry {
    private volatile RegistryAccess access;

    public ForgeGenerationRegistry(RegistryAccess access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    private RegistryAccess access() {
        RegistryAccess current = access;
        if (current == null) throw new IllegalStateException("Iris generation registries are closed");
        return current;
    }

    <T> Registry<T> registry(ResourceKey<Registry<T>> key) {
        return access().registryOrThrow(key);
    }

    void clear() {
        access = null;
    }

    @Override public String runtimeIdentity() { return "forge-1.20.1-generation-registry-v1"; }
    @Override public boolean supportsBorrowedDimensionTypes() { return true; }

    @Override
    public String dimensionTypeResourceKey(String packName, String dimensionKey, String dimensionTypeKey) {
        // Match ModdedWorldgenIds. Borrowed types bypass this method in IrisDimension.
        return "irisworldgen:packs/" + segment(packName) + "/dimensions/" + segment(dimensionKey) + "/dimension_type";
    }

    private static String segment(String name) {
        if (name.isBlank()) throw new IllegalArgumentException("Blank pack or dimension name");
        return HexFormat.of().formatHex(name.trim().getBytes(StandardCharsets.UTF_8));
    }

    Optional<Holder.Reference<Biome>> biome(ResourceLocation id) {
        return registry(Registries.BIOME).getHolder(ResourceKey.create(Registries.BIOME, id))
                .filter(Holder.Reference::isBound);
    }

    public Holder.Reference<Biome> requireBiome(String key) {
        return biome(location(key)).orElseThrow(() -> new IllegalStateException("Missing registered biome " + key));
    }

    public Holder.Reference<Biome> requireCustomBiome(IrisData data, IrisDimension dimension, IrisBiomeCustom custom) {
        // Resolves the same effective definition (or retained contract) as IrisBiomeActuator.
        return requireBiome(data.customBiomeResourceKey(dimension, custom));
    }

    @Override
    public Definition definition(String registryKey, String resourceKey) {
        // Native references use conservative identity. A defaulted registry's get() may invent a value.
        ResourceKey<Registry<Object>> key = ResourceKey.createRegistryKey(location(registryKey));
        var id = ResourceKey.create(key, location(resourceKey));
        return registry(key).getHolder(id).filter(Holder.Reference::isBound).isPresent()
                ? Definition.resourceIdentity(registryKey, resourceKey) : null;
    }

    @Override
    public Definition generatedDefinition(String registryKey, String resourceKey) {
        return switch (registryKey) {
            case BIOME_REGISTRY -> encode(Biome.DIRECT_CODEC, requireBiome(resourceKey).value(), resourceKey);
            case DIMENSION_TYPE_REGISTRY -> {
                var key = ResourceKey.create(Registries.DIMENSION_TYPE, location(resourceKey));
                yield encode(DimensionType.DIRECT_CODEC, registry(Registries.DIMENSION_TYPE)
                        .getHolderOrThrow(key).value(), resourceKey);
            }
            default -> throw new IllegalArgumentException("Unsupported generated registry " + registryKey);
        };
    }

    @Override
    public Definition canonicalDefinition(String registryKey, String resourceKey, String sourceJson) {
        location(resourceKey);
        return switch (registryKey) {
            case BIOME_REGISTRY -> canonical(Biome.DIRECT_CODEC, resourceKey, sourceJson);
            case DIMENSION_TYPE_REGISTRY -> canonical(DimensionType.DIRECT_CODEC, resourceKey, sourceJson);
            default -> throw new IllegalArgumentException("Unsupported generated registry " + registryKey);
        };
    }

    private <T> Definition canonical(Codec<T> codec, String key, String source) {
        var ops = RegistryOps.create(JsonOps.INSTANCE, access());
        T value = codec.parse(ops, JsonParser.parseString(source)).getOrThrow(false, error -> {
            throw new IllegalArgumentException("Invalid generation definition " + key + ": " + error);
        });
        return encode(codec, value, key);
    }

    private <T> Definition encode(Codec<T> codec, T value, String key) {
        JsonElement json = codec.encodeStart(RegistryOps.create(JsonOps.INSTANCE, access()), value)
                .getOrThrow(false, error -> {
                    throw new IllegalStateException("Cannot encode generation definition " + key + ": " + error);
                });
        return Definition.exactJson(json.toString());
    }

    private static ResourceLocation location(String key) {
        ResourceLocation id = key == null ? null : ResourceLocation.tryParse(key);
        if (id == null || id.getPath().isEmpty()) throw new IllegalArgumentException("Invalid registry ID " + key);
        return id;
    }
}
