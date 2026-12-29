# Overworld biome survey

Use this on a test save to pick locations for a later FULL chunk probe. By default the survey records the live noise biome at two fixed heights. Both the paired survey and the optional Iris profile avoid chunk requests, heightmaps and structure searches. Normal server activity, spawn preparation and other mods can still load chunks.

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

## Compare two boots

Keep a copy of each survey before the next launch replaces it. Compare complete runs with the same seed, generator, pack and sample count. Each schema 1 report now adds `assignments`. Earlier reports only retain counts and first examples, so they cannot reconstruct every sample.

```sh
jq '.assignments | {all, lattice, randomSpread}' fresh.json restart.json
```

Each group gives `columns`, `atY64Sha256` and `atY-32Sha256`. Start with `lattice` to compare the same Halton points independently of structure placements. The `randomSpread` group covers all attempted placements, even without a biome match. Different sets or spacing can move those points. The `all` group follows the actual interleaved order. A digest change can reflect either coordinates or IDs. When one run has no eligible sets, more of its budget goes to the lattice. Compare the common lattice prefix in that case or for partial runs.

`assignments.rows` has one row per completed column in visit order. A four-element row is `[chunkX, chunkZ, indexAtY64, indexAtYMinus32]`. A fifth element gives the zero-based index in `randomSpreadSets` for a placement attempt. Decode both biome indices against that report's own zero-based `assignments.palette`. Repeated visits remain separate. Each SHA-256 hashes the ordered UTF-8 records `chunkX\tchunkZ\tblockY\tbiomeId\n` for that group and height, with signed decimal coordinates, literal tabs and one LF. Hashes use full IDs, independent of palette order. The seed and set names are reported separately.

To print the exact live biome differences at matching lattice coordinates for both heights, run the following from the directory containing the two copies.

```sh
python3 - fresh.json restart.json <<'PY'
import json, sys

def lattice(path):
    with open(path) as stream:
        trace = json.load(stream)["assignments"]
    ids = trace["palette"]
    return [(row[:2], ids[row[2]], ids[row[3]]) for row in trace["rows"] if len(row) == 4]

before, after = map(lattice, sys.argv[1:])
print("Lattice lengths", len(before), len(after))
for a, b in zip(before, after):
    if a[0] != b[0]:
        raise ValueError(f"Different points {a[0]} and {b[0]}")
    for i, y in [(1, 64), (2, -32)]:
        if a[i] != b[i]:
            print(*a[0], y, a[i], b[i])
PY
```

These observations describe the live source. Use a FULL probe or saved chunk data to check persisted biomes separately.

## Profile Iris terrain and cave heights

Add `-Dauramiris.survey.profile=true` alongside `-Dauramiris.survey=true` on **both** boots. Only the Iris Overworld generator with its scalar ground sampler produces a `profile` block. Leave both switches off for regular play.

The profile starts after the last Y=64 and Y=−32 pair. It revisits each assignment in order, including repeated positions and placement attempts. Each visit makes one direct ground query and seven live biome queries. The paired counts, examples, candidate hints, palette and digests retain their original meaning. The two passes share the 32 visits per tick, 2 ms slice and timeout. Allow extra time on slow servers. A timeout can leave all pairs complete and only a prefix of profile rows. Check for `status == "complete"` and a profile row for every pair.

Each `profile.rows` entry is `[blockX, blockZ, groundY, groundIndex, seaIndex, ...caveIndices]`. Join it to `assignments.rows` by visit index. Coordinates are signed **blocks** at the same quart origin (chunk coordinate × 16 + 8). The Iris generator supplies the highest occupied solid Y before surface rules, carvers and features. A biome query uses floor division by four on all three block coordinates, including negative Y.

Decode every index against this report's zero-based `profile.palette`. The first two indices give biomes at the exact ground Y and the generator's `profile.seaLevelY` (normally 63). Sea level is a fixed reference even on dry land. It gives no information about local water presence or water height. The remaining indices follow `profile.caveY` in order (16, 0, −16, −48, −60). These sample different climate depths and may lie above low ground. A cave biome alone does not establish a carved opening.

Compare complete profiles from the same seed, generator, pack and sample count with this Python 3.10+ example. It preserves duplicate visits and prints the visit number and both decoded rows for each difference.

```sh
python3 - fresh.json restart.json <<'PY'
import json, sys

def profile(path):
    with open(path) as stream:
        report = json.load(stream)
    p = report["profile"]
    if report["status"] != "complete" or len(p["rows"]) != report["sampledColumns"]:
        raise ValueError(f"Incomplete profile in {path}")
    for pair, row in zip(report["assignments"]["rows"], p["rows"], strict=True):
        x, z, ground, *indices = row
        if (x, z) != (16 * pair[0] + 8, 16 * pair[1] + 8):
            raise ValueError(f"Profile coordinates disagree in {path}")
        heights = [ground, p["seaLevelY"], *p["caveY"]]
        yield x, z, [(y, p["palette"][i]) for y, i in zip(heights, indices, strict=True)]

before, after = map(profile, sys.argv[1:])
for visit, (a, b) in enumerate(zip(before, after, strict=True), 1):
    if a != b:
        print(visit, a, b)
PY
```

## Standalone Java 17 smoke test

From the Forge adapter directory, point `FORGE_CP` at the mapped Forge 47.4.10 compile classpath string and `VANILLA` at the official-name Minecraft 1.20.1 jar with vanilla data. Use Java 17 and set `TMPDIR` to an absolute private scratch directory. The test starts no server or client.

```sh
pkg=art/arcane/iris/auram/survey
scratch=$(mktemp -d "$TMPDIR/biome-survey.XXXXXXXX")
javac --release 17 -Werror -proc:none -cp "$FORGE_CP" -d "$scratch/classes" \
  src/main/java/"$pkg"/*.java src/test/java/"$pkg"/*.java
(cd "$scratch" && java -Djava.io.tmpdir="$scratch" -Xmx768m -Xverify:all -cp "classes:$VANILLA:$FORGE_CP" art.arcane.iris.auram.survey.BiomeSurveySmoke)
(cd "$scratch" && java -Djava.io.tmpdir="$scratch" -Xmx768m -Xverify:all -cp "classes:$VANILLA:$FORGE_CP" art.arcane.iris.auram.survey.SurveyProfileSmoke)
```

The paired test checks signed coordinates, both budgets, native vanilla noise examples, village placement and eligibility, repeatability and JSON replacement. The profile test records vanilla queries against a deterministic ground fixture, including negative and tall columns, and verifies the shared budgets and partial reports. Full-pack provider initialization, real Iris heights and persisted biome palettes need separate in-game evidence.
