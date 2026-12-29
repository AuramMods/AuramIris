# AuramIris 5.2.1 for Forge 47.4.10

**Auram Iris is an opt-in Overworld for new saves.** Use Minecraft 1.20.1 and Java 17. Install `AuramIris-5.2.1.jar` and `AuramTerrain-1.0.4.jar` together in `mods/` on the client and server. Remove older copies of these two mods and keep the rest of the Auram pack, including AuramAtlas.

## Start a fresh world

* In Create New World, choose **Auram Iris** as the world type.
* On a dedicated server, choose an unused `level-name` and set `level-type=irisworldgen:auram` in `server.properties` before the first start.

Normal and Superflat remain separate choices. The Nether, End and Witchery's Dream keep their own generators.

On first load Iris installs the bundled terrain data in `<save>/iris/packs/auram/` with the live Overworld bounds and logical height. **Keep this directory with the save.** Iris reuses it and rejects mismatched bounds, logical height or water level. The save records the generator selection (`irisworldgen:iris`, dimension `auram`). Data packs and mods supply the biome source and noise settings on each load, so changes can affect new chunks.

AuramIris 5.0.0 with AuramTerrain 1.0.1 used a fixed plains biome. AuramIris 5.1.0 with AuramTerrain 1.0.2 added native biome selection to the earlier low hills and standing water. Changing `level-type` or updating the jars does not migrate those saves. Start fresh to get the 5.2.0 terrain pack and coastal channels. AuramIris 5.2.1 keeps that terrain pack unchanged.

## What generates the Overworld

**Terrain.** Iris blends six terrain profiles across Tidewater and Highlands to shape deep basins, shelves, shores, lowlands, foothills and summits. Iris supplies the raw stone, the highest solid block in each column and water through Y 62 where the ground lies below it. Height queries, structure columns and chunk generation use the same ground after channel cuts.

**Coastal channels.** The adapter searches nearby terrain for a route from inland ground at Y 68–84 to a sea floor at Y 52 or below. Where it finds a suitable route, it lowers the ground to form a pool, a widening channel and sloping banks. Water stays level at Y 62. Some coasts have no channels, and the local search does not model mountain streams, waterfalls or a global drainage network. Only newly cut, wet channel beds count as channels. Pools and unchanged sea floors do not.

**Biomes.** AuramTerrain connects the Iris generator to the Overworld biome source and noise settings. It uses Iris ground height for preliminary surface queries. It also adjusts climate inputs using ground height, water depth and the wet channel flag while retaining native temperature and humidity. The live source selects biomes, including contributions from TerraBlender regions such as Biomes O' Plenty and from Blueprint modifiers. Iris terrain profiles describe shapes. They do not assign Minecraft biome IDs or guarantee a river biome along every channel.

**Materials and structures.** With large ore veins enabled, the fill step applies Minecraft's vein rule to eligible default solids from Y −60 through −8 for iron and Y 0 through 50 for copper. Minecraft's native generation stages handle bedrock and surface materials, carvers, biome features including ordinary ores, and structures. These stages can change the raw terrain. A registered biome or eligible feature is no guarantee of placement.

The bundled terrain settings adapt IrisDimensions Overworld 4024. See the [terrain credit](src/main/resources/META-INF/auramiris/NOTICE.txt) and [public domain dedication](src/main/resources/META-INF/auramiris/IrisDimensions-license.md).

## Check whether Iris is running

Use `/iris` for help. Players can use these read-only commands without cheats.

* `/iris status` shows the Iris version, active generator and pack biome source for the current dimension. In an active Iris Overworld it also shows the loaded Iris dimension and pack version. This works from the console too.
* `/iris here` shows your Iris region and surface profile, the raw bed, standing water and wet channel flag, then the Minecraft biome at your feet. The profile describes the terrain before channel cuts. The raw heights include those cuts and precede native generation. If the biome falls in an unloaded chunk, the command reports it as unavailable.

## Inspect a test world

These optional JVM switches produce reports containing the world seed. Leave them off for regular play. Use disposable saves for probes, which can generate and save neighboring chunks.

| Question | JVM arguments | Evidence |
| --- | --- | --- |
| Which biomes, features and structures are eligible? | `-Dauramiris.census=true` | Compare `<save>/auramiris/diagnostics/worldgen-census.json` with the [stock Overworld baseline](docs/stock-overworld-coverage-baseline.md). |
| Where should I look? | `-Dauramiris.survey=true` | The [biome survey](docs/biome-survey.md) samples the live source at Y 64 and −32 without requesting chunks. |
| Which biomes occur at ground level and at other depths? | `-Dauramiris.survey=true -Dauramiris.survey.profile=true` | The [Iris profile](docs/biome-survey.md#profile-iris-terrain-and-cave-heights) revisits the same positions at the raw ground, the generator's sea-level reference and Y 16, 0, −16, −48 and −60. |
| What reached FULL chunks? | `-Dauramiris.probe=true -Dauramiris.probe.content=true` | The [content probe](docs/content-probe.md) writes stored biomes, blocks, tagged ores and local starts under `logs/` by default. A structure reference alone does not establish a local start. |

Y 64 can be inside a mountain. The profile's sea-level reference is normally Y 63, even on dry land. A cave biome can occur in solid rock. Use the probe to verify stored blocks and biomes.

For a restart comparison, use the same survey switches on both boots. Copy `<save>/auramiris/diagnostics/biome-survey.json` before restarting. Both passes share a deadline. Check for `status` equal to `complete` and one profile row per paired visit when profiling. Set `-Dauramiris.survey.timeoutSeconds=900` if the default 60 seconds is too short.

The probe defaults to a 3×3 area. Add `-Dauramiris.probe.adjacent=true` for nine more chunks to the east, or supply explicit chunk coordinates as described in the probe guide. To check persistence, flush and stop the server, then repeat the same targets after reopening. Compare separate fresh worlds with the same seed and settings to check repeatability.

## Build the adapter

Run the adapter wrapper from `adapters/forge1201` with JDK 21 and make JDK 25 available to Gradle for the Iris root build.

```sh
./gradlew clean build
```

The build writes `build/libs/AuramIris-5.2.1.jar` without installing it. The jar includes the required compatibility code. No separate JVM agent or JVMDowngrader installation is required at runtime.

The adapter uses Gradle 8, ForgeGradle 6 and Java 17 compiler APIs. Its `stageIris` task runs the root Gradle 9 wrapper on JDK 25 with `-PirisRuntimeJava=21` and `-PirisVersion=5.2.1`. This keeps the staged core, SPI and engine version aligned with the adapter while leaving the root default alone. The init script compiles the embedded agent for Java 17 and stages the verified core, SPI, VolmLib stamp and selected dependencies. For a separate adapter copy, pass `-PirisRoot=/absolute/path/to/AuramIris`.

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

Run `engineSmoke17` explicitly. The standalone suite checks engine startup, executor saturation, flush failures, shutdown, terrain heights and reopening at world heights 384 and 1088. It also tests command access, terrain inspection, loaded biome lookup, the content probe, paired biome survey, coastal routing, optional survey profile, generator codec, column heights and ore veins.

The suite loads development-name adapter classes ahead of the final jar and exercises the converted engine and resources. Vanilla marks `NoiseBasedChunkGenerator` as `final`. The `stageSmokeGenerator` task puts Forge's version of that one class ahead of vanilla on the test classpath so the adapter can extend it. The test does not launch Forge or verify full-pack placement.
