# AuramIris 5.1.0 for Forge 47.4.10

**Phase 2 is opt-in for new worlds.** Use Minecraft 1.20.1 and Java 17. On both client and server, replace older copies in `mods/` with `AuramIris-5.1.0.jar` and `AuramTerrain-1.0.2.jar`. Keep the rest of the Auram pack, including AuramAtlas. AuramTerrain ships separately and supplies the Overworld integration.

## Start a fresh world

* In Create New World, choose **Auram Iris** as the world type.
* On a dedicated server, choose an unused `level-name` and set `level-type=irisworldgen:auram` in `server.properties` before the first start.

Only the Overworld uses Iris. Normal and Superflat remain separate choices. The Nether, End and Witchery's Dream keep their own generators.

AuramIris 5.0.0 with AuramTerrain 1.0.1 was the fixed-plains pilot. Start a fresh save for 5.1.0. Changing `level-type` does not convert an existing world or migrate its terrain pack.

On first load Iris installs `<save>/iris/packs/auram/` using the live Overworld bounds and logical height. **Keep this directory with the save.** Iris reuses it and rejects mismatched bounds, logical height or water level. The save records the generator selection (`irisworldgen:iris`, dimension `auram`). Data packs and mods supply the biome source and noise settings on each load, so changes can affect new chunks.

## What generates the Overworld

* **Terrain.** Iris supplies the base heights, columns and raw stone, with water through Y 62 in submerged columns. Minecraft's surface rules handle bedrock and surface materials. The pilot models low hills and standing water without a connected river system.
* **Biomes.** AuramTerrain gives the Iris generator the biome source and settings selected by the Overworld data packs. The live source selects biomes, allowing TerraBlender regions (including Biomes O' Plenty) and Blueprint modifiers to participate. The pilot's internal plains markers do not fix the world's biomes. Temperature and humidity stay native. AuramTerrain adjusts the other climate inputs for Iris relief and water depth and uses solid ground height for preliminary surface queries. Cave biomes can occur in solid rock.
* **Materials and structures.** With large ore veins enabled, the fill step applies Minecraft's vein rule to eligible default solids from Y −60 through −8 for iron and Y 0 through 50 for copper. Minecraft handles surface rules, carvers, biome features including ordinary ores, and structure generation. Later passes can change the initial blocks. A registered biome or eligible feature is no guarantee of placement.

## Inspect a test world

These JVM switches are optional. Reports contain the world seed. Use disposable saves for probes, which can generate and save neighboring chunks.

| Question | JVM arguments | Evidence |
| --- | --- | --- |
| Which biomes, features and structures are eligible? | `-Dauramiris.census=true` | Compare `<save>/auramiris/diagnostics/worldgen-census.json` with the [stock Overworld baseline](docs/stock-overworld-coverage-baseline.md). |
| Where should I look? | `-Dauramiris.survey=true` | The [biome survey](docs/biome-survey.md) samples the live source at Y 64 and −32 without requesting chunks. Verify candidates in generated chunks. |
| What reached FULL chunks? | `-Dauramiris.probe=true -Dauramiris.probe.content=true` | The [content probe](docs/content-probe.md) writes stored biomes, blocks, tagged ores and local starts under `logs/` by default. A structure reference alone does not establish a local start. |

The probe defaults to a 3×3 area. Add `-Dauramiris.probe.adjacent=true` for nine more chunks to the east, or supply explicit chunk coordinates as described in the probe guide. To check persistence, flush and stop the server, then repeat the same targets after reopening. Compare separate fresh worlds with the same seed and settings to check repeatability.

## Build the adapter

Run the adapter wrapper from `adapters/forge1201` with JDK 21 and make JDK 25 available to Gradle for the Iris root build.

```sh
./gradlew clean build
```

The build writes `build/libs/AuramIris-5.1.0.jar` without installing it. The jar includes the required compatibility code. No separate JVM agent or JVMDowngrader installation is required at runtime.

The adapter uses Gradle 8, ForgeGradle 6 and Java 17 compiler APIs. Its `stageIris` task runs the root Gradle 9 wrapper on JDK 25 with `-PirisRuntimeJava=21` and `-PirisVersion=5.1.0`. This keeps the staged core, SPI and engine version aligned with the adapter while leaving the root default alone. The init script compiles the embedded agent for Java 17 and stages the verified core, SPI, VolmLib stamp and selected dependencies. For a separate adapter copy, pass `-PirisRoot=/absolute/path/to/AuramIris`.

Shadow merges the libraries and ForgeGradle reobfuscates that intermediate jar. `java17Mod` then uses JVMDowngrader 2.0.1 and its matching `downgraded-17` provider to convert the merged bytecode and shade only the required API methods under `art.arcane.iris.auram.internal.compat`. The converter reads Iris and Forge compile classpaths to resolve optional type hierarchies. Only the selected runtime libraries are bundled.

Java 17 lacks virtual threads. Two executor factories that JVMDowngrader cannot translate are redirected in this adapter to bounded platform pools. If a pool is full, the submitting thread runs the task. Pack publication still drains submitted flushes and reports disk failures. Java 21 builds of other adapters retain their original executor behavior. The compatibility layer does not provide live fork-join resizing or virtual-thread scalability.

## Rebuilding with a modified API

Use a compatible JVMDowngrader Java API jar built for Java 17, including the version-provider service descriptor. This replaces the provider for both conversion and shading. The same command works with a relative jar path from this adapter directory.

```sh
./gradlew clean build -PjvmDgApi=/absolute/path/to/modified-api.jar
```

Build intermediates are private to `build/`. Keep the source, dependency versions, compiler versions and Git revision/dirty state fixed when comparing release hashes. Notices bundled with the mod live under `META-INF/auramiris/`. See [release sources and relinking](docs/release-sources.md) for the library sources, license notices and matching source ZIP procedure.

## Java 17 regression

Make Java 17 available to Gradle and supply a local vanilla 1.20.1 jar with official Mojang names and vanilla data, including village biome tags.

```sh
./gradlew clean build engineSmoke17 -PvanillaJar=/absolute/path/to/official-name-1.20.1.jar
```

The standalone suite loads development-name adapter classes ahead of the final jar and exercises its converted engine and resources. It checks executor saturation, flush failures, shutdown, ground heights and reopening at heights 384 and 1088, then runs the probe and survey tests. Run `engineSmoke17` explicitly. It does not start Forge or verify full-pack placement.
