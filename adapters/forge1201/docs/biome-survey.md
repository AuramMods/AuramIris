# Overworld biome survey

Use this on a test save to pick locations for a later FULL chunk probe. The survey records the live noise biome at two heights. It makes no chunk requests, queries no heights and performs no structure searches. Normal server activity, spawn preparation and other mods can still load chunks.

Add these JVM arguments to the server or integrated client before launch. Only the first switch is required. Leave the survey disabled for regular play.

```text
-Dauramiris.survey=true -Dauramiris.survey.samples=4096 -Dauramiris.survey.timeoutSeconds=60
```

The sample count is in **paired columns** (default 4,096, clamped to 1–16,384). The timeout defaults to 60 seconds. Values below 1 or above 1,200 seconds are clamped to those limits. The timeout and `elapsedMillis` start on the first server END tick that runs the survey. The delay after `AURAMIRIS_SURVEY_START` and before that tick is excluded. Later gaps between ticks count toward the timeout. A shutdown before the first tick reports zero elapsed milliseconds.

The survey samples at most 32 columns per END tick. A 2 ms time budget and the elapsed timeout are checked between columns. A single slow provider call can overrun either budget. Startup, report serialization and disk I/O are outside the tick budget.

Wait for `AURAMIRIS_SURVEY_COMPLETE` in this run's log. The survey replaces `<save>/auramiris/diagnostics/biome-survey.json` once per server start. `AURAMIRIS_SURVEY_INCOMPLETE` indicates partial data (timeout, early shutdown or sampling failure). `AURAMIRIS_SURVEY_FAILED` logs an error. An older file may survive a failed start, failed write or crash.

## Choose test locations

From the save directory, list the run metadata, surface examples for Biomes O' Plenty, underground examples and potential structure targets.

```sh
report=auramiris/diagnostics/biome-survey.json
jq '{status, seed, generator, biomeSourceClass, requestedColumns, sampledColumns, possibleBiomeCount, sampledBiomeCount}' "$report"
jq -r '.atY64 | to_entries[] | select(.key | startswith("biomesoplenty:")) | [.key,.value.chunkX,.value.chunkZ,.value.count] | @tsv' "$report"
jq '.["atY-32"], .randomSpreadSets, .randomSpreadCandidates' "$report"
```

* `possibleBiomes` is the source's declared inventory. `sampledBiomeCount` counts distinct IDs observed across both heights. Each ID in `atY64` or `atY-32` has a count and the first signed **chunk** coordinates seen at that height. Each map's counts sum to `sampledColumns`. Unkeyed holders share `@unregistered`. Use an integer-preserving JSON reader for large seeds.
* A sample in chunk (x, z) uses quart coordinates (4x + 2, 16 or −8, 4z + 2), corresponding to local block (8, 8) at Y=64 and Y=−32. These fixed heights can miss the terrain surface or a cave. The live Overworld generator supplies the biome source and its chunk cache supplies the same sampler as uncached biome queries. A generator with a dummy cache sampler will show that limitation. The survey never substitutes another climate model.
* The base sequence uses Halton bases 2 and 3 over chunks −2,048 through 2,047 on each axis. When structures are enabled, up to 256 columns (every eighth) instead sample random-spread candidates. The anchor chunks for those placements span −256 through 255. Placements can shift them outside that interval or revisit a chunk. Counts are for choosing targets and do not estimate biome area.
* `randomSpreadSets` lists up to eight live possible sets using vanilla random-spread placement, prioritizing villages and modded sets. The survey skips subclasses and rings. `randomSpreadAttempts` counts these columns. Each entry in `randomSpreadCandidates` records the first potential chunk with a set member accepting the sampled Y=64 biome. The survey does not test frequency, exclusions, weighted choice, actual generation position, terrain or successful starts. Verify placement separately on fresh chunks using the same seed and pack. For feature targets, join the observed IDs to the optional worldgen census and inspect generated blocks.

## Standalone Java 17 smoke test

From the Forge adapter directory, point `FORGE_CP` at the mapped Forge 47.4.10 compile classpath string and `VANILLA` at the official-name Minecraft 1.20.1 jar with vanilla data. Use Java 17 and set `TMPDIR` to an absolute private scratch directory. The test starts no server or client.

```sh
pkg=art/arcane/iris/auram/survey
scratch=$(mktemp -d "$TMPDIR/biome-survey.XXXXXXXX")
javac --release 17 -Werror -proc:none -cp "$FORGE_CP" -d "$scratch/classes" \
  src/main/java/"$pkg"/*.java src/test/java/"$pkg"/*.java
(cd "$scratch" && java -Djava.io.tmpdir="$scratch" -Xmx768m -Xverify:all -cp "classes:$VANILLA:$FORGE_CP" art.arcane.iris.auram.survey.BiomeSurveySmoke)
```

The smoke test checks signed coordinates, both budgets, native vanilla noise examples, village placement and eligibility, repeatability and JSON replacement. Full-pack provider initialization and persisted biome palettes need separate in-game evidence.
