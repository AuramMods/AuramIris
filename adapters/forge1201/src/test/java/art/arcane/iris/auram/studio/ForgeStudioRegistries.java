// Adapted from Iris StudioRegistries (Arcane Arts, GPL-3.0-or-later) for offline mapped Minecraft 1.20.1.
package art.arcane.iris.auram.studio;

import art.arcane.iris.auram.engine.ForgeStudioPlatform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Runs in a fresh mapped JVM. The vanilla block tags bound here must never replace tags in a live game. */
public final class ForgeStudioRegistries {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private ForgeStudioRegistries() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected the Studio data output directory");
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var version = SharedConstants.getCurrentVersion();
        if (!"1.20.1".equals(version.getName()) || version.getDataVersion().getVersion() != 3465) {
            throw new IllegalStateException("Expected Minecraft 1.20.1 data version 3465, got "
                    + version.getName() + " data version " + version.getDataVersion().getVersion());
        }

        var vanilla = new VanillaPackResourcesBuilder().pushJarResources().exposeNamespace("minecraft").build();
        try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(vanilla))) {
            bindBlockTags(resources);
            JsonObject registries = registries(resources);
            JsonObject placed = ForgeStudioPlatform.placedBlocks();
            addTransforms(placed);
            JsonObject joins = joins();
            ForgeStudioChecks.verify(registries, placed, joins);
            ForgeStudioHalls.append(registries, placed);
            Path output = Files.createDirectories(Path.of(args[0]).toAbsolutePath());
            write(output.resolve("registries.json"), registries);
            write(output.resolve("placed-blocks.json"), placed);
            write(output.resolve("block-joins.json"), joins);
            System.out.println("Studio 1.20.1 exported " + registries.getAsJsonObject("block").size()
                    + " blocks and " + placed.getAsJsonArray("states").size() + " states to " + output);
        }
    }

    private static void write(Path file, JsonObject data) throws IOException {
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            GSON.toJson(data, writer);
        }
    }

    private static void bindBlockTags(ResourceManager resources) {
        Registry<Block> blocks = BuiltInRegistries.BLOCK;
        var loader = new TagLoader<Holder<Block>>(
                id -> blocks.getHolder(ResourceKey.create(Registries.BLOCK, id)), "tags/blocks");
        Map<TagKey<Block>, List<Holder<Block>>> tags = new HashMap<>();
        loader.loadAndBuild(resources).forEach((id, members) ->
                tags.put(TagKey.create(Registries.BLOCK, id), List.copyOf(members)));
        blocks.bindTags(tags);
    }

    private static JsonObject registries(ResourceManager resources) {
        JsonObject result = new JsonObject();
        JsonObject blocks = new JsonObject();
        JsonObject defaults = new JsonObject();
        for (ResourceLocation id : sorted(BuiltInRegistries.BLOCK)) {
            Block block = BuiltInRegistries.BLOCK.get(id);
            var state = block.defaultBlockState();
            JsonObject properties = new JsonObject();
            JsonObject values = new JsonObject();
            for (Property<?> property : block.getStateDefinition().getProperties()) {
                addProperty(state, property, properties, values);
            }
            blocks.add(id.toString(), properties);
            if (values.size() != 0) {
                defaults.add(id.toString(), values);
            }
        }
        result.add("block", blocks);
        result.add("default_state", defaults);
        result.add("occluding_block", matching(state ->
                state.isRedstoneConductor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)));
        JsonObject sizes = new JsonObject();
        for (ResourceLocation id : sorted(BuiltInRegistries.ITEM)) {
            int size = BuiltInRegistries.ITEM.get(id).getMaxStackSize();
            if (size != 64) {
                sizes.addProperty(id.toString(), size);
            }
        }
        result.add("stack_size", sizes);
        for (Registry<?> registry : List.<Registry<?>>of(BuiltInRegistries.ITEM, BuiltInRegistries.ENTITY_TYPE,
                BuiltInRegistries.MOB_EFFECT, BuiltInRegistries.ATTRIBUTE, BuiltInRegistries.PARTICLE_TYPE,
                BuiltInRegistries.SOUND_EVENT, BuiltInRegistries.ENCHANTMENT, BuiltInRegistries.FEATURE)) {
            addIds(result, registry.key().location().getPath(), registry.keySet().stream());
        }
        var lookup = VanillaRegistries.createLookup();
        addRegistry(result, lookup, Registries.DIMENSION_TYPE);
        addRegistry(result, lookup, Registries.BIOME);
        addRegistry(result, lookup, Registries.STRUCTURE);
        addRegistry(result, lookup, Registries.STRUCTURE_SET);
        addRegistry(result, lookup, Registries.TEMPLATE_POOL);
        addRegistry(result, lookup, Registries.PLACED_FEATURE);
        // The Studio archive uses singular names even where 1.20.1 has plural resource paths.
        addResources(result, resources, "loot_table", "loot_tables");
        addResources(result, resources, "tags/block", "tags/blocks");
        addResources(result, resources, "tags/worldgen/biome", "tags/worldgen/biome");
        return result;
    }

    private static <T extends Comparable<T>> void addProperty(BlockState state, Property<T> property,
                                                              JsonObject properties, JsonObject defaults) {
        JsonArray allowed = new JsonArray();
        for (T value : property.getPossibleValues()) {
            allowed.add(property.getName(value));
        }
        properties.add(property.getName(), allowed);
        defaults.addProperty(property.getName(), property.getName(state.getValue(property)));
    }

    private static <T> void addRegistry(JsonObject result, HolderLookup.Provider lookup, ResourceKey<Registry<T>> key) {
        addIds(result, key.location().getPath(), lookup.lookupOrThrow(key).listElementIds().map(ResourceKey::location));
    }

    private static void addResources(JsonObject result, ResourceManager resources, String name, String directory) {
        FileToIdConverter files = FileToIdConverter.json(directory);
        addIds(result, name, files.listMatchingResources(resources).keySet().stream().map(files::fileToId));
    }

    private static void addIds(JsonObject result, String name, Stream<ResourceLocation> ids) {
        JsonArray entries = new JsonArray();
        ids.map(ResourceLocation::toString).sorted().forEach(entries::add);
        if (entries.size() == 0) {
            throw new IllegalStateException("Missing Minecraft registry or data folder for " + name);
        }
        result.add(name, entries);
    }

    private static List<ResourceLocation> sorted(Registry<?> registry) {
        return registry.keySet().stream().sorted(java.util.Comparator.comparing(ResourceLocation::toString)).toList();
    }

    private static JsonObject joins() {
        JsonObject result = new JsonObject();
        result.add("joinRefusingBlocks", matching(Block::isExceptionForConnection));
        result.add("wallPostBlocks", matching(state -> state.is(BlockTags.WALL_POST_OVERRIDE)));
        // WallBlock in 1.20.1 uses collision shape alone for side height. There is no override tag.
        result.add("wallSideBlocks", new JsonArray());
        // ChorusPlantBlock in this version connects down to end stone directly, before soil was tag-driven.
        result.add("chorusSoilBlocks", matching(state -> state.is(Blocks.END_STONE)));
        result.add("woodenFences", matching(state -> state.is(BlockTags.WOODEN_FENCES)));
        return result;
    }

    private static JsonArray matching(Predicate<BlockState> predicate) {
        JsonArray matches = new JsonArray();
        for (ResourceLocation id : sorted(BuiltInRegistries.BLOCK)) {
            if (predicate.test(BuiltInRegistries.BLOCK.get(id).defaultBlockState())) {
                matches.add(id.toString());
            }
        }
        return matches;
    }

    /** Index is the vanilla state ID. Transform entries are destination IDs in the same table. */
    private static void addTransforms(JsonObject placed) {
        JsonArray states = new JsonArray();
        JsonObject rotations = new JsonObject();
        JsonObject mirrors = new JsonObject();
        for (Rotation turn : Rotation.values()) {
            rotations.add(turn.name(), new JsonArray());
        }
        for (Mirror mirror : Mirror.values()) {
            mirrors.add(mirror.name(), new JsonArray());
        }
        for (int id = 0; id < Block.BLOCK_STATE_REGISTRY.size(); id++) {
            BlockState state = Block.stateById(id);
            if (Block.getId(state) != id) {
                throw new IllegalStateException("Unmapped vanilla state ID " + id);
            }
            states.add(BlockStateParser.serialize(state));
            for (Rotation turn : Rotation.values()) {
                rotations.getAsJsonArray(turn.name()).add(Block.getId(state.rotate(turn)));
            }
            for (Mirror mirror : Mirror.values()) {
                mirrors.getAsJsonArray(mirror.name()).add(Block.getId(state.mirror(mirror)));
            }
        }
        placed.add("states", states);
        placed.add("rotations", rotations);
        placed.add("mirrors", mirrors);
    }
}
