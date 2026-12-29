package art.arcane.iris.auram.engine;

import art.arcane.iris.spi.IrisLogging;
import art.arcane.iris.spi.PlatformBiomeWriter;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.iris.spi.PlatformStructureHooks;
import art.arcane.volmlib.nativelib.entity.NativeEntityType;
import art.arcane.volmlib.nativelib.item.NativeItem;
import art.arcane.volmlib.nativelib.terrain.NativeBiome;
import art.arcane.volmlib.nativelib.terrain.NativeBlockProperty;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import art.arcane.volmlib.nativelib.terrain.NativeNumericRange;
import art.arcane.volmlib.nativelib.terrain.NativeWorld;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.LootDataType;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Registry IDs and biome instances are scoped to the currently loaded save. */
final class ForgeTerrainRegistries implements PlatformRegistries, PlatformBiomeWriter, PlatformStructureHooks {
    private final Map<String, ForgeBlock> blocks = new ConcurrentHashMap<>();
    private final Map<ResourceLocation, BiomeEntry> biomes = new ConcurrentHashMap<>();

    private RegistryAccess access;

    ForgeTerrainRegistries(RegistryAccess access) {
        this.access = access;
    }

    private <T> Registry<T> registry(ResourceKey<Registry<T>> key) {
        return access.registryOrThrow(key);
    }

    private static ResourceLocation id(String key) {
        return key == null || key.isBlank() ? null : ResourceLocation.tryParse(key.strip().toLowerCase(Locale.ROOT));
    }

