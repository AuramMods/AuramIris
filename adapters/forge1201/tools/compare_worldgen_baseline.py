#!/usr/bin/env python3
"""Extract or compare Overworld coverage from AuramIris schema 1 census JSON."""
import argparse
import gzip
import hashlib
import json
import zlib
from collections import defaultdict
from pathlib import Path

FORMAT = "auram-overworld-coverage-v1"
OVERWORLD = "minecraft:overworld"
GROUPS = ("placedFeatures", "inlineFeatures", "carvers", "inlineCarvers",
          "biomeEligibleStructures")


def ids(values):
    if not isinstance(values, list) or not all(isinstance(v, str) for v in values):
        raise ValueError("expected an array of identifiers")
    return set(values)


def project(census, digest):
    if type(census.get("schema")) is not int or census["schema"] != 1 or census["errors"]:
        raise ValueError("expected a complete schema 1 census with no capture errors")
    world = census["dimensions"][OVERWORLD]
    biomes = sorted(ids(world["possibleBiomes"]))
    index = {biome: i for i, biome in enumerate(biomes)}
    groups = {key: defaultdict(set) for key in GROUPS}
    for biome, i in index.items():
        settings = census["biomes"][biome]
        for field, named, inline in (("features", "placedFeatures", "inlineFeatures"),
                                     ("carvers", "carvers", "inlineCarvers")):
            for step in settings[field].values():
                for item in ids(step):
                    groups[inline if item.startswith("@") else named][item].add(i)
    for item in ids(world["biomeEligibleStructures"]):
        allowed = ids(census["structures"][item]["biomes"])
        groups["biomeEligibleStructures"][item] = {index[b] for b in allowed if b in index}

    result = {
        "format": FORMAT,
        "censusSha256": digest,
        "dimension": OVERWORLD,
        "seed": world["seed"],
        "generator": world["generator"],
        "versions": {mod: census["mods"].get(mod) for mod in ("minecraft", "forge", "auram")},
        "possibleBiomes": biomes,
        "generateStructures": world["generateStructures"],
        "possibleStructureSets": sorted(ids(world["possibleStructureSets"])),
    }
    # Common features cost a handful of exclusions instead of hundreds of indices.
    universe = set(index.values())
    for name, members in groups.items():
        result[name] = {
            item: sorted(indices) if len(indices) * 2 <= len(biomes)
            else {"except": sorted(universe - indices)}
            for item, indices in sorted(members.items())
        }
    return result


def read(path):
    data = path.read_bytes()
    if data.startswith(b"\x1f\x8b"):
        data = gzip.decompress(data)
    obj = json.loads(data)
    if "format" in obj:
        if obj["format"] != FORMAT:
            raise ValueError(f"unsupported coverage format {obj['format']!r}")
        return obj
    return project(obj, hashlib.sha256(data).hexdigest())


def write(snapshot, path):
    # One record per ID keeps diffs readable without expanding index arrays.
    lines = []
    for name, value in snapshot.items():
        if name in GROUPS and value:
            rows = [f"    {json.dumps(k)}: {json.dumps(v, separators=(',', ':'))}"
                    for k, v in value.items()]
            encoded = "{\n" + ",\n".join(rows) + "\n  }"
        elif isinstance(value, list):
            encoded = json.dumps(value, indent=2).replace("\n", "\n  ")
        else:
            encoded = json.dumps(value)
        lines.append(f"  {json.dumps(name)}: {encoded}")
    path.write_text("{\n" + ",\n".join(lines) + "\n}\n", encoding="utf-8")


def expand(snapshot):
    biomes = snapshot["possibleBiomes"]
    result = {key: dict.fromkeys(ids(snapshot[key]), frozenset())
              for key in ("possibleBiomes", "possibleStructureSets")}
    for key in GROUPS:
        members = result[key] = {}
        for item, entry in snapshot[key].items():
            complement = isinstance(entry, dict)
            indices = entry["except"] if complement else entry
            if any(type(i) is not int or not 0 <= i < len(biomes) for i in indices):
                raise ValueError(f"invalid biome index for {item}")
            names = {biomes[i] for i in indices}
            members[item] = set(biomes) - names if complement else names
    return result


def metadata_diff(before, after):
    changes = {}
    for field in ("dimension", "seed", "generator"):
        pair = [before.get(field), after.get(field)]
        if pair[0] != pair[1]:
            changes[field] = pair
    old, new = before.get("versions", {}), after.get("versions", {})
    versions = {mod: [old.get(mod), new.get(mod)] for mod in old.keys() | new.keys()
                if old.get(mod) != new.get(mod)}
    if versions:
        changes["versions"] = versions
    return changes


def compare(before, after):
    old, new = expand(before), expand(after)
    changes = {}
    metadata = metadata_diff(before, after)
    if metadata:
        changes["metadata"] = metadata
    if before["generateStructures"] != after["generateStructures"]:
        changes["generateStructures"] = [before["generateStructures"], after["generateStructures"]]
    for group, left in old.items():
        right = new[group]
        by_namespace = defaultdict(dict)
        for item in sorted(left.keys() | right.keys()):
            namespace = item.split(":", 1)[0].split("/")[-1]
            if item not in left or item not in right:
                change = "added" if item in right else "removed"
                by_namespace[namespace].setdefault(change, []).append(item)
            elif left[item] != right[item]:
                by_namespace[namespace].setdefault("biomes", {})[item] = {
                    "removed": sorted(left[item] - right[item]),
                    "added": sorted(right[item] - left[item]),
                }
        if by_namespace:
            changes[group] = by_namespace
    return changes


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        epilog="Comparison exits 0 for a match, 1 for metadata or coverage differences, "
               "2 for invalid inputs or usage.")
    parser.add_argument("input", type=Path, help="census or coverage JSON, optionally gzipped")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--build", type=Path, metavar="OUTPUT", help="write compact JSON")
    mode.add_argument("--compare", type=Path, metavar="BASELINE", help="report changes from baseline")
    args = parser.parse_args()
    try:
        snapshot = read(args.input)
        if args.build:
            write(snapshot, args.build)
            return 0
        changes = compare(read(args.compare), snapshot)
    except (OSError, EOFError, zlib.error, ValueError, KeyError, TypeError, AttributeError) as exc:
        parser.error(f"cannot process coverage input: {exc}")
    print(json.dumps(changes, indent=2, sort_keys=True))
    return int(bool(changes))


if __name__ == "__main__":
    raise SystemExit(main())
