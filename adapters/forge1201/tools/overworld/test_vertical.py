"""Run with python3 test_vertical.py /path/to/overworld-4024.zip [--paths]."""

import argparse
import hashlib
import json
import math
import tempfile
import zipfile
from collections import Counter
from pathlib import Path

from vertical import adapt


# This fixture is the unmodified upstream release. Test against independent
# expected world bounds, including a dry, flat ground witness at water grade.
SHA256 = "e3001b2d516a16c916becd1d056c53d300799b58589494cef821987be30c3fa1"
BOTTOM, TOP, GROUND = -64, 1024, 62


def read(path):
    return json.loads(path.read_bytes())


def changed_fields(before, after, key=""):
    if isinstance(before, dict):
        assert before.keys() == after.keys(), key
        for name, value in before.items():
            yield from changed_fields(value, after[name], f"{key}.{name}" if key else name)
    elif isinstance(before, list):
        assert len(before) == len(after), key
        for a, b in zip(before, after):
            yield from changed_fields(a, b, key)
    elif before != after:
        yield key


def check_changes(archive, root, changed):
    allowed = {
        "dimensions": {
            "dimensionHeight.min", "dimensionHeight.max", "logicalHeight", "fluidHeight",
            "carvingCeilingVariation", "carving.worldYRange.min", "carving.worldYRange.max",
            "subterrainFeatures.worldYRange.min", "subterrainFeatures.worldYRange.max",
            "hydrology.underground.lavaCaves.height", "hydrology.underground.cavePools.deepFluidMaxY",
        },
        "regions": {"structures.minHeight", "structures.maxHeight"},
        "caves": {
            "depth.min", "depth.max", "fade", "fluidLevel", "noise.verticalRange.min",
            "noise.verticalRange.max", "noise.modules.verticalRange.max", "noise.verticalEdgeFade",
        },
    }
    assert Counter(p.split("/")[0] for p in changed) == {"dimensions": 1, "regions": 13, "caves": 119}
    for path in changed:
        old, new = json.loads(archive.read(path)), read(root / path)
        fields = set(changed_fields(old, new))
        assert fields and fields <= allowed[path.split("/")[0]], (path, fields)
        if path.startswith("regions/"):
            for a, b in zip(old["structures"], new["structures"]):
                if a != b:
                    assert a["anchor"] == "HEIGHT_BAND"
                    assert a["placementId"] in ("generated-silent-cities", "generated-sunless-mines")


