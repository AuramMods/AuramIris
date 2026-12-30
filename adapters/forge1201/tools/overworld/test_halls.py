"""Checks for test_bundle.py against the pinned release, adapted tree and mod resources."""

import json
from collections import Counter
from pathlib import Path
from zipfile import ZipFile

if __package__:
    from . import halls
else:
    import halls


RESOURCES = Path(__file__).resolve().parents[2] / "src/main/resources/data/irisworldgen/loot_tables"
SPAWNER = "minecraft:trial_spawner"
VAULT = "minecraft:vault"
PHASES = {"waiting_for_players", "active", "cooldown", "waiting_for_reward_ejection", "ejecting_reward"}
DROPS = {"corridor": 23, "entrance": 14, "intersection": 4, "intersection_barrel": 19, "supply": 17,
         "dispenser_chamber": 2, "dispenser_corridor": 4, "pot_corridor": 48}


def walk(value):
    yield value
    if isinstance(value, (list, dict)):
        for child in value.values() if isinstance(value, dict) else value:
            yield from walk(child)


def reachable(root, layout):
    # Start at actual placement entries. Counting every file under a folder would
    # also count disconnected recipes and unused wave configurations.
    pending = {"structures/" + layout + ".json"}
    docs = {}
    while pending:
        name = pending.pop()
        data = json.loads((root / name).read_bytes())
        docs[name] = data
        for value in walk(data):
            if isinstance(value, str) and value.startswith(("snippet/", "procedural/")):
                if value + ".json" not in docs:
                    pending.add(value + ".json")
    return docs


def check_markers(layout, docs):
    edits = [docs[key + ".json"] for key in docs["structures/" + layout + ".json"]["edit"]]
    assert len(edits) == 7 and all(e["exact"] and len(e["find"]) == 1 for e in edits)
    matched = set()
    for doc in docs.values():
        for obj in walk(doc):
            if not isinstance(obj, dict) or "drawing" not in obj:
                continue
            drawing = obj["drawing"]
            for letter in drawing["legend"]:
                state = letter.get("fixture", {}).get("block", "")
                block, _, props = state.partition("[")
                if block not in (SPAWNER, VAULT):
                    continue
                assert any(letter["symbol"] in row for layer in drawing["layers"] for row in layer.get("rows", []))
                actual = dict(pair.split("=") for pair in props.removesuffix("]").split(","))
                if block == SPAWNER:
                    assert actual["trial_spawner_state"] in PHASES and actual["ominous"] == "false"
                else:
                    assert actual["facing"] in {"north", "south", "west", "east"}
                    assert actual["vault_state"] == "inactive" and actual["ominous"] in {"true", "false"}
                matches = []
                for index, edit in enumerate(edits):
                    find = edit["find"][0]
                    if find["block"] == block and all(actual[k] == str(v).lower() for k, v in find["data"].items()):
                        matches.append(index)
                assert len(matches) == 1, (layout, state, matches)
                matched.update(matches)
    assert matched == set(range(7)), layout


def check_tiles(source, docs):
    counts = Counter()
    for name, edit in docs.items():
        if not name.startswith("snippet/object-block-replacer/"):
            continue
        expected = json.loads(source.read(name))
        for row in expected["replace"]["palette"]:
            block = row["block"]
            counts[block] += 1
            if block == SPAWNER:
                assert row["data"] == {"ominous": False, "trial_spawner_state": "waiting_for_players"}
                row["tileData"]["id"] = "irisworldgen:trial_spawner"
            else:
                assert block == VAULT
                ominous = name.endswith("/ominous-vault.json")
                assert edit["find"][0]["data"] == row["data"] == {"ominous": ominous}
                row["tileData"] = {
                    "id": "irisworldgen:vault",
                    "config": {
                        "key_item": {"id": "irisworldgen:" + ("ominous_" if ominous else "") + "trial_key", "count": 1},
                        "loot_table": "irisworldgen:proving_halls/reward" + ("_ominous" if ominous else ""),
                    },
                }
        # Compare JSON types as well, particularly count=1 versus true. Includes
        # all mob IDs, weights, fields, find properties, both configs and order.
        assert json.dumps(edit, sort_keys=True) == json.dumps(expected, sort_keys=True), name
    assert counts == {SPAWNER: 19, VAULT: 2}