    @Override
    public NativeBlockState blockOrNull(String key, boolean warn) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String normalized = key.strip().toLowerCase(Locale.ROOT);
        if (normalized.indexOf(':') < 0) {
            normalized = "minecraft:" + normalized;
        }
        ForgeBlock state = blocks.computeIfAbsent(normalized, name -> ForgeBlock.parse(registry(Registries.BLOCK), name));
        if (state == null && warn) {
            IrisLogging.warn("Unknown Iris block state " + key);
        }
        return state;
    }

    @Override public NativeBlockState blockOrNull(String key) { return blockOrNull(key, false); }
    @Override public NativeBlockState decodeBlockState(String key) { return block(key); }
    @Override public NativeBlockState air() { return block("minecraft:air"); }

    @Override
    public NativeBlockState block(String key) {
        NativeBlockState value = blockOrNull(key);
        if (value == null) {
            throw new IllegalArgumentException("Unknown Iris block state " + key);
        }
        return value;
    }

    @Override
    public NativeBlockState deepSlateOre(NativeBlockState host, NativeBlockState ore) {
        if (host == null || ore == null || !ore.isOre() || !"minecraft".equals(ore.namespace())) {
            return ore;
        }
        String path = ore.materialKey().substring("minecraft:".length());
        if (path.startsWith("deepslate_") == host.isDeepSlate()) {
            return ore;
        }
        String variant = host.isDeepSlate() ? "deepslate_" + path : path.substring("deepslate_".length());
        NativeBlockState mapped = blockOrNull("minecraft:" + variant);
        return mapped == null ? ore : mapped;
    }

    @Override
    public NativeBiome biome(String key) {
        ResourceLocation id = id(key);
        return id == null ? null : biomes.computeIfAbsent(id, location ->
                registry(Registries.BIOME).getOptional(location)
                        .map(value -> new BiomeEntry(location.toString(), location.getNamespace(), value)).orElse(null));
    }

    @Override
    public int biomeIdFor(String key) {
        NativeBiome entry = biome(key);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown Iris biome " + key);
        }
        return registry(Registries.BIOME).getId((Biome) entry.nativeHandle());
    }

    @Override public List<NativeBiome> allBiomes() { return biomeKeys().stream().map(this::biome).toList(); }

    @Override
    public NativeEntityType entity(String key) {
        ResourceLocation id = id(key);
        return id == null ? null : registry(Registries.ENTITY_TYPE).getOptional(id)
                .map(type -> new EntityEntry(id.toString(), id.getNamespace(), type)).orElse(null);
    }

    @Override
    public NativeItem item(String key) {
        ResourceLocation id = id(key);
        return id == null ? null : registry(Registries.ITEM).getOptional(id)
                .map(item -> new ItemEntry(id.toString(), id.getNamespace(), item)).orElse(null);
    }

    @Override
    public Set<String> blockTagMembers(String key) {
        ResourceLocation id = id(key);
        return id == null ? null : registry(Registries.BLOCK).getTag(TagKey.create(Registries.BLOCK, id))
                .map(tag -> tag.stream().map(holder -> holder.unwrapKey().orElseThrow().location().toString())
                        .collect(Collectors.toUnmodifiableSet())).orElse(null);
    }

    private static List<String> keys(Registry<?> registry) {
        return registry.keySet().stream().map(ResourceLocation::toString).sorted().toList();
    }

    private static List<String> tags(Registry<?> registry) {
        return registry.getTagNames().map(tag -> tag.location().toString()).sorted().toList();
    }

    @Override public List<String> biomeKeys() { return keys(registry(Registries.BIOME)); }
    @Override public List<String> itemKeys() { return keys(registry(Registries.ITEM)); }
    @Override public List<String> entityKeys() { return keys(registry(Registries.ENTITY_TYPE)); }
    @Override public List<String> blockTypeKeys() { return keys(registry(Registries.BLOCK)); }
    @Override public List<String> enchantmentKeys() { return keys(registry(Registries.ENCHANTMENT)); }
    @Override public List<String> potionEffectKeys() { return keys(registry(Registries.MOB_EFFECT)); }
    @Override public List<String> placedFeatureKeys() { return keys(registry(Registries.PLACED_FEATURE)); }
    @Override public List<String> dimensionTypeKeys() { return keys(registry(Registries.DIMENSION_TYPE)); }
    @Override public List<String> attributeKeys() { return keys(registry(Registries.ATTRIBUTE)); }
    @Override public List<String> particleKeys() { return keys(registry(Registries.PARTICLE_TYPE)); }
    @Override public List<String> soundKeys() { return keys(registry(Registries.SOUND_EVENT)); }
    @Override public List<String> structureKeys() { return keys(registry(Registries.STRUCTURE)); }
    @Override public List<String> structureSetKeys() { return keys(registry(Registries.STRUCTURE_SET)); }
    @Override public List<String> templatePoolKeys() { return keys(registry(Registries.TEMPLATE_POOL)); }
    @Override public List<String> biomeTagKeys() { return tags(registry(Registries.BIOME)); }
    @Override public List<String> blockTagKeys() { return tags(registry(Registries.BLOCK)); }

    @Override
    public List<String> lootTableKeys() {
        return ForgePlatform.server().getLootData().getKeys(LootDataType.TABLE).stream()
                .map(ResourceLocation::toString).sorted().toList();
    }

    @Override
    public List<String> possibleBiomeKeys(NativeWorld world) {
        return List.of(Biomes.PLAINS.location().toString());
    }

    @Override
    public List<String> reachableStructureKeys(NativeWorld world) {
        var plains = registry(Registries.BIOME).getHolderOrThrow(Biomes.PLAINS);
        return registry(Registries.STRUCTURE_SET).stream().flatMap(set -> set.structures().stream())
                .map(entry -> entry.structure()).filter(holder -> holder.value().biomes().contains(plains))
                .map(holder -> holder.unwrapKey().orElseThrow().location().toString()).distinct().sorted().toList();
    }

    @Override
    public List<String> structureBiomeKeys(String key) {
        ResourceLocation id = id(key);
        return id == null ? List.of() : registry(Registries.STRUCTURE).getOptional(id).stream()
                .flatMap(structure -> structure.biomes().stream())
                .map(biome -> biome.unwrapKey().orElseThrow().location().toString()).sorted().toList();
    }

    @Override
    public List<String> blockKeys() {
        return registry(Registries.BLOCK).stream().flatMap(block -> block.getStateDefinition().getPossibleStates().stream())
                .map(BlockStateParser::serialize).toList();
    }

    @Override
    public Map<String, List<NativeBlockProperty>> blockStateProperties() {
        Map<String, List<NativeBlockProperty>> result = new HashMap<>();
        registry(Registries.BLOCK).entrySet().forEach(entry -> {
            BlockState state = entry.getValue().defaultBlockState();
            result.put(entry.getKey().location().toString(),
                    state.getProperties().stream().map(property -> describe(state, property)).toList());
        });
        return result;
    }

    private static <T extends Comparable<T>> NativeBlockProperty describe(BlockState state, Property<T> property) {
        T value = state.getValue(property);
        String type = value instanceof Integer ? "integer" : value instanceof Boolean ? "boolean" : "string";
        List<Object> allowed = property.getPossibleValues().stream()
                .<Object>map(v -> type.equals("string") ? property.getName(v) : v).toList();
        var range = value instanceof Integer ? allowed.stream().mapToInt(v -> (int) v).summaryStatistics() : null;
        return new NativeBlockProperty(property.getName(), type, type.equals("string") ? property.getName(value) : value,
                allowed, range == null ? null : new NativeNumericRange(range.getMin(), range.getMax(), false, false));
    }

    void clear() {
        access = null;
        biomes.clear();
        blocks.clear();
    }

    private record BiomeEntry(String key, String namespace, Biome nativeHandle) implements NativeBiome {}
    private record ItemEntry(String key, String namespace, Item nativeHandle) implements NativeItem {}
    private record EntityEntry(String key, String namespace, EntityType<?> nativeHandle) implements NativeEntityType {
        @Override public String spawnCategory() { return nativeHandle.getCategory().getName(); }
    }
}
