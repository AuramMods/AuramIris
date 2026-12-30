"""Synthetic WorldgenCensus fixtures. No Minecraft installation needed."""
import gzip
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

from compare_carriers import OVERWORLD, compare, main, project

DEEP = "minecraft:deep_dark"
CITY = "minecraft:ancient_city"
ORE = "allthemodium:allthemodium_ore"
FOREST = "biomesoplenty:redwood_forest"
SET = "minecraft:ancient_cities"
TAG = "minecraft:is_overworld"


def census():
    return {
        "schema": 1, "errors": {},
        "dimensions": {OVERWORLD: {"possibleBiomes": [DEEP, FOREST],
                                   "possibleStructureSets": [SET], "biomeEligibleStructures": [CITY],
                                   "seed": 10, "generateStructures": True}},
        "biomes": {DEEP: {"features": {"ore": [ORE, ORE, "example:common"]}},
                   FOREST: {"features": {"ore": ["example:common"]}}},
        "placedFeatures": {ORE: {}, "example:common": {}},
        "biomeTags": {TAG: [DEEP, FOREST]},
        "structures": {CITY: {"biomes": [DEEP]}},
        "structureSets": {SET: {"placement": "minecraft:random_spread",
                                "structures": [{"structure": CITY, "weight": 1}]}},
    }


def delta(candidate):
    return compare(project(census()), project(candidate))


