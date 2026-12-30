"""Run python3 -B test_ecology.py path/to/overworld-4024.zip."""

import argparse
import json
import tempfile
from collections import Counter
from pathlib import Path
from zipfile import ZipFile

if __package__:
    from . import ecology
else:
    import ecology


def write(root, name, data):
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data), encoding="utf-8")
    return path


def test_scope_and_collisions():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        custom = {
            "spawns": [{"type": "minecraft:" + mob, "weight": weight} for weight, mob in
                       enumerate(("skeleton", "bogged", "parched"), 1)] + [{"type": "other:bogged"}],
            "ambientParticle": {"particle": "minecraft:firefly", "rarity": 50},
        }
        biome = write(root, "biomes/fixture.json", {
            "customDerivitives": [{"id": "other"}, custom],
            "palette": [{"block": "minecraft:pale_oak_leaves"}],
        })
        fixture = {"block": "minecraft:spawner", "spawner": "minecraft:bogged"}
        recipe = {"parts": ["snippet/part", {"blocks": [{"fixture": fixture}]}]}
        untouched = [
            write(root, "procedural/proving-halls/room.json", recipe),
            write(root, "procedural/other.json", {"parts": [{"blocks": [
                {"fixture": dict(fixture, block="minecraft:trial_spawner")},
                {"fixture": "snippet/fixture"}, {"spawner": "minecraft:bogged"}]}]}),
            write(root, "entities/other.json", {"type": "other:parched", "helmet": {"type": "minecraft:bogged"}}),
            write(root, "loot/test.json", {"type": "minecraft:parched"}),
        ]
        originals = [p.read_bytes() for p in untouched]
        assert ecology.adapt(root) == ["biomes/fixture.json"]
        result = json.loads(biome.read_bytes())
        custom["spawns"][1]["type"] = custom["spawns"][2]["type"] = "minecraft:skeleton"
        custom["ambientParticle"]["particle"] = "minecraft:spore_blossom_air"
        assert result["customDerivitives"] == [{"id": "other"}, custom]
        assert result["palette"] == [{"block": "minecraft:pale_oak_leaves"}]
        assert [p.read_bytes() for p in untouched] == originals
        assert ecology.adapt(root) == []


def differences(before, after, path=""):
    """Compare the whole document, including list order, key sets and value types."""
    assert type(before) is type(after), path
    if isinstance(before, dict):
        assert before.keys() == after.keys(), path
        for key in before:
            yield from differences(before[key], after[key], path + "." + key)
    elif isinstance(before, list):
        assert len(before) == len(after), path
        for old, new in zip(before, after):
            yield from differences(old, new, path + "[]")
    elif before != after:
        yield path, before, after


def check_pack(source):
    with tempfile.TemporaryDirectory() as tmp, ZipFile(source) as archive:
        root = Path(tmp)
        archive.extractall(root)
        changed = ecology.adapt(root)
        actual = []
        edits = Counter()
        spawn_rows = skeletons = 0
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            before = archive.read(entry)
            after = (root / name).read_bytes()
            folder = name.split("/")[0]
            if folder == "biomes" and name.endswith(".json"):
                for custom in json.loads(after).get("customDerivitives", []):
                    mobs = [row["type"] for row in custom.get("spawns", [])]
                    spawn_rows += len(mobs)
                    skeletons += mobs.count("minecraft:skeleton")
                    assert mobs.count("minecraft:skeleton") <= 1, name
                    assert not {"minecraft:bogged", "minecraft:parched"}.intersection(mobs), name
            if before == after:
                continue
            assert "proving-halls" not in name, name
            actual.append(name)
            for field, old, new in differences(json.loads(before), json.loads(after)):
                edits[folder + field, old, new] += 1
                print(name, field, old, "->", new)
        assert sorted(actual) == changed and len(changed) == 24
        assert (spawn_rows, skeletons) == (112, 17)
        spawn = "biomes.customDerivitives[].spawns[].type"
        ambient = "biomes.customDerivitives[].ambientParticle.particle"
        skeleton = "minecraft:skeleton"
        bogged = "minecraft:bogged"
        parched = "minecraft:parched"
        assert edits == {
            (spawn, bogged, skeleton): 11,
            (spawn, parched, skeleton): 1,
            (ambient, "minecraft:firefly", "minecraft:spore_blossom_air"): 1,
            (ambient, "minecraft:pale_oak_leaves", "minecraft:ash"): 1,
            ("entities.type", bogged, skeleton): 3,
            ("entities.type", parched, skeleton): 2,
            ("procedural.parts[].blocks[].fixture.spawner", bogged, skeleton): 3,
            ("structures.layout.dungeon.contents[].furniture[].blocks[].fixture.spawner", bogged, skeleton): 2,
        }, edits
        assert ecology.adapt(root) == []
        print("PASS 24 files, 24 typed changes, 112 spawn rows, 17 skeleton rows, no collisions")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    test_scope_and_collisions()
    check_pack(args.source)
