#!/usr/bin/env python3
"""Compare two Forge WorldgenCensus schema 1 captures, baseline first."""
import argparse
import gzip
import json
import re
import zlib
from collections import Counter, defaultdict
from pathlib import Path

OVERWORLD = "minecraft:overworld"
DIMENSION_LISTS = ("possibleBiomes", "possibleStructureSets", "biomeEligibleStructures")
ID = re.compile(r"[a-z0-9_.-]+:[a-z0-9_./-]+")

# Display examples only. No mod, biome, or amount of coverage is required.
EXAMPLES = {
    "biomes": ("minecraft:deep_dark", "minecraft:lush_caves", "minecraft:dripstone_caves",
               "quark:glimmering_weald", "ars_nouveau:archwood_forest", "biomesoplenty:redwood_forest",
               "biomesoplenty:glowing_grotto", "minecraft:end_highlands"),
    "features": ("allthemodium:allthemodium_ore", "terramity:gaianite_cluster_ore",
                 "minecraft:ore_copper_large", "quark:ore_lapis_extra", "mekanism:ore_osmium_middle",
                 "biomesoplenty:trees_redwood_forest", "biomesoplenty:glowing_grotto_vegetation"),
    "structures": ("minecraft:ancient_city", "minecraft:stronghold", "betterstrongholds:stronghold",
                   "ars_additions:arcane_library", "ae2:meteorite"),
}


def mapping(value, where):
    if not isinstance(value, dict):
        raise ValueError(f"{where}: expected an object")
    return value


def named(values, where, unkeyed):
    """Keep placeholders visible as label frequencies, never as registry identities."""
    if not isinstance(values, list):
        raise ValueError(f"{where}: expected an array")
    result = set()
    for key in values:
        if not isinstance(key, str):
            raise ValueError(f"{where}: expected string IDs")
        if key.startswith("@"):
            unkeyed[where][key] += 1
        elif ID.fullmatch(key):
            result.add(key)
        else:
            raise ValueError(f"{where}: invalid ID {key!r}")
    return result


def inventory(before, after):
    """Include a namespace even when a replacement leaves its count unchanged."""
    old, new = set(before), set(after)
    old_counts = Counter(k.split(":")[0] for k in old)
    new_counts = Counter(k.split(":")[0] for k in new)
    changed = {k.split(":")[0] for k in old ^ new}
    return {
        "before": len(old), "after": len(new),
        "removed": sorted(old - new), "new": sorted(new - old),
        "namespaceCounts": {ns: [old_counts[ns], new_counts[ns]] for ns in sorted(changed)},
    }


def changes(before, after):
    """Compare membership edges, including keys present on only one side."""
    rows = {}
    for key in before.keys() | after.keys():
        old, new = before.get(key, set()), after.get(key, set())
        if old != new:
            rows[key] = {"removed": sorted(old - new), "new": sorted(new - old)}
    return rows


def invert(rows):
    inverse = defaultdict(set)
    for key, members in rows.items():
        for member in members:
            inverse[member].add(key)
    return dict(inverse)


def memberships(before, after):
    result = inventory(before, after)
    result["byKey"] = changes(before, after)
    return result


def carriers(before, after):
    """Each key is a named feature or eligible structure. Values are possible biome IDs."""
    result = inventory(before, after)
    result["byHolder"] = changes(invert(before), invert(after))
    result["rehomed"] = sorted(key for key in before.keys() & after.keys()
                               if before[key] and after[key] and before[key].isdisjoint(after[key]))
    old = {key: next(iter(ids)) for key, ids in before.items() if len(ids) == 1}
    new = {key: next(iter(ids)) for key, ids in after.items() if len(ids) == 1}
    by_holder = defaultdict(list)
    for key, holder in sorted(new.items()):
        by_holder[holder].append(key)
    result["sole"] = {
        "before": len(old), "after": len(new),
        "lostHolder": {key: holder for key, holder in old.items() if holder not in after.get(key, ())},
        "newlySole": {key: holder for key, holder in new.items() if old.get(key) != holder},
        "afterByHolder": dict(by_holder),
    }
    return result


def describe_examples(registered, world, features, structures):
    examples = {"biomes": {}, "features": {}, "structures": {}}
    for key in EXAMPLES["biomes"]:
        if key in registered["biomes"] or key in world:
            examples["biomes"][key] = {"registered": key in registered["biomes"], "possible": key in world}
    for group, registry, rows in (("features", "placedFeatures", features),
                                  ("structures", "structures", structures)):
        for key in EXAMPLES[group]:
            if key in registered[registry] or key in rows:
                holders = rows.get(key, set())
                sample = {"registered": key in registered[registry], "inOverworldRows": key in rows,
                          "namedCarrierCount": len(holders)}
                if len(holders) <= 8:
                    sample["carriers"] = sorted(holders)
                examples[group][key] = sample
    return examples


