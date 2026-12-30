package art.arcane.iris.auram.engine;

import art.arcane.iris.auram.AuramIris;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.entries.LootPoolEntryType;
import net.minecraft.world.level.storage.loot.entries.LootPoolSingletonContainer;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;

import java.util.function.Consumer;

/** The entry runs inside the normal death table, before Forge's global modifiers and drop event. */
final class MarkerLootEntry extends LootPoolSingletonContainer {
    private static final DeferredRegister<LootPoolEntryType> TYPES =
            DeferredRegister.create(Registries.LOOT_POOL_ENTRY_TYPE, AuramIris.MOD_ID);
    private static final RegistryObject<LootPoolEntryType> TYPE =
            TYPES.register("authored_marker", () -> new LootPoolEntryType(new Reader()));

    static void register(IEventBus bus) {
        TYPES.register(bus);
    }

    private MarkerLootEntry(int weight, int quality, LootItemCondition[] conditions, LootItemFunction[] functions) {
        super(weight, quality, conditions, functions);
    }

    @Override
    public LootPoolEntryType getType() {
        return TYPE.get();
    }

    @Override
    protected void createItemStack(Consumer<ItemStack> output, LootContext context) {
        ForgeMarkerLoot.drops(context).forEach(output);
    }

    private static final class Reader extends LootPoolSingletonContainer.Serializer<MarkerLootEntry> {
        @Override
        protected MarkerLootEntry deserialize(JsonObject json, JsonDeserializationContext context,
                                             int weight, int quality, LootItemCondition[] conditions,
                                             LootItemFunction[] functions) {
            return new MarkerLootEntry(weight, quality, conditions, functions);
        }
    }
}
