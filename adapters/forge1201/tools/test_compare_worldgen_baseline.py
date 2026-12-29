#!/usr/bin/env python3
"""Exercise the coverage CLI without a game installation."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).with_name("compare_worldgen_baseline.py")


class CoverageTest(unittest.TestCase):
    def cli(self, *args, expected=0):
        result = subprocess.run([sys.executable, TOOL, *args], capture_output=True, text=True)
        self.assertEqual(result.returncode, expected, result.stderr or result.stdout)
        return result

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.input = Path(temp.name) / "input.json"
        self.base = Path(temp.name) / "base.json"
        self.world = dict(seed=104729, generator="minecraft:noise", generateStructures=True,
                          possibleBiomes=["minecraft:plains"], possibleStructureSets=[],
                          biomeEligibleStructures=[])
        self.census = {
            "schema": 1, "errors": {}, "mods": {"auram": "1.0.445"},
            "dimensions": {"minecraft:overworld": self.world},
            "biomes": {"minecraft:plains": {"features": {}, "carvers": {}}},
        }
        self.input.write_text(json.dumps(self.census))
        self.cli(self.input, "--build", self.base)

    def test_self_and_equivalent_census(self):
        for path in (self.base, self.input):
            self.assertEqual(self.cli(path, "--compare", self.base).stdout, "{}\n")

    def test_metadata_only(self):
        snapshot = json.loads(self.base.read_text())
        snapshot.update(seed=1, generator="minecraft:flat", dimension="test:other")
        snapshot["versions"]["auram"] = "2"
        self.input.write_text(json.dumps(snapshot))
        result = self.cli(self.input, "--compare", self.base, expected=1)
        self.assertEqual(json.loads(result.stdout), {"metadata": {
            "seed": [104729, 1], "generator": ["minecraft:noise", "minecraft:flat"],
            "dimension": ["minecraft:overworld", "test:other"],
            "versions": {"auram": ["1.0.445", "2"]},
        }})

    def test_optional_metadata_and_digest(self):
        snapshot = json.loads(self.base.read_text())
        snapshot.pop("dimension")
        snapshot["censusSha256"] = "0" * 64
        self.input.write_text(json.dumps(snapshot))
        result = self.cli(self.input, "--compare", self.base, expected=1)
        self.assertEqual(json.loads(result.stdout), {
            "metadata": {"dimension": ["minecraft:overworld", None]},
        })

    def test_generator_change_keeps_coverage(self):
        self.world["generator"] = "irisworldgen:iris"
        self.census["biomes"]["minecraft:plains"]["features"]["ores"] = ["test:ore"]
        self.input.write_text(json.dumps(self.census))
        result = self.cli(self.input, "--compare", self.base, expected=1)
        self.assertEqual(json.loads(result.stdout), {
            "metadata": {"generator": ["minecraft:noise", "irisworldgen:iris"]},
            "placedFeatures": {"test": {"added": ["test:ore"]}},
        })

    def test_unsupported_inputs_on_either_side(self):
        for extra in ({"format": "unknown"}, {"schema": 2}, {"schema": True}):
            self.input.write_text(json.dumps({**self.census, **extra}))
            for left, right in ((self.input, self.base), (self.base, self.input)):
                result = self.cli(left, "--compare", right, expected=2)
                self.assertIn("cannot process coverage input", result.stderr)
                self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