def check_bands(root, dimension):
    assert dimension["dimensionHeight"] == {"min": BOTTOM, "max": TOP}
    assert dimension["logicalHeight"] == TOP - BOTTOM
    assert dimension["fluidHeight"] == GROUND
    assert dimension.get("caveLavaHeight", 8) == 8
    water = dimension["hydrology"]["underground"]
    low, high = water["lavaCaves"]["height"]
    assert BOTTOM + 8 < low < high < water["cavePools"]["deepFluidMaxY"] < -20
    assert high + 30 < 5  # LavaCavePlanner read headroom below the sulfur pockets.
    assert dimension["ores"][0]["range"] == {"min": 0, "max": 0}
    deposits = list((root / "snippet/deposit").rglob("*.json"))
    assert len(deposits) == 49
    for path in deposits:
        deposit = read(path)
        # Only the support must intersect the world. Never clip the distribution.
        assert max(0, deposit["minHeight"]) <= min(TOP - BOTTOM - 1, deposit["maxHeight"]), path

    counts = []
    for room in dimension["subterrainFeatures"]:
        # SubterrainPlanner.create and Definition.baseDepth, including both
        # rock margins and the extra base below the floor of a wet cenote.
        height, family = room["height"], room["family"]
        base = 0
        if family not in ("TECTONIC_FAULT", "GALLERY") and room["fluidDepth"]:
            base = math.ceil(min(24, room["radius"] * 0.45) * room["shapeWarp"])
        chimney = room["chimneyHeight"] if family == "LAVA_TUBE" else 0
        band = room["worldYRange"]
        assert BOTTOM + 8 < band["min"] < band["max"] <= GROUND - 24
        first = band["min"] + height // 2 + 3 + base
        last = band["max"] - (height - height // 2) - 3 - chimney
        assert last - first + 1 >= 10, room["id"]
        if room["id"] in ("broken-stair", "sculk-cathedrals"):
            assert -58 <= first <= last <= -20
        counts.append(last - first + 1)
    assert len(counts) == 35
    print(f"35 subterrain rooms, {min(counts)}..{max(counts)} valid centers each. 49 deposits overlap local Y.")


def check_caves(root, dimension):
    assert dimension["carvingCeilingVariation"] == 6
    deep_shapes = set()
    for entry in dimension["carving"]:
        assert entry["enabled"] and entry["worldYRange"] == {"min": -58, "max": -14}
        host = read(root / "biomes" / (entry["biome"] + ".json"))
        profile, shape = host["caves"]
        deep_shapes.add(shape)
        assert GROUND - host["caveMinDepthBelowSurface"] >= -8
        noise = read(root / "caves" / (profile + ".json"))["noise"]
        assert noise["verticalRange"] == {"min": 6, "max": 56}
        fade = noise["verticalEdgeFade"]
        for module in noise["modules"]:
            band = module["verticalRange"]
            assert band["max"] + BOTTOM == -8
            # Even at the low edge of the rolling roof, each module has
            # a usable interval between the profile fades.
            assert -20 - BOTTOM - fade - max(6 + fade, band["min"]) + 1 >= 12
    assert len(deep_shapes) == 6
    for family in ("ice", "moss", "sulfur"):
        noise = read(root / f"caves/noise/{family}/shallow.json")["noise"]
        start = noise["verticalRange"]["min"]
        assert BOTTOM + start == GROUND - 24
        assert noise["modules"][-1]["verticalRange"]["max"] < start
        cover = max(14, noise["surfaceClearance"])
        assert BOTTOM + start + noise["verticalEdgeFade"] <= GROUND - cover - 4

    widths = []
    for folder in ("shapes", "fallen"):
        for path in (root / "caves" / folder).rglob("*.json"):
            shape = read(path)
            key = path.relative_to(root / "caves").with_suffix("").as_posix()
            depth = shape["depth"]
            high = depth["max"]
            if isinstance(high, dict):
                high = high["min"]  # Lowest possible styled ceiling.
            assert BOTTOM <= depth["min"] < high < TOP, path
            deep = key in deep_shapes
            if deep:
                assert depth == {"min": -58, "max": -8}
            tunnel = shape.get("tunnel", {})
            height = tunnel.get("height", tunnel.get("width", 0))
            if isinstance(height, dict):
                height = height["max"]
            # CaveLimits with both end fades and surface clearance. Use
            # worst rolling extrema without credit for the two-block overlap.
            bands = [(-58, -20)] if deep else [(-7, TOP - 1)]
            if key == "shapes/passages/crossings":
                bands.append((-58, -20))
            for floor, roof in bands:
                start = max(depth["min"], floor) + shape["fade"]
                end = min(min(high, roof) - shape["fade"],
                          GROUND - shape["surfaceClearance"] - shape["ceilingFade"])
                width = end - start + 1
                assert width >= max(12, height + 2), (path, width, height)
                if "fluidLevel" in shape:
                    assert start <= shape["fluidLevel"] <= min(end, GROUND - shape["fluidMinDepthBelowSurface"])
                widths.append(width)
    assert len(widths) == 111
    print(f"110 named shapes, including crossings in both bands. Minimum full-width interval {min(widths)}.")


def drawing_bounds(root, key):
    """Union the authored layers of every choice. Runtime baking is separate."""
    heights = []

    def visit(part, origin=0):
        if isinstance(part, str):
            part = read(root / (part + ".json"))
        assert part.keys() <= {"drawing", "offset", "choose", "joined"}
        y = origin + part.get("offset", {}).get("y", 0)
        for option in part.get("choose", []):
            visit(option["part"], y)
        drawing = part.get("drawing", {})
        if isinstance(drawing, str):
            drawing = read(root / (drawing + ".json"))
        for layer in drawing.get("layers", []):
            count = layer.get("height", 1)
            if layer.get("rows"):
                heights.extend((y, y + count - 1))
            y += count

    for part in read(root / (key + ".json"))["parts"]:
        visit(part)
    return min(heights), max(heights)


def check_dungeons(root):
    counts = Counter()
    starts = set()
    for path in (root / "regions").glob("*.json"):
        for placement in read(path)["structures"]:
            if placement.get("anchor") == "HEIGHT_BAND":
                counts[placement["placementId"]] += 1
                for name in placement["structures"]:
                    starts.add((name, placement["minHeight"], placement["maxHeight"]))
    assert counts == {"generated-silent-cities": 13, "generated-sunless-mines": 12}
    assert len(starts) == 3
    pieces = {}
    for name, low, high in sorted(starts):
        layout = read(root / "structures" / (name + ".json"))["layout"]["dungeon"]
        assert layout["entrance"]["way"] == "NONE" and not layout.get("passages")
        bounds = []
        for room in layout["rooms"] + layout["end"]:
            assert room["sink"] == 1  # Room origin = floor + 1 - sink.
            for key in room["place"]:
                if key not in pieces:
                    pieces[key] = drawing_bounds(root, key)
                bounds.append(pieces[key])
        below, above = min(a for a, b in bounds), max(b for a, b in bounds)
        levels = layout["levels"]
        assert (levels, below, above) == ((2, -15, 26) if "mine" in name else (1, -8, 32))
        for room in layout["chambers"] + layout["corridors"]:
            height = room["height"]
            assert (max(height) if isinstance(height, list) else height) + int(room.get("rough", False)) <= above
        # DungeonSetting.floors, DungeonDig.deeper and DungeonPlanner. No
        # hand-built stairs here. The last drop uses endHeight + 2 + 3.
        step = above + 1 + 2 + 3
        cover = layout["cover"]
        assert low < high < GROUND - 8
        assert high <= GROUND - (above + 1) - 1 - cover
        lowest = max(BOTTOM + 1 + 3, BOTTOM + 8 + 2)
        for anchor in range(low, high + 1):
            for attempt in range(12):
                first = anchor - max(0, attempt - 3) * 2
                last = first - (levels - 1) * step
                assert last + below >= lowest, (name, last, below)
                assert first + above + cover <= GROUND
                if levels == 1:
                    assert -58 <= first < -20
        print(f"{name} anchors {low}..{high}, {levels} level(s), "
              f"drawing extent {low - 16 - (levels - 1) * step + below}..{high + above}.")
    assert len(pieces) == 14


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify(source, paths):
    assert sha(source.read_bytes()) == SHA256, "Expected the original 4024 release ZIP"
    with zipfile.ZipFile(source) as archive:
        original = {item.filename: sha(archive.read(item)) for item in archive.infolist() if not item.is_dir()}
        for run in range(2):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                archive.extractall(root)
                changed = adapt(root)
                result = {p.relative_to(root).as_posix(): sha(p.read_bytes())
                          for p in root.rglob("*") if p.is_file()}
                assert original.keys() == result.keys()
                assert changed == sorted(k for k in result if original[k] != result[k])
                if run == 0:
                    expected = result
                    check_changes(archive, root, changed)
                    dimension = read(root / "dimensions/overworld.json")
                    check_bands(root, dimension)
                    check_caves(root, dimension)
                    check_dungeons(root)
                else:
                    assert expected == result
                    assert adapt(root) == []
                    assert all(sha((root / name).read_bytes()) == result[name] for name in result)
    digest = sha(json.dumps(result, sort_keys=True, separators=(",", ":")).encode())
    print(f"PASS two fresh extractions and idempotent rerun, {len(result)} files, {len(changed)} changed.")
    print(f"SHA-256 of sorted compact JSON path-to-SHA256 manifest {digest}")
    if paths:
        print("\n".join(changed))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--paths", action="store_true")
    args = parser.parse_args()
    verify(args.archive, args.paths)
