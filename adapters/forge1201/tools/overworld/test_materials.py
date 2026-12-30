"""Run python3 -B test_materials.py overworld-4024.zip minecraft-1.20.1-client.jar.

This is a static base-name test. Forge parses and rotates the final states.
The 59 witnesses are the distinct procedural keys in the original seed 104729
chunk (0, 0) FarthestReach warnings, before material adaptation.
"""

import argparse
import hashlib
import io
import json
import struct
import tempfile
from collections import Counter
from pathlib import Path
from zipfile import ZipFile

import materials
import vertical


DIMENSION = "dimensions/overworld.json"
BLOCK_FIELDS = set("accent block button door exclude fence fluid gate pane pressurePlate "
                   "replaceableBlocks slab solid stairs surfaceReplaceableBlocks trapdoor wall".split())
GAPS = {"minecraft:trial_spawner": 93, "minecraft:vault": 44}


def inspect(value, blocks, snippets, field=None):
    if isinstance(value, dict):
        for key, child in value.items():
            if key != "blockFallbacks":
                inspect(child, blocks, snippets, key)
    elif isinstance(value, list):
        for child in value:
            inspect(child, blocks, snippets, field)
    elif isinstance(value, str):
        if value.startswith("snippet/"):
            snippets.add(value.replace("snippet/trees/", "snippet/procedural-part/trees/") + ".json")
        elif field in BLOCK_FIELDS:
            base = value.lower().partition("[")[0]
            blocks.append(base if ":" in base else "minecraft:" + base)


def palette(data):
    """Read only the block palette after the three dimensions of a V2 object."""
    stream = io.BytesIO(data)
    stream.seek(12)

    def short():
        return struct.unpack(">H", stream.read(2))[0]

    def string():
        return stream.read(short()).decode("utf-8")

    assert string() == "Iris V2 IOB;"
    return [string().partition("[")[0] for _ in range(short())]


def terminal(key, fallbacks, vanilla):
    if key == "minecraft:iron_chain":
        return "minecraft:chain"  # LegacyBlockRenames runs before dimension fallbacks.
    seen = set()
    while key not in vanilla and key in fallbacks:
        assert key not in seen, key
        seen.add(key)
        key = fallbacks[key].partition("[")[0]
    return key


def check_pack(root, before, after, vanilla):
    counts, docs = Counter(), {}
    for path in root.rglob("*.json"):
        blocks, refs = [], set()
        inspect(json.loads(path.read_bytes()), blocks, refs)
        counts.update(blocks)
        docs[path.relative_to(root).as_posix()] = (set(blocks), refs)
    for path in root.rglob("*.iob"):
        counts.update(palette(path.read_bytes()))

    def missing(keys, mapping):
        return {terminal(key, mapping, vanilla) for key in keys} - vanilla

    used = missing(counts, before)
    assert len(used) == 38
    gaps = missing(counts, after)
    assert {key: counts[key] for key in gaps} == GAPS, gaps
    assert not missing(after, after)
    extra = after.keys() - before.keys() - used
    assert extra == {"minecraft:" + stage + "_chiseled_copper"
                     for stage in ("exposed", "weathered", "oxidized")}
    for key in after.keys() - before.keys():
        target = after[key]
        assert target in vanilla and target != "minecraft:air", (key, target)
        if key.endswith(("_stairs", "_slab", "_wall", "_door", "_trapdoor")):
            assert target.endswith("_" + key.rsplit("_", 1)[1])
        if key.endswith("chiseled_copper"):
            assert target == key.replace("chiseled", "cut")
        if key.endswith("_bulb"):
            assert target == "minecraft:redstone_lamp"
    assert after["minecraft:short_grass"] == "minecraft:grass"
    print(f"{len(counts)} block IDs. Remaining gaps by authored occurrence: {GAPS}")

    recipes = Path(__file__).with_name("warned_recipes.txt").read_text(encoding="utf-8").splitlines()
    assert len(recipes) == len(set(recipes)) == 59
    for key in recipes:
        pending, visited, inputs = {key + ".json"}, set(), set()
        while pending:
            name = pending.pop()
            visited.add(name)
            blocks, references = docs[name]
            inputs.update(blocks)
            pending.update(references - visited)
        old = missing(inputs, before)
        assert old and not missing(inputs, after), key
        fixes = sorted((source, terminal(source, after, vanilla)) for source in old)
        assert all(target != "minecraft:air" for _, target in fixes), key
        print(key, *(f"{source}->{target}" for source, target in fixes))


def manifest(root):
    return {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in root.rglob("*") if p.is_file()}


def verify(source, client):
    with ZipFile(client) as mc:
        assert json.loads(mc.read("version.json"))["id"] == "1.20.1"
        vanilla = {"minecraft:" + Path(name).stem for name in mc.namelist()
                   if name.startswith("assets/minecraft/blockstates/") and name.endswith(".json")}

    with ZipFile(source) as pack:
        for run in range(2):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                pack.extractall(root)
                vertical.adapt(root)
                path = root / DIMENSION
                prior = json.loads(path.read_bytes())
                original = manifest(root)
                assert materials.adapt(root) == [DIMENSION]
                current = json.loads(path.read_bytes())
                before, after = prior.pop("blockFallbacks"), current.pop("blockFallbacks")
                assert prior == current
                assert len(before) == 179 and len(after) == 218
                assert list(after.items())[:len(before)] == list(before.items())
                assert not GAPS.keys() & after.keys()
                result = manifest(root)
                assert original.keys() == result.keys()
                assert [name for name in result if result[name] != original[name]] == [DIMENSION]
                if run == 0:
                    check_pack(root, before, after, vanilla)
                    expected = result
                else:
                    assert result == expected
                    assert vertical.adapt(root) == [] and materials.adapt(root) == []
                    assert manifest(root) == expected
                    # A hand-authored choice, with explicit properties, takes precedence.
                    custom = {"SHORT_GRASS": "minecraft:fern",
                              "minecraft:waxed_copper_bulb": "minecraft:redstone_lamp[lit=false]"}
                    path.write_text(json.dumps({"blockFallbacks": custom}), encoding="utf-8")
                    materials.adapt(root)
                    authored = json.loads(path.read_bytes())["blockFallbacks"]
                    assert custom.items() <= authored.items() and "minecraft:short_grass" not in authored

    digest = hashlib.sha256(json.dumps(expected, sort_keys=True, separators=(",", ":")).encode())
    print(f"PASS 59 recipes, 179 authored mappings preserved, 39 terminal additions.")
    print(f"PASS two pristine extractions and idempotent composition, {len(expected)} files.")
    print("Sorted path-to-SHA256 manifest digest", digest.hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("client", type=Path)
    args = parser.parse_args()
    verify(args.archive, args.client)
