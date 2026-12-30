package art.arcane.iris.auram.halls;

import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;


/** The two 1.20.1-native proving-hall blocks and their exact registry contract. */
public final class ProvingHalls {
    public static final String MOD_ID = "irisworldgen";

    public static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, MOD_ID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITY_TYPES =
            DeferredRegister.create(ForgeRegistries.BLOCK_ENTITY_TYPES, MOD_ID);
    public static final DeferredRegister<Item> ITEMS =
            DeferredRegister.create(ForgeRegistries.ITEMS, MOD_ID);

    public enum TrialSpawnerState implements net.minecraft.util.StringRepresentable {
        WAITING_FOR_PLAYERS("waiting_for_players"),
        ACTIVE("active"),
        COOLDOWN("cooldown"),
        WAITING_FOR_REWARD_EJECTION("waiting_for_reward_ejection"),
        EJECTING_REWARD("ejecting_reward");

        private final String serialized;

        TrialSpawnerState(String serialized) {
            this.serialized = serialized;
        }

        @Override
        public String getSerializedName() {
            return serialized;
        }

        @Override
        public String toString() {
            return serialized;
        }
    }

    public enum VaultState implements net.minecraft.util.StringRepresentable {
        INACTIVE("inactive"),
        // Forge StateDefinition rejects one-value properties. Runtime promotion still starts inactive.
        ACTIVE("active");

        private final String serialized;

        VaultState(String serialized) {
            this.serialized = serialized;
        }

        @Override
        public String getSerializedName() {
            return serialized;
        }

        @Override
        public String toString() {
            return serialized;
        }
    }

    public static final EnumProperty<TrialSpawnerState> TRIAL_SPAWNER_STATE =
            EnumProperty.create("trial_spawner_state", TrialSpawnerState.class);
    public static final BooleanProperty OMINOUS = BooleanProperty.create("ominous");
    public static final EnumProperty<VaultState> VAULT_STATE =
            EnumProperty.create("vault_state", VaultState.class);
    public static final DirectionProperty FACING =
            DirectionProperty.create("facing", Direction.Plane.HORIZONTAL);

    public static final RegistryObject<Block> SPAWNER = BLOCKS.register("trial_spawner",
            () -> new HallSpawnerBlock(BlockBehaviour.Properties.of().strength(50.0F, 1200.0F)
                    .requiresCorrectToolForDrops().lightLevel(state ->
                            state.getValue(TRIAL_SPAWNER_STATE) == TrialSpawnerState.ACTIVE ? 7 : 0)));
    public static final RegistryObject<Block> VAULT = BLOCKS.register("vault",
            () -> new HallVaultBlock(BlockBehaviour.Properties.of().strength(50.0F, 1200.0F)
                    .requiresCorrectToolForDrops().lightLevel(state -> 0)));

    public static final RegistryObject<BlockEntityType<HallSpawnerEntity>> SPAWNER_TYPE = BLOCK_ENTITY_TYPES.register(
            "trial_spawner", () -> BlockEntityType.Builder.of(HallSpawnerEntity::new, SPAWNER.get()).build(null));
    public static final RegistryObject<BlockEntityType<HallVaultEntity>> VAULT_TYPE = BLOCK_ENTITY_TYPES.register(
            "vault", () -> BlockEntityType.Builder.of(HallVaultEntity::new, VAULT.get()).build(null));

    public static final RegistryObject<Item> KEY = ITEMS.register("trial_key", () -> new Item(new Item.Properties()));
    public static final RegistryObject<Item> OMINOUS_KEY = ITEMS.register("ominous_trial_key",
            () -> new Item(new Item.Properties()));

    private ProvingHalls() {
    }

    public static void register(IEventBus modBus) {
        BLOCKS.register(modBus);
        BLOCK_ENTITY_TYPES.register(modBus);
        ITEMS.register(modBus);
    }


}
