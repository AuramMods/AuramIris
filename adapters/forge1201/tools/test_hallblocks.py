from __future__ import annotations

import json
import re
from itertools import product
from pathlib import Path

OUT = Path(__file__).resolve().parents[1]
ASSETS = Path("src/main/resources/assets/irisworldgen")
ART = OUT / ASSETS
if not ART.is_dir():
    ART = OUT.parents[1] / "hallart/out" / ASSETS
JAVA = OUT / "src/main/java/art/arcane/iris/auram"
HALLS = JAVA / "halls"
ENGINE = JAVA / "engine"


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def test_registry_contract() -> None:
    source = (HALLS / "ProvingHalls.java").read_text()
    for key in ("trial_spawner", "vault", "trial_key", "ominous_trial_key"):
        require(f'"{key}"' in source, f"missing registry key {key}")
    require("DeferredRegister<Block>" in source, "blocks are not deferred")
    require("DeferredRegister<BlockEntityType<?>>" in source, "block entities are not deferred")
    require("DeferredRegister<Item>" in source, "items are not deferred")
    require("BLOCKS.register(modBus)" in source and "BLOCK_ENTITY_TYPES.register(modBus)" in source,
            "deferred registers are not attached to the mod bus")
    require("ITEMS.register(modBus)" in source, "item register is not attached to the mod bus")
    require("BlockEntityType.Builder.of(HallSpawnerEntity::new, SPAWNER.get())" in source,
            "spawner type accepts a broad block set")
    require("BlockEntityType.Builder.of(HallVaultEntity::new, VAULT.get())" in source,
            "vault type accepts a broad block set")


def test_exact_states() -> None:
    source = (HALLS / "ProvingHalls.java").read_text()
    spawner = {"waiting_for_players", "active", "cooldown", "waiting_for_reward_ejection", "ejecting_reward"}
    for name, expected, prop in (("TrialSpawnerState", spawner, "trial_spawner_state"),
                                 ("VaultState", {"inactive", "active"}, "vault_state")):
        constants = source.split("public enum " + name, 1)[1].split(";", 1)[0]
        values = re.findall(r'([A-Z_]+)\("([a-z_]+)"\)', constants)
        # Forge 47.4.10 StateDefinition.Builder.validateProperty rejects <= 1 possible values.
        require(len(values) > 1 and len(values) == len(expected)
                and set(values) == {(value.upper(), value) for value in expected},
                f"{name} must have exactly {expected}, got {values}")
        require(f'EnumProperty.create("{prop}", {name}.class)' in source, f"wrong binding for {prop}")
    require('BooleanProperty.create("ominous")' in source, "missing tier property")
    require('DirectionProperty.create("facing", Direction.Plane.HORIZONTAL)' in source,
            "vault facing is not horizontal")
    for block, props in (("HallSpawnerBlock", {"TRIAL_SPAWNER_STATE", "OMINOUS"}),
                         ("HallVaultBlock", {"VAULT_STATE", "OMINOUS", "FACING"})):
        code = (HALLS / (block + ".java")).read_text()
        arguments = re.findall(r"builder\.add\(([^)]*)\)", code)
        actual = [arg.strip() for group in arguments for arg in group.split(",")]
        require(len(actual) == len(props) and set(actual) == {"ProvingHalls." + p for p in props},
                f"{block} has wrong property count or names: {actual}")

    def matches(value, expression):
        allowed = expression.removeprefix("!").split("|")
        return (value in allowed) != expression.startswith("!")

    parts = json.loads((ART / "blockstates/trial_spawner.json").read_text())["multipart"]
    for tier, phase in product(("false", "true"), spawner):
        choices = [part for part in parts if part["when"]["ominous"] == tier
                   and matches(phase, part["when"]["trial_spawner_state"])]
        require(len(choices) == 1, f"expected one spawner model for {tier}, {phase}")
    vault = json.loads((ART / "blockstates/vault.json").read_text())["variants"]
    require(len(vault) == 8, "vault art must cover four facings and two ominous flags")
    for tier, facing, phase in product(("false", "true"), ("north", "east", "south", "west"),
                                       ("inactive", "active")):
        state = {"ominous": tier, "facing": facing, "vault_state": phase}
        choices = [key for key in vault if all(state[k] == v for k, v in
                   (term.split("=") for term in key.split(",")))]
        require(len(choices) == 1 and "vault_state" not in choices[0], f"wrong model for {state}")


