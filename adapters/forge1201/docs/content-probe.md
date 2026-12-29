# FULL chunk content probe

Use a disposable Overworld. The probe can generate and save terrain, and the report includes the seed. In a Forge 47.4.10 server directory with an unused output name, run the following on Java 17.

```sh
java -Dauramiris.probe=true -Dauramiris.probe.content=true \
  '-Dauramiris.probe.targets=-1025,-1025;-1020,-1025;-1014,-1032' \
  -Dauramiris.probe.output=logs/sample-a.json \
  @libraries/net/minecraftforge/forge/1.20.1-47.4.10/unix_args.txt nogui
```

Keep the pack's normal JVM options before the argument file. Wait for `AURAMIRIS_PROBE_COMPLETE`, then use `save-all flush` and `stop`. Repeat with the same seed, settings and list on a fresh save to test generation or reopen the save to test persistence. Choose a new output path each time. Compare rows by `x,z`, excluding timing and `newChunk`.

- The master switch is `auramiris.probe=true`. Without `targets`, the default 3×3 is centered on chunk (−1024, −1024). Override with `.centerX` and `.centerZ`. Add `.adjacent=true` for a second 3×3 immediately east.
- Quote the entire targets argument in a shell. It overrides center and adjacent settings. Each signed decimal **chunk** coordinate must be in [−1875000, 1874999]. Whitespace around numbers is allowed. The first occurrence of each pair wins. Empty entries, malformed or out-of-bounds coordinates and more than 24 distinct pairs fail before any ticket with `complete=false`, `error` and `AURAMIRIS_PROBE_FAILED`.
- Startup records the request list. The first server END tick issues one radius-zero FULL ticket and returns. Later END ticks check readiness before enforcing the deadline. On success the probe releases that ticket before requesting the next target. Neighbor generation can extend beyond the requested chunks. The probe reads stored chunk data without placing features or following references.
- Set `-Dauramiris.probe.timeoutSeconds=300` to allow five minutes per ticket. The default is 120 seconds. Whole seconds are clamped to 1–1200, with malformed values falling back to 120. The report records the effective `timeoutSeconds`. Each `readyNanos` starts at ticket issuance. Total `elapsedNanos` still includes the delay between `ServerStartedEvent` and the first END tick.

## Schema 1 additions

Explicit mode records ordered `targets` as objects with `x` and `z`, `requested` as the distinct count and both center fields as null. Content mode adds root `content: true` and a `chunks[].content` object. Existing hashes, heightmaps and `chunks[].biomeQuarts` remain unchanged. The latter counts every stored 4×4×4 biome cell, including air sections. Each table entry below is a sorted string-to-count object, with zero counts omitted.

| Field under `chunks[].content` | What it counts |
| --- | --- |
| `surfaceKinds` | All 256 columns by highest qualifying surface, classified as `ground`, `water`, `otherFluid` or `none`. |
| `surfaceBiomes` | One stored biome ID per qualifying column at the exact surface quart. No biome zoom or neighbor sampling. |
| `topBlocks` | Highest non-air block ID per nonempty column, including canopy and decorations. |
| `groundBlocks`, `underwaterGroundBlocks` | Highest solid non-vegetation block ID per column where present, and the subset with water above as the surface. |
| `ores` | Block IDs and counts across all heights for states tagged `#forge:ores`. Untagged blocks are excluded regardless of name. |
| `moddedBlocks`, `moddedVegetation` | All non-air blocks outside the `minecraft` namespace by ID, and their vegetation subset. |
| `validStructureStarts` | Structure IDs whose local starts pass `isValid()` (one per ID). |
| `structureReferences` | Number of distinct referenced origin chunks per structure ID, possibly including this chunk. Reference counts alone cannot establish a local start or placed blocks. |

Ground uses the `OCEAN_FLOOR` predicate with vegetation excluded. Solid waterlogged blocks take precedence over fluid. Non-solid fluids use `#minecraft:water` to distinguish water. Vegetation uses logs, leaves, saplings, flowers and crops tags plus Forge plantables, growing plants, leaves, vines and huge mushroom classes. This heuristic can miss untagged custom plants and include structure logs. Buildings can supply the highest ground. Observed blocks do not identify the feature or mod that placed them.
