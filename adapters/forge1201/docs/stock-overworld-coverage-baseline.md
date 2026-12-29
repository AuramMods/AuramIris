# Phase 0 · Stock Auram Overworld coverage

Use the [stock baseline](stock-overworld-coverage-baseline.json) to find content that drops out of the Overworld even when its registry entry survives. The measurement covers **eligibility**. To establish actual generation, sample fresh chunks for biome palettes, blocks and structure starts, then verify saved chunks separately.

## Compare a new run

Enable `-Dauramiris.census=true` on a server with the census hook. After startup, set `WORLD` to the save directory and run these commands from `adapters/forge1201` with Python 3. The [tool](../tools/compare_worldgen_baseline.py) accepts a complete schema 1 census or an `auram-overworld-coverage-v1` snapshot on either side, as plain or gzipped JSON.

```sh
tool=tools/compare_worldgen_baseline.py
base=docs/stock-overworld-coverage-baseline.json
python3 "$tool" "$WORLD/auramiris/diagnostics/worldgen-census.json" --compare "$base" > coverage-delta.json
```

| Comparison exit | Meaning |
| --- | --- |
| 0 | `{}` means the compared metadata and coverage match. |
| 1 | The JSON reports metadata changes, coverage changes or both. |
| 2 | The command or input is invalid, including unsupported formats or a census with capture errors. |

The `metadata` section reports changes to `dimension`, `seed`, `generator` and individual entries in `versions` as `[baseline, input]`. A missing value appears as `null`. Census projection selects the Overworld and records Minecraft, Forge and Auram versions. A different seed or generator still produces a full comparison. If `metadata` is the only key, coverage matches. The source digest identifies the capture and is excluded from the comparison.

Coverage changes are grouped by category and namespace. `added` and `removed` list whole IDs. For IDs present on both sides, `biomes` lists habitats gained and lost. Removing one ore from plains can therefore show up even if its global reachability stays unchanged. A change to `generateStructures` appears as `[baseline, input]`.

To check the tool without a server, compare the baseline to itself. With the original compressed capture available separately, regenerate into a new file and verify it byte for byte.

```sh
python3 "$tool" "$base" --compare "$base"
python3 tools/test_compare_worldgen_baseline.py
python3 "$tool" stock-census.json.gz --build rebuilt.json
cmp "$base" rebuilt.json
```

## What the projection measures

| Schema 1 census input | Stock Overworld |
| --- | ---: |
| Biome source `possibleBiomes` | 417 |
| Named placed features in those biomes | 2,043 |
| Inline feature labels, tracked separately | 18 |
| Configured carvers | 10 |
| Generator state `possibleStructureSets` | 140 |
| `biomeEligibleStructures` | 368 |

The file stores sorted namespaced IDs. Each key under `placedFeatures`, `carvers` or `biomeEligibleStructures` maps to zero-based indices into the sorted `possibleBiomes` list. For common IDs, `{"except":[2]}` means every biome except index 2. The comparator resolves names before comparing. Inline holders use the same encoding under `inlineFeatures` and `inlineCarvers`. Their labels can collapse distinct configurations.

The census reads Forge-modified biome generation settings. The tool unions all steps per biome, discarding order and duplicates. A structure qualifies when it belongs to a possible set and its allowed biomes overlap the source. The projection retains that overlap. Of 369 distinct possible-set members, `minecraft:ruined_portal_nether` alone lacked an overlap. The tool ignores weights, placement rules, step changes, generator hooks and changes to mods outside the recorded versions. Matching sets alone cannot show that decoration runs or that a biome occurs at any sampled coordinate.

## Capture and controls

On 2026-12-29 UTC, a dedicated Apple Silicon server ran Auram 1.0.445 (pack 2320, commit `40d916e49608413a00960f7b2e966e8fa73eca5d`), Minecraft 1.20.1, Forge 47.4.10, AuramTerrain 1.0.0 and Tectonic 3.0.17. The diagnostics build added census and probe hooks to stock `minecraft:normal`. Seed 104729 used `minecraft:noise`, Blueprint ModdedBiomeSource, Y −64 through 1023, height 1088, sea level 63 and structures enabled. The compressed `stock-census.json.gz` SHA-256 was `095839e54f7aec79a356602001ddd1b14546a7854cc99db49d81cb29209be724`. The JSON records the decompressed digest.

The capture reported zero census errors, 641 mods including diagnostics, 691 selected packs and 694 active packs. Global registries contained 603 biomes, 4,018 placed features, 34 configured carvers, 569 structures, 311 structure sets and 1,950 template pools. The server logged 141 ERROR lines and one FATAL line, reached Done, flushed and exited 0. The probe (`-Dauramiris.probe=true -Dauramiris.probe.centerX=-1024 -Dauramiris.probe.centerZ=-1024`) saw nine new FULL chunks with non-air blocks and zero mismatches across four heightmaps. The stopped-save read covered only two diagonal `.auram` regions, yielding five rows. The two off-diagonal regions went unread, leaving persistence for those four chunks unverified.

Separate stock controls without Iris ran Chunky 1.3.146 on a fresh square centered at block (16384, 16384), radius 128. Both passing controls verified all 289 FULL chunks across four packed regions after shutdown, each with 68 sections.

| JVM | Launch to Done | Chunky wall time | Exit |
| --- | ---: | ---: | ---: |
| Microsoft 17.0.15+6 | 118.930 s | 45.069 s | 0 |
| Oracle 21.0.9+7-LTS-338 (also used for census) | 157.606 s | 70.669 s | 0 |
| Microsoft 21.0.7+6 | Setup failed at 51.467 s | — | 143 after SIGTERM |

Dedicated runs used `-Xms1m -Xmx32G -Dforge.readTimeout=600 -Djava.awt.headless=true -Djava.security.manager=allow -Dlog4j2.formatMsgNoLookups=true`, private `-Duser.home` and `-Djava.io.tmpdir`, Forge arguments and `nogui`. On Microsoft 21, Connector's worker context-classloader change raised SecurityException during Kiwi setup. Omitting the security-manager flag helped an isolated worker test only. The full pack was untested without it. The passing squares shared four of five biome palette IDs. Repeat fixed-JVM controls before attributing differences in terrain or speed.

A separate Oracle 21 integrated control with 626 stock jars plus an entry probe reached a presented frame with the origin FULL 99.13 s after creation began, saved and exited 0. It logged a 20.238 s chunk wait, model and loot errors, and two AsyncParticleTicker exceptions on disconnect. This single run did not exercise reopening.
