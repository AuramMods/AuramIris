package art.arcane.iris.auram.engine;

import art.arcane.iris.generation.block.TileData;
import art.arcane.iris.spi.PlatformRegistries;
import art.arcane.volmlib.util.collection.KMap;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Map;

/** The two UTF fields written by TileData.toBinary for object and mantle tiles. */
record ForgeTileReader(PlatformRegistries registries) implements TileData.TileReader {
    private static final Gson JSON = new GsonBuilder()
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();
    private static final TypeToken<KMap<String, Object>> PROPERTIES = new TypeToken<>() {};

    @Override
    public TileData read(DataInputStream input) throws IOException {
        String key = input.readUTF();
        String payload = input.readUTF();
        KMap<String, Object> properties;
        try {
            properties = JSON.fromJson(payload, PROPERTIES.getType());
        } catch (JsonParseException invalid) {
            throw new IOException("Invalid tile properties for " + key, invalid);
        }
        if (properties == null) throw new IOException("Invalid tile record for " + key);

        // Keep an unavailable mod's key intact so an editor round trip can restore it.
        var block = registries.blockOrNull(key);
        if (block != null && ForgeGeneratedEntity.isHallBlock(key) && key.equals(block.materialKey())) {
            restoreHallId(key, properties);
        }
        return new TileData(block == null ? key : block.materialKey(), properties);
    }

    // Studio stores the material separately and omits the root ID from both JSON and typed SNBT.
    // The generated-tile callback consumes the JSON fields directly and requires the complete ID.
    private static void restoreHallId(String key, Map<String, Object> properties) throws IOException {
        if (properties.containsKey("id") && !key.equals(properties.get("id"))) {
            throw new IOException("Mismatched tile ID for " + key);
        }
        if (!(properties.get("nbt") instanceof String text)) return;
        CompoundTag typed;
        try {
            typed = TagParser.parseTag(text);
        } catch (CommandSyntaxException malformed) {
            throw new IOException("Invalid typed tile data for " + key, malformed);
        }
        if (typed.contains("id") && !key.equals(typed.getString("id"))) {
            throw new IOException("Mismatched typed tile ID for " + key);
        }
        if (properties.containsKey("id")) return;
        boolean configured = key.equals("irisworldgen:vault")
                ? hasCompound(properties, typed, "config")
                : hasCompound(properties, typed, "normal_config") && hasCompound(properties, typed, "ominous_config");
        if (configured) properties.put("id", key);
    }

    private static boolean hasCompound(Map<String, Object> properties, CompoundTag typed, String field) {
        return properties.get(field) instanceof Map<?, ?> && typed.contains(field, Tag.TAG_COMPOUND);
    }
}