class CarrierTests(unittest.TestCase):
    def test_holder_lost_while_registry_and_global_tags_survive(self):
        data = census()
        world = data["dimensions"][OVERWORLD]
        world.update(possibleBiomes=[FOREST], possibleStructureSets=[], biomeEligibleStructures=[])
        result = delta(data)
        self.assertEqual(result["registry"]["biomes"]["removed"], [])
        self.assertEqual(result["biomeTags"]["byKey"], {})
        ow = result["overworld"]
        self.assertEqual(ow["nativeBiomes"]["removed"], [DEEP])
        self.assertEqual(ow["biomeTags"]["byKey"][TAG]["removed"], [DEEP])
        self.assertEqual(ow["possibleStructureSets"]["removed"], [SET])
        self.assertEqual(ow["eligibleStructures"]["sole"]["lostHolder"], {CITY: DEEP})
        self.assertEqual(ow["features"]["removed"], [ORE])
        self.assertEqual(ow["features"]["sole"]["newlySole"], {"example:common": FOREST})
        self.assertEqual(result["after"]["examples"]["biomes"][DEEP], {"registered": True, "possible": False})

    def test_rehomed_new_and_partial_change_are_distinct(self):
        data = census()
        data["biomes"][DEEP]["features"] = {}
        data["biomes"][FOREST]["features"]["ore"].extend([ORE, "example:new"])
        data["placedFeatures"]["example:new"] = {}
        data["structures"][CITY]["biomes"] = [FOREST]
        data["biomeTags"][TAG].remove(DEEP)
        result = delta(data)
        features = result["overworld"]["features"]
        self.assertEqual(features["rehomed"], [ORE])
        self.assertEqual(features["removed"], [])
        self.assertEqual(features["new"], ["example:new"])
        self.assertEqual(features["sole"]["lostHolder"], {ORE: DEEP})
        self.assertEqual(features["byHolder"][DEEP]["removed"], [ORE, "example:common"])
        self.assertEqual(result["overworld"]["eligibleStructures"]["rehomed"], [CITY])
        self.assertEqual(result["structureBiomes"]["byKey"][CITY]["new"], [FOREST])
        self.assertEqual(result["biomeTags"]["byKey"][TAG]["removed"], [DEEP])

    def test_dimension_and_set_changes_with_equal_namespace_counts(self):
        data = census()
        data["dimensions"]["example:moon"] = {"possibleBiomes": [], "possibleStructureSets": [],
                                               "biomeEligibleStructures": []}
        data["dimensions"][OVERWORLD]["generateStructures"] = False
        data["structureSets"][SET]["structures"][0]["weight"] = 2
        data["biomeTags"] = {"minecraft:other": []}
        result = delta(data)
        self.assertEqual(result["dimensions"]["new"], ["example:moon"])
        self.assertFalse(result["dimensions"]["changes"][OVERWORLD]["settings"]["generateStructures"]["after"])
        self.assertEqual(result["structureSetDefinitions"][SET]["after"]["structures"][0]["weight"], 2)
        self.assertEqual(result["biomeTags"]["namespaceCounts"], {"minecraft": [1, 1]})
        self.assertEqual(result["biomeTags"]["removed"], [TAG])

    def test_unkeyed_labels_and_repeated_ids_are_not_independent_carriers(self):
        data = census()
        data["biomes"][DEEP]["features"]["ore"] = ["@inline/x", "@inline/x", "@unregistered", ORE]
        data["biomes"][DEEP]["features"]["extra"] = ["example:common", ORE]
        data["dimensions"][OVERWORLD]["possibleBiomes"].append("@inline")
        result = delta(data)
        self.assertEqual(result["after"]["unkeyedLabels"]["overworldFeatureLabels"],
                         {"@inline/x": 2, "@unregistered": 1})
        self.assertEqual(result["overworld"]["features"]["byHolder"], {})
        self.assertEqual(result["overworld"]["features"]["sole"]["afterByHolder"], {DEEP: [ORE]})
        self.assertEqual(result["overworld"]["possibleBiomes"]["after"], 2)

    def test_iris_addition_does_not_hide_native_loss_or_count_as_rehoming(self):
        data = census()
        child = "irisworldgen:custom"
        data["dimensions"][OVERWORLD]["possibleBiomes"] = [DEEP, child]
        data["biomes"][child] = {"features": {"ore": [ORE, "example:common"]}}
        ow = delta(data)["overworld"]
        self.assertEqual(ow["nativeBiomes"]["removed"], [FOREST])
        self.assertEqual(ow["nativeBiomes"]["new"], [])
        self.assertEqual(ow["possibleBiomes"]["new"], [child])
        self.assertEqual(ow["features"]["rehomed"], [])
        self.assertEqual(ow["features"]["sole"]["lostHolder"], {})
        self.assertEqual(ow["features"]["sole"]["after"], 0)

    def test_native_inventory_excludes_only_pack_and_pilot_keys_on_both_sides(self):
        old, new = census(), census()
        for data, suffix in ((old, "old"), (new, "new")):
            for prefix in ("iris:biomes/", "irisworldgen:", "iris:other/", "iris:biomes_extra/",
                           "irisworldgen_extra:", "example:biomes/"):
                key = prefix + suffix
                data["dimensions"][OVERWORLD]["possibleBiomes"].append(key)
                data["biomes"][key] = {"features": {}}
        native = compare(project(old), project(new))["overworld"]["nativeBiomes"]
        self.assertEqual(native, {
            "before": 6, "after": 6,
            "removed": ["example:biomes/old", "iris:biomes_extra/old", "iris:other/old", "irisworldgen_extra:old"],
            "new": ["example:biomes/new", "iris:biomes_extra/new", "iris:other/new", "irisworldgen_extra:new"],
            "namespaceCounts": {"example": [1, 1], "iris": [2, 2], "irisworldgen_extra": [1, 1]},
        })

    def test_pack_biome_remains_visible_in_unfiltered_reports(self):
        data = census()
        child = "iris:biomes/" + "a" * 64
        data["dimensions"][OVERWORLD]["possibleBiomes"].append(child)
        data["biomes"][child] = {"features": {"ore": [ORE]}}
        data["structures"][CITY]["biomes"].append(child)
        data["biomeTags"][TAG].append(child)
        result = delta(data)
        ow = result["overworld"]
        self.assertEqual(ow["nativeBiomes"], delta(census())["overworld"]["nativeBiomes"])
        self.assertEqual(ow["possibleBiomes"]["new"], [child])
        self.assertEqual(result["registry"]["biomes"]["new"], [child])
        self.assertEqual(result["dimensions"]["changes"][OVERWORLD]["possibleBiomes"]["new"], [child])
        self.assertEqual(ow["biomeTags"]["byKey"][TAG]["new"], [child])
        self.assertEqual(ow["features"]["byHolder"][child]["new"], [ORE])
        self.assertEqual(ow["eligibleStructures"]["byHolder"][child]["new"], [CITY])

    def test_eligible_without_named_overlap_is_explicit(self):
        data = census()
        data["structures"][CITY]["biomes"] = ["@inline"]
        data["dimensions"][OVERWORLD]["possibleBiomes"].append("@inline")
        result = delta(data)
        self.assertEqual(result["after"]["eligibleWithoutNamedOverlap"], [CITY])
        self.assertEqual(result["overworld"]["eligibleStructures"]["removed"], [])
        self.assertEqual(result["overworld"]["eligibleStructures"]["rehomed"], [])

    def test_missing_rows_and_capture_errors_are_not_losses(self):
        for change in ({"schema": True}, {"schema": 2}, {"errors": {"world": "exception"}},
                       {"biomes": {}}, {"structures": {CITY: None}}, {"biomeTags": {TAG: [None]}}):
            with self.subTest(change=change), self.assertRaises((KeyError, ValueError)):
                delta(census() | change)

    def test_plain_and_gzip_cli_and_bad_input(self):
        with tempfile.TemporaryDirectory() as tmp:
            a, b = Path(tmp) / "a.json", Path(tmp) / "b.json.gz"
            a.write_text(json.dumps(census()), encoding="utf-8")
            b.write_bytes(gzip.compress(a.read_bytes()))
            output = StringIO()
            with patch("sys.argv", ["compare", str(a), str(b)]), redirect_stdout(output):
                main()
            self.assertEqual(json.loads(output.getvalue()), delta(census()))
            b.write_bytes(b.read_bytes()[:-6])
            with patch("sys.argv", ["compare", str(a), str(b)]), redirect_stderr(StringIO()):
                with self.assertRaises(SystemExit) as failure:
                    main()
            self.assertEqual(failure.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
