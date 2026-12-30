# Compare Forge biome coverage

Run with Python 3.11+ from the Forge adapter directory. Supply two schema 1 WorldgenCensus files in baseline, candidate order. Each can be plain JSON or gzip. The files come from a server started with `-Dauramiris.census=true` under `<save>/auramiris/diagnostics/worldgen-census.json`. Preserve each capture before reopening its world.

```sh
python3 tools/compatibility/compare_carriers.py normal.json iris.json.gz > comparison.json
python3 tools/compatibility/test_compare_carriers.py
```

A successful comparison exits 0 even when coverage changes. Invalid input or capture errors exit 2. The report includes the world seed.

* Start with `overworld.nativeBiomes.removed`. The native inventory excludes pack keys starting with `iris:biomes/` and legacy pilot keys starting with `irisworldgen:` on both sides. It retains other `iris:` paths, vanilla biomes and provider markers. Subtract the native count from `overworld.possibleBiomes` on each side to get the Iris count. The full inventory, tags and carrier reports include both kinds of Iris key. `registry` tracks global keys separately. `namespaceCounts` gives before and after counts for namespaces with changed ID sets.
* A carrier is a possible Overworld biome whose Forge settings list a named placed feature or whose holder belongs to a census-eligible structure's biome list. In `overworld.features` and `overworld.eligibleStructures`, `removed` and `new` refer to the whole Overworld list. A `rehomed` ID survives with entirely different named carriers. `byHolder` shows all membership changes, including partial losses.
* `sole.afterByHolder` groups IDs with one named carrier. `sole.lostHolder` identifies former sole carriers that disappeared from that ID's membership. `sole.newlySole` includes new and moved IDs. For example, check `after.examples.features["allthemodium:allthemodium_ore"].carriers` and `after.examples.structures["minecraft:ancient_city"].carriers` for a shared dependency on `minecraft:deep_dark`. Examples appear only when present and list at most eight carriers, otherwise a count.
* `biomeTags` and `structureBiomes` cover global membership. `overworld.biomeTags` intersects tags with possible holders and omits empty intersections. `structureSetDefinitions` compares captured placement fields and ordered weighted members. `dimensions.changes` compares live level settings and candidate lists as sets.

This measures named membership. It cannot establish encounters, starts, blocks, decoration order, generator overrides or gameplay availability. Steps and duplicate feature IDs are combined per biome. `unkeyedLabels` counts placeholder occurrences separately because inline labels can collide. Treat coverage involving those entries or `eligibleWithoutNamedOverlap` as unresolved. Inspect actual generated and saved chunks separately.
