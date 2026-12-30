"""Bind Overworld 4024's Proving Halls to the Forge 1.20.1 encounter and loot."""

import json
from pathlib import Path


BLOCKS = {
    "minecraft:trial_spawner": "irisworldgen:trial_spawner",
    "minecraft:vault": "irisworldgen:vault",
}
TABLE = "irisworldgen:proving_halls/"
POT = "minecraft:pots/trial_chambers/corridor"
FIXTURE_TABLES = {
    **{"minecraft:chests/trial_chambers/" + name: TABLE + name
       for name in ("corridor", "entrance", "intersection", "intersection_barrel", "supply")},
    "minecraft:dispensers/trial_chambers/chamber": TABLE + "dispenser_chamber",
    "minecraft:dispensers/trial_chambers/corridor": TABLE + "dispenser_corridor",
    POT: TABLE + "pot_corridor",
}
KEYS = {"trial_key": "irisworldgen:trial_key", "ominous_trial_key": "irisworldgen:ominous_trial_key"}
# Preserve the original roll order, rarity, stack sizes, durability and enchantment ranges.
HALL_ITEMS = {
    **KEYS,
    "wind_charge": "fire_charge",
    "breeze_rod": "blaze_rod",
    "tuff_bricks": "deepslate_bricks",
    "copper_bulb": "redstone_lamp",
    "copper_lantern": "lantern",
    "copper_pickaxe": "iron_pickaxe",
    "copper_chestplate": "chainmail_chestplate",
    "ominous_bottle": "honey_bottle",
    "heavy_core": "netherite_scrap",
    "mace": "trident",
    "bolt_armor_trim_smithing_template": "sentry_armor_trim_smithing_template",
    "flow_armor_trim_smithing_template": "tide_armor_trim_smithing_template",
    "flow_banner_pattern": "globe_banner_pattern",
    "guster_banner_pattern": "creeper_banner_pattern",
    "music_disc_creator_music_box": "music_disc_chirp",
}
ENCHANTMENTS = {"wind_burst": "knockback", "density": "sharpness"}


def _fixtures(node):
    # A drawing can be nested under choices and child parts. Only descend to
    # fixture records, never interpret a sign, marker or wave as a table name.
    if isinstance(node, list):
        for child in node:
            _fixtures(child)
    elif isinstance(node, dict):
        for field, child in node.items():
            if field != "fixture":
                _fixtures(child)
            elif isinstance(child, dict) and isinstance(child.get("loot"), list):
                loot = child["loot"]
                if child.get("block") == "minecraft:decorated_pot" and POT in loot:
                    # 1.20.1 pots aren't containers. Preserve the separate small loot roll.
                    child["block"] = "minecraft:barrel[facing=up]"
                child["loot"] = [FIXTURE_TABLES.get(key, key) for key in loot]


def _tiles(edit):
    for entry in edit["replace"]["palette"]:
        block = entry["block"]
        tile = entry["tileData"]
        tile["id"] = BLOCKS[block]
        # HallSpawnerEntity interprets the original equipment, mob and payout
        # selectors directly. Its two configs must survive intact.
        if block == "minecraft:vault":
            ominous = entry["data"]["ominous"]
            key = "ominous_trial_key" if ominous else "trial_key"
            reward = "reward_ominous" if ominous else "reward"
            config = tile["config"]
            config["key_item"]["id"] = KEYS[key]
            config["loot_table"] = TABLE + reward


def _loot(data, items, enchantments):
    for entry in data["loot"]:
        if entry["type"] in items:
            entry["type"] = items[entry["type"]]
        for enchant in entry.get("enchantments", []):
            if enchant["enchantment"] in enchantments:
                enchant["enchantment"] = enchantments[enchant["enchantment"]]


def adapt(root: Path) -> list[str]:
    """Adapt a private 4024 extraction after materials and ecology."""
    changed = []

    def patch(path, transform, *args):
        raw = path.read_bytes()
        data = json.loads(raw)
        transform(data, *args)
        if data != json.loads(raw):
            path.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
            changed.append(path.relative_to(root).as_posix())

    # Bare fallbacks keep every declared selector, rotation and facing, even on
    # the find side of exact edits. Both targets require actual registered blocks.
    patch(root / "dimensions/overworld.json", lambda data: data["blockFallbacks"].update(BLOCKS))
    for glob in ("structures/generated/proving-halls/*.json", "procedural/deep/proving-halls/*.json",
                 "snippet/procedural-furniture/deep/proving-*.json"):
        for path in root.glob(glob):
            patch(path, _fixtures)
    for path in root.glob("snippet/object-block-replacer/proving-halls/*.json"):
        patch(path, _tiles)
    for name in ("proving-halls", "proving-halls-hoard"):
        patch(root / f"loot/deep/{name}.json", _loot, HALL_ITEMS, ENCHANTMENTS)
    # This shared table also awards keys. Leave unrelated treasure alone.
    patch(root / "loot/global-treasure.json", _loot, KEYS, {})
    return sorted(changed)