def check_tables(root, source, docs, registry):
    tables = Counter()
    for name, doc in docs.items():
        if name.startswith("snippet/object-block-replacer/"):
            continue
        original = json.loads(source.read(name))
        for node in walk(original):
            if not isinstance(node, dict) or "fixture" not in node:
                continue
            fixture = node["fixture"]
            for i, key in enumerate(fixture.get("loot", [])):
                if ":" in key:
                    kind, leaf = key.removeprefix("minecraft:").split("/trial_chambers/")
                    prefix = {"chests": "", "dispensers": "dispenser_", "pots": "pot_"}[kind]
                    if kind == "pots":
                        assert fixture["block"] == "minecraft:decorated_pot"
                        fixture["block"] = "minecraft:barrel[facing=up]"
                    key = "irisworldgen:proving_halls/" + prefix + leaf
                    fixture["loot"][i] = key
                tables[key] += 1
        assert original == doc, name
    assert tables == {"deep/proving-halls": 15, "deep/proving-halls-hoard": 1,
                      **{"irisworldgen:proving_halls/" + k: n for k, n in DROPS.items()}}

    for name in (*DROPS, "reward", "reward_ominous"):
        data = json.loads((RESOURCES / "proving_halls" / (name + ".json")).read_bytes())
        assert data["type"] == "minecraft:chest" and data["pools"]
        for pool in data["pools"]:
            assert pool["rolls"] >= 1 and pool["entries"]
            for entry in pool["entries"]:
                assert entry["type"] == "minecraft:item" and entry.get("weight", 1) >= 1
                if registry:
                    assert entry["name"] in registry["item"], entry
                if name.startswith("dispenser_"):
                    assert entry["name"] in ("minecraft:arrow", "minecraft:spectral_arrow")

    keys = Counter()
    for name in ("deep/proving-halls", "deep/proving-halls-hoard", "global-treasure"):
        path = "loot/" + name + ".json"
        expected = json.loads(source.read(path))
        for row in expected["loot"]:
            item = row["type"]
            if item in ("trial_key", "ominous_trial_key"):
                row["type"] = "irisworldgen:" + item
                keys[item] += 1
            elif name != "global-treasure":
                row["type"] = halls.HALL_ITEMS.get(item, item)
                for enchant in row.get("enchantments", []):
                    old = enchant["enchantment"]
                    enchant["enchantment"] = halls.ENCHANTMENTS.get(old, old)
                    if registry:
                        assert "minecraft:" + enchant["enchantment"] in registry["enchantment"]
                if registry:
                    assert "minecraft:" + row["type"] in registry["item"], row
        assert json.loads((root / path).read_bytes()) == expected
    assert keys == {"trial_key": 3, "ominous_trial_key": 2}


def verify(root, source, registries):
    registry = json.loads(registries.read_bytes()) if registries else None
    dimension = json.loads((root / "dimensions/overworld.json").read_bytes())
    fallbacks = dimension["blockFallbacks"]
    assert fallbacks[SPAWNER] == "irisworldgen:trial_spawner" and fallbacks[VAULT] == "irisworldgen:vault"
    placements = ["regions/" + key for key in dimension["regions"]] + ["biomes/tundra/redwood-forest"]
    assert len(placements) == 14
    layouts = set()
    for path in placements:
        data = json.loads((root / (path + ".json")).read_bytes())
        placement, = [p for p in data["structures"] if p.get("placementId") == "generated-proving-halls"]
        assert placement["structures"] and placement["distribution"] == "RANDOM_SPREAD"
        assert (placement["spacing"], placement["separation"], placement["salt"]) == (69, 30, 7351)
        layouts.update(placement["structures"])
    assert layouts == {"generated/proving-halls/" + kind + "-proving-halls"
                       for kind in ("copper", "frosted", "overgrown", "sunken")}
    docs = {}
    for layout in sorted(layouts):
        linked = reachable(root, layout)
        check_markers(layout, linked)
        docs.update(linked)
    assert Counter(name.split("/")[0] for name in docs) == {"structures": 4, "procedural": 12, "snippet": 41}
    with ZipFile(source) as archive:
        check_tiles(archive, docs)
        check_tables(root, archive, docs, registry)
    assert halls.adapt(root) == []
    print("PASS 4 linked layouts, 7 drawn selectors each, 19 unchanged waves, 2 vault pairs, "
          "8 fixture tables, 2 rewards, 5 key rolls and idempotence.")