def project(data):
    mapping(data, "census")
    if type(data.get("schema")) is not int or data["schema"] != 1:
        raise ValueError("expected WorldgenCensus schema 1")
    if mapping(data["errors"], "errors"):
        raise ValueError(f"incomplete census: capture errors at {sorted(data['errors'])[:5]}")

    mods = mapping(data.get("mods", {}), "mods")
    unkeyed = defaultdict(Counter)
    registered = {}
    for field in ("biomes", "placedFeatures", "structures", "structureSets", "biomeTags", "dimensions"):
        rows = mapping(data[field], field)
        registered[field] = named(list(rows), field, unkeyed)

    dimensions = {}
    for key in registered["dimensions"]:
        row = mapping(data["dimensions"][key], key)
        dimensions[key] = {field: named(row[field], f"{key}.{field}", unkeyed) for field in DIMENSION_LISTS}
        dimensions[key]["settings"] = {k: v for k, v in row.items()
                                       if k not in DIMENSION_LISTS and not k.endswith("Count")}

    ow = dimensions[OVERWORLD]
    possible = ow["possibleBiomes"]
    features = {}
    for biome in possible:
        settings = mapping(data["biomes"][biome], biome)
        steps = mapping(settings["features"], f"{biome}.features")
        features[biome] = set()
        for ids in steps.values():
            features[biome].update(named(ids, "overworldFeatureLabels", unkeyed))

    tags = {k: named(data["biomeTags"][k], "biomeTagMembers", unkeyed) for k in registered["biomeTags"]}
    structures = {}
    for key in registered["structures"]:
        row = mapping(data["structures"][key], key)
        structures[key] = named(row["biomes"], "structureMembers", unkeyed)
    eligible = {k: possible & structures[k] for k in ow["biomeEligibleStructures"]}
    feature_ids = invert(features)

    sets = {}
    for key in registered["structureSets"]:
        row = mapping(data["structureSets"][key], key)
        if not isinstance(row["structures"], list):
            raise ValueError(f"{key}.structures: expected an array")
        named([member["structure"] for member in row["structures"]], "structureSetMembers", unkeyed)
        sets[key] = row  # Keep order, repeated entries, weights and captured placement fields.

    return {
        "registered": registered, "dimensions": dimensions, "sets": sets,
        "tags": tags, "structures": structures, "eligible": eligible, "features": feature_ids,
        "possibleTags": {key: ids & possible for key, ids in tags.items() if ids & possible},
        "context": {
            "versions": {k: mods[k] for k in ("minecraft", "forge", "auram", "irisworldgen", "auramterrain")
                         if k in mods},
            "overworldSettings": ow["settings"],
            "unkeyedLabels": dict(unkeyed),
            "eligibleWithoutNamedOverlap": sorted(k for k, ids in eligible.items() if not ids),
            "examples": describe_examples(registered, possible, feature_ids, eligible),
        },
    }


def row_deltas(before, after):
    return {key: {"before": before.get(key), "after": after.get(key)}
            for key in before.keys() | after.keys() if before.get(key) != after.get(key)}


def dimension_deltas(before, after):
    result = {}
    for key in before.keys() | after.keys():
        left, right = before.get(key, {}), after.get(key, {})
        diff = {}
        for field in DIMENSION_LISTS:
            old, new = left.get(field, set()), right.get(field, set())
            if old != new:
                diff[field] = inventory(old, new)
        settings = row_deltas(left.get("settings", {}), right.get("settings", {}))
        if settings:
            diff["settings"] = settings
        if diff:
            result[key] = diff
    return result


def native(world):
    # Only the pack path belongs to Iris in the shared iris namespace.
    return {key for key in world["possibleBiomes"] if not key.startswith(("iris:biomes/", "irisworldgen:"))}


def compare(before, after):
    baseline, candidate = before["dimensions"][OVERWORLD], after["dimensions"][OVERWORLD]
    result = {
        "format": "auram-carriers-v1",
        "scope": "Named census membership only. No encounters, placements, starts or generator overrides measured.",
        "before": before["context"], "after": after["context"],
        "registry": {field: inventory(before["registered"][field], after["registered"][field])
                     for field in ("biomes", "placedFeatures", "structures", "structureSets")},
        "biomeTags": memberships(before["tags"], after["tags"]),
        "structureBiomes": memberships(before["structures"], after["structures"]),
        "structureSetDefinitions": row_deltas(before["sets"], after["sets"]),
        "dimensions": inventory(before["dimensions"], after["dimensions"]),
        "overworld": {
            "possibleBiomes": inventory(baseline["possibleBiomes"], candidate["possibleBiomes"]),
            "nativeBiomes": inventory(native(baseline), native(candidate)),
            "possibleStructureSets": inventory(baseline["possibleStructureSets"], candidate["possibleStructureSets"]),
            "biomeTags": memberships(before["possibleTags"], after["possibleTags"]),
            "eligibleStructures": carriers(before["eligible"], after["eligible"]),
            "features": carriers(before["features"], after["features"]),
        },
    }
    result["dimensions"]["changes"] = dimension_deltas(before["dimensions"], after["dimensions"])
    return result


def load(path):
    try:
        with path.open("rb") as source:
            if source.peek(2).startswith(b"\x1f\x8b"):
                with gzip.GzipFile(fileobj=source) as stream:
                    return project(json.load(stream))
            return project(json.load(source))
    except KeyError as exc:
        raise ValueError(f"{path}: missing census field or referenced row {exc}") from exc
    except (OSError, EOFError, zlib.error, ValueError, TypeError) as exc:
        raise ValueError(f"{path}: incomplete or invalid census ({exc})") from exc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    try:
        report = compare(load(args.baseline), load(args.candidate))
    except ValueError as exc:
        parser.error(str(exc))
    print(json.dumps(report, sort_keys=True, indent=2))


if __name__ == "__main__":
    main()
