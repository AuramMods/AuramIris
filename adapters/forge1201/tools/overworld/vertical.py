"""Adapt an extracted Iris Overworld 4024 pack to Auram's vertical bounds.

All heights below are world Y unless converted with local_y(). The build
supplies a private copy. Never run this against a live world or Studio draft.
"""

import argparse
import json
from copy import deepcopy
from pathlib import Path


BOTTOM = -64
TOP = 1024  # Exclusive
WATER_TOP = 62  # Inclusive
DEEP_BOTTOM = -58
DEEP_EDGE = -14
ROLL = 6
DEEP_ROOF = DEEP_EDGE + ROLL
UPPER_FLOOR = DEEP_EDGE + 1 - ROLL
DEEP_FADES = {"city-basin": 12, "dark-depths": 10, "standard-deepdark": 11}
# Blocks below the water top at which each shallow profile's last module ends.
SHALLOW_OFFSETS = {"ice": 46, "moss": 86, "sulfur": 46}

# Envelopes include the room itself, the planner's rock margins, and the
# warped base under flooded cenotes. Preserve the original sizes and layouts.
ROOMS = {
    "broken-stair": (-55, 5),
    "sculk-cathedrals": (-54, 4),
    "sulfur-colonnades": (-45, 21),
    "crystal-faults": (-43, 21),
    "travertine-columns": (-35, 23),
    "drowned-galleries": (-34, 29),
    "lantern-grottos": (-29, 30),
    "frost-vaults": (-26, 31),
    "frozen-wave": (-24, 33),
    "forest-of-ice": (-24, 35),
    "upside-down-garden": (-18, 35),
    "last-oasis": (-14, 37),
    "stillwater-shelf": (-9, 15),
}
# Remaining galleries share the same original middle band, including all
# prismatic spires. Keep this distinct from the lower sculk and fault rooms.
MIDDLE_GALLERIES = {
    "travertine-gardens", "split-book", "fallen-colossus", "under-the-gills",
    "hollow-geode", "closing-jaws", "compass-chamber",
}

# The dungeon anchor is a first floor, not the whole structure's extent.
# Leave 16 blocks for retries, plus 8 below the city or a 32-block second
# level and 15 below the mine. Both bottom out at -53, above the lava floor.
ANCHORS = {
    "generated-silent-cities": (-29, -21),
    "generated-sunless-mines": (10, 21),
}


def local_y(world_y):
    return world_y - BOTTOM


def dimension(data):
    data["dimensionHeight"].update(min=BOTTOM, max=TOP)
    data["logicalHeight"] = TOP - BOTTOM
    data["fluidHeight"] = WATER_TOP
    data["carvingCeilingVariation"] = ROLL
    for entry in data["carving"]:
        if entry["biome"].split("/")[-1].removesuffix("-child") in DEEP_FADES:
            entry["worldYRange"].update(min=DEEP_BOTTOM, max=DEEP_EDGE)
    for room in data["subterrainFeatures"]:
        key = room["id"]
        if key in MIDDLE_GALLERIES or key.startswith("prismatic-"):
            room["worldYRange"].update(min=-35, max=27)
        elif key in ROOMS:
            low, high = ROOMS[key]
            room["worldYRange"].update(min=low, max=high)
    water = data["hydrology"]["underground"]
    water["lavaCaves"]["height"] = [-52, -43]
    water["cavePools"]["deepFluidMaxY"] = -34
    # Leave ores and deposit distributions in engine-local Y. Negative
    # distribution tails and peaks above actual terrain are intentional.


def named_shape(path, data):
    depth = data["depth"]
    if path.parent.name == "deep":
        depth.update(min=DEEP_BOTTOM, max=DEEP_ROOF)
        data["fade"] = 5
        return
    if path.as_posix() == "caves/shapes/passages/crossings.json":
        # The dimension-wide passage also crosses the deep biome boundary.
        depth["min"] = -47
        data["fade"] = 6
        return

    # Preserve distinct lower, middle and near-surface starts. These are
    # the original world-Y tiers of 4024, all below our new upper floor.
    low = depth["min"]
    if low < UPPER_FLOOR:
        if low <= -148:
            depth["min"] = UPPER_FLOOR
        elif low <= -118:
            depth["min"] = -13
        elif low <= -82:
            depth["min"] = -7
        else:
            depth["min"] = -2

    # Former low ceilings need room above even the highest rolling floor
    # (-7). Leave high ceilings, styled maxima, shape geometry and surface
    # clearance intact. Narrow both end fades where the usable span shrank.
    high = depth["max"]
    if isinstance(high, int):
        if high <= 8:
            depth["max"] = 16 if high <= -20 else 20 if high < 0 else 24
        if depth["max"] <= 24:
            data["fade"] = 5
    if path.parent.name == "sulfur" and "fluidLevel" in data:
        data["fluidLevel"] = 5


def deep_noise(noise, fade):
    # Match the named shapes up to the highest crest. The rolling roof
    # still limits each column. Retain each module's lower onset.
    noise["verticalRange"].update(min=local_y(DEEP_BOTTOM), max=local_y(DEEP_ROOF))
    for module in noise["modules"]:
        module["verticalRange"]["max"] = local_y(DEEP_ROOF)
    noise["verticalEdgeFade"] = fade


def shallow_noise(noise, offset):
    # These profiles begin 24 blocks below the water top. Their last
    # modules ended below that onset in 4024 and should remain dormant.
    noise["verticalRange"]["min"] = local_y(WATER_TOP - 24)
    noise["verticalEdgeFade"] = 6
    secondary = noise["modules"][-1]["verticalRange"]
    secondary["max"] = local_y(WATER_TOP - offset)


def region(data):
    for placement in data.get("structures", []):
        key = placement.get("placementId")
        if placement.get("anchor") == "HEIGHT_BAND" and key in ANCHORS:
            placement["minHeight"], placement["maxHeight"] = ANCHORS[key]


def adapt(root: Path):
    """Rewrite only changed JSON documents and return sorted relative paths."""
    changed = []

    def edit(path, transform):
        original = json.loads(path.read_text(encoding="utf-8"))
        data = deepcopy(original)
        transform(data)
        if data != original:
            path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            changed.append(path.relative_to(root).as_posix())

    edit(root / "dimensions/overworld.json", dimension)
    for path in sorted((root / "regions").glob("*.json")):
        edit(path, region)
    for folder in ("shapes", "fallen"):
        for path in sorted((root / "caves" / folder).rglob("*.json")):
            edit(path, lambda data: named_shape(path.relative_to(root), data))
    for family, fade in DEEP_FADES.items():
        for suffix in ("", "-child"):
            path = root / "caves/noise/biomes/carving" / (family + suffix + ".json")
            edit(path, lambda data: deep_noise(data["noise"], fade))
    for family, offset in SHALLOW_OFFSETS.items():
        path = root / "caves/noise" / family / "shallow.json"
        edit(path, lambda data: shallow_noise(data["noise"], offset))
    return sorted(changed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, help="Private extracted Overworld 4024 directory")
    for filename in adapt(parser.parse_args().root):
        print(filename)