def test_block_behaviour() -> None:
    spawner = (HALLS / "HallSpawnerBlock.java").read_text()
    vault = (HALLS / "HallVaultBlock.java").read_text()
    require("level.isClientSide" in spawner and "level.isClientSide" in vault,
            "ticker or use path is not server-only")
    for name, source in (("HallSpawnerBlock", spawner), ("HallVaultBlock", vault)):
        require("import net.minecraft.world.level.block.Block;" in source,
                f"{name} lacks the mapped Block import required by StateDefinition.Builder<Block, BlockState>")
        require("StateDefinition.Builder<Block, BlockState>" in source,
                f"{name} does not use the mapped two-parameter StateDefinition.Builder signature")
    require("HallSpawnerEntity::tick" in spawner,
            "spawner ticker is not bound to the matching entity")
    require("context.getHorizontalDirection().getOpposite()" in vault,
            "vault placement does not face the placing player")
    require("rotation.rotate(state.getValue(ProvingHalls.FACING))" in vault,
            "vault rotation is not preserved")
    require("mirror.getRotation(state.getValue(ProvingHalls.FACING))" in vault,
            "vault mirror is not preserved")
    require("return vault.unlock(player, hand)" in vault, "vault interaction does not delegate to the entity")
    require("if (level.isClientSide) return InteractionResult.SUCCESS" not in vault,
            "client consumes wrong-hand interactions before offhand fallback")
    require("state.getValue(ProvingHalls.OMINOUS)" in vault,
            "client prediction does not read the actual vault tier")
    require("? ProvingHalls.OMINOUS_KEY.get() : ProvingHalls.KEY.get()" in vault,
            "client key mapping differs from server unlock")
    require("player.getItemInHand(hand).is(expected)" in vault,
            "client prediction ignores the requested hand")
    require("? InteractionResult.SUCCESS : InteractionResult.PASS" in vault,
            "client must pass a wrong hand through to the other hand")
    require("getTicker(" not in vault and "HallVaultEntity::tick" not in vault,
            "interaction-only vault must have no ticker")


def test_stamp_authorization() -> None:
    source = (ENGINE / "ForgeGeneratedEntity.java").read_text()
    require('"irisworldgen:trial_spawner".equals(blockId)' in source,
            "trial spawner block authorization missing")
    require('"irisworldgen:vault".equals(blockId)' in source, "vault block authorization missing")
    require('"irisworldgen:trial_spawner".equals(entityId)' in source,
            "trial spawner entity authorization missing")
    require('"irisworldgen:vault".equals(entityId)' in source, "vault entity authorization missing")
    require("isAuthorizedHallPair" in source and "type.isValid(state)" in source,
            "stamp does not validate the exact registered pair")
    require('if (!"minecraft".equals(block.getNamespace())) return;' in source,
            "unrelated namespaces are not rejected")
    require("authorizedHallEntity" in source and "pristineEntity" in source and "owns(entity, pos)" in source,
            "hall stamp receipt/pristine guard is incomplete")
    # The only accepted non-vanilla pairs must remain the two original Iris IDs.
    pairs = set(re.findall(r'"(irisworldgen:[^"]+)"\.equals\((?:block|entity)Id\)', source))
    require(pairs <= {"irisworldgen:trial_spawner", "irisworldgen:vault"},
            f"stamp authorization widened: {sorted(pairs)}")


def test_tile_callback_guard() -> None:
    source = (ENGINE / "ForgeTileLootCallbacks.java").read_text()
    require("ForgeGeneratedEntity.isAuthorizedHallPair" in source,
            "tile callback does not validate the registered type pair")
    require("ForgeGeneratedEntity.authorizedHallEntity(entity, pos)" in source,
            "tile callback does not validate generated receipt and pristine entity")
    require("!payload.contains(\"id\")" in source and "!expectedId.equals(payloadId)" in source,
            "hall payload ID is not exact")
    require("payload.remove(\"ForgeData\")" in source and "payload.remove(\"ForgeCaps\")" in source,
            "tile callback does not protect provenance/capabilities")
    for marker in ("private static ServerLevel liveLevel", "ForgeGeneratedEntity.lootTarget", "bindingHooks()"):
        require(marker in source, f"worldhooks marker lost: {marker}")


def test_integration_registration() -> None:
    source = (JAVA / "AuramIris.java").read_text()
    require("ProvingHalls.register(modBus);" in source, "AuramIris does not register proving halls")
    require("ProvingHalls.register(modBus);" in source.split("WorldgenCensus.register();")[0],
            "hall registration occurs after runtime-only registration")


if __name__ == "__main__":
    for name, function in sorted(globals().items()):
        if name.startswith("test_"):
            function()
            print(f"PASS {name}")
