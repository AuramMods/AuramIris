# AuramIris 5.2.3 candidate for Forge 47.4.10

**Normal remains the default.** Choose **Auram Iris** when creating a new Auram world to try nine surface habitats, three structures and two cave profiles. The candidate targets Minecraft 1.20.1 and Java 17. Install `AuramIris-5.2.3.jar` and `AuramTerrain-1.0.5.jar` together on the client and server. Replace older copies in `mods/` and keep the rest of the pack, including AuramCore and AuramAtlas. This adapter has no Studio editor.

## Start a fresh world

* In Create New World, choose **Auram Iris** as the world type.
* On a dedicated server, choose an unused `level-name` and set `level-type=irisworldgen:auram` in `server.properties` before the first start.

Superflat remains a separate choice. The Nether, End and Witchery's Dream keep their own generators.

The fresh preset saves generator `irisworldgen:iris`, dimension `auram` and `habitat_version` 2. On first load Iris installs pack version 4 in `<save>/iris/packs/auram/` with the live Overworld bounds and logical height. **Keep that directory with the save.** Iris reuses it and rejects mismatched bounds, logical height or water level. Mods and data packs supply the underlying biome source and noise settings on each load, so changes can affect new chunks.

Updating jars or changing `level-type` does not migrate a world. The saved generator marker selects the habitat roster. The installed pack supplies the terrain, caves and site layouts.

| Saved habitat marker | Usual installed pack | Available Iris content |
| --- | --- | --- |
| Absent or 0 | Earlier packs, including v2 | No Iris habitat selection. Pack v2 has coastal channels and no Iris caves or sites. |
| 1 | v3 from 5.2.2 | Temperate Plains, Osaka Violet Forest, Calcite Peaks, Plains Camp and sealed tunnels |
| 2 | v4 from this candidate | All nine habitats, Plains Camp, Old Burrow, Plains Stone Circle, sealed tunnels and High Passes |

## Find habitats and structures

Use Minecraft's `/locate` commands in the Auram Iris Overworld with cheats enabled or the appropriate operator permission. Each habitat can replace part of the vanilla biome in the second column. A biome result gives you a place to explore. Trees and rocks also need ground support, clearance and room between other features.

| Biome command | Vanilla host | What to look for |
| --- | --- | --- |
| `/locate biome irisworldgen:temperate_plains` | Plains | **Temperate Plains** with field oaks, boulder nests and bare rock |
| `/locate biome irisworldgen:osaka_violet_forest` | Forest | **Osaka Violet Forest** with upright and leaning wisterias and hanging foliage |
| `/locate biome irisworldgen:calcite_peaks` | Stony Peaks | **Calcite Peaks** with chalk needles and outcrops on mountain shelves |
| `/locate biome irisworldgen:umbrella_savanna` | Savanna | **Umbrella Savanna** with broad umbrella thorns and smaller young trees |
| `/locate biome irisworldgen:skyreach_pines` | Grove | **Skyreach Pines** with tall pines and highland rock needles |
| `/locate biome irisworldgen:cambian_drift` | Dark Forest | **Cambian Drift** with towering drift masts and occasional snapped trunks |
| `/locate biome irisworldgen:tropical_plains` | Jungle | **Tropical Plains** with mango trees and jungle stones |
| `/locate biome irisworldgen:mesa_hoodoos` | Badlands | **Mesa Hoodoos** with banded terracotta spires and window arches |
| `/locate biome irisworldgen:autumn_tundra` | Taiga | **Autumn Tundra** with golden larches and shorter young larches |

With Grounded installed, grassy earthen clay can support umbrella thorns, hoodoos and window arches. Loam can support full-height drift masts and mango trees. Both sizes of larch can grow on grassy permafrost. Iris leaves these soils in place.

| Structure command | Eligible terrain | What to look for |
| --- | --- | --- |
| `/locate structure irisworldgen:plains_camp` | Temperate Plains or Plains | **Plains Camp** with tents, paths, a campfire and loot containers |
| `/locate structure irisworldgen:old_burrow` | Temperate Plains or Plains | **Old Burrow** with a weathered entrance. Look for chests, including below ground. |
| `/locate structure irisworldgen:plains_stone_circle` | Osaka Violet Forest or Forest | **Plains Stone Circle** with standing stones, an altar and offerings. Bring a brush for any suspicious gravel. |

Searches have a limited range. All three sites use Minecraft structure starts. A search targets a start, so check the surrounding area for its pieces. Wet ground, steep slopes or a biome boundary can rule out a site. The two new sites require both marker 2 and pack v4. Despite its name, **Plains Stone Circle uses forest terrain**. Camp and circle share a placement grid. Burrows skip candidates within nine chunks of that grid even where no camp or circle ultimately appears.

## Check whether Iris is running

Use `/iris` or `/iris help` for help. Players can use these read-only commands without cheats.

* `/iris status` shows the Iris version, active generator and pack biome source for the current dimension. In an active Iris Overworld it also shows the loaded Iris dimension and pack version. This works from the console too.
* `/iris here` shows your Iris region and surface profile, the raw bed, standing water and wet channel flag, then the Minecraft biome at your feet. The profile describes the terrain before channel cuts. The raw heights include those cuts and precede native generation. If the biome falls in an unloaded chunk, the command reports it as unavailable.

## What generates the Overworld

**Terrain.** Iris blends six terrain profiles across Tidewater and Highlands to shape deep basins, shelves, shores, lowlands, foothills and summits. Iris supplies the raw stone, the highest solid block in each column and water through Y 62 where the ground lies below it. Height queries, structure columns and chunk generation use the same ground after channel cuts.

**Coastal channels.** The adapter searches nearby terrain for a route from inland ground at Y 68–84 to a sea floor at Y 52 or below. Where it finds a suitable route, it lowers the ground to form a pool, a widening channel and sloping banks. Water stays level at Y 62. Some coasts have no channels, and the local search does not model mountain streams, waterfalls or a global drainage network. Only newly cut, wet channel beds count as channels. Pools and unchanged sea floors do not.

**Biomes.** AuramTerrain adjusts climate inputs using Iris ground height, water depth and wet channels while retaining native temperature and humidity. The live source, including TerraBlender and Blueprint contributions, chooses first. Iris checks for the same eligible vanilla host at the sample and ground level, then checks height, region, terrain profile and local variation. It leaves modded biome selections, wet channels and samples more than two four-block cells below the ground cell alone. A channel does not guarantee a river biome.

**Surface objects.** Each habitat has one Forge feature named after its biome path with the suffix `_objects`. Iris replaces the host's tree or vegetation entry in seven habitats and adds rock formations in Calcite Peaks and Mesa Hoodoos. The [object atlas](tools/objects/README.md) contains 169 shapes in 19 families. A wide shape can cross chunk edges. The generator checks the footprint and rejects shapes that lack support, hit obstacles or overlap structure pieces. Fixed leaf colors, seasons and biome blending can change how the foliage looks.

**Compatibility.** The habitat definitions start from vanilla 1.20.1 spawn, carver and feature lists with Iris climate and colors. Forge modifiers and biome tags still apply. Marker 2 lets selected mod ore placements follow eligible hosts when their generation order permits it. It also extends selected structure lists that name the host directly. Other rules tied to exact biome IDs can still miss an Iris habitat. Auram bundles [Terralith 2.5.4](https://modrinth.com/datapack/terralith) by Stardust Labs separately. These habitats require no Terralith features.

**Caves and materials.** The sealed tunnels run 12–48 blocks above the world floor (Y −52 to −16 at minimum Y −64). Pack v4 adds High Passes, whose winding passages and larger chambers can join those tunnels. Its range is absolute Y −52 to 28 with 20 blocks of surface clearance. Both Iris profiles carve dry openings without surface entrances or lava. Native carvers and later features can expose openings to water, lava or the surface.

Structure column queries include Iris openings before vein placement. With large veins enabled, Minecraft's vein rule applies to eligible solids at Y −60 through −8 for iron and Y 0 through 50 for copper. Native surface rules, carvers, ores, structures and features still run.

See the [IrisDimensions Overworld 4024 credits and adaptations](src/main/resources/META-INF/auramiris/NOTICE.txt) and [public domain dedication](src/main/resources/META-INF/auramiris/IrisDimensions-license.md).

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

The build writes `build/libs/AuramIris-5.2.3.jar` without installing it. The jar includes the required compatibility code. No separate JVM agent or JVMDowngrader installation is required at runtime.

The adapter uses Gradle 8, ForgeGradle 6 and Java 17 compiler APIs. Use ForgeGradle's transformed game classes to compile the generator. The access transformer exposes the generation settings field needed for the marker 2 ore rules.

The `stageIris` task runs the root Gradle 9 wrapper on JDK 25 with `-PirisRuntimeJava=21` and `-PirisVersion=5.2.3`. This keeps the staged core, SPI and engine version aligned with the adapter while leaving the root default alone. The init script compiles the embedded agent for Java 17 and stages the verified core, SPI, VolmLib stamp and selected dependencies. For a separate adapter copy, pass `-PirisRoot=/absolute/path/to/AuramIris`.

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

Run `engineSmoke17` explicitly. The standalone suite checks engine startup, executor saturation, flush failures, shutdown, terrain heights and reopening at world heights 384 and 1088. It also tests command access, terrain inspection, loaded biome lookup, the content probe, paired biome survey, coastal routing, optional survey profile, generator codec, saved v2 and v3 terrain, clipped cave heights and ore veins.

The suite loads development-name adapter classes ahead of the final jar and exercises the converted engine and resources. Vanilla marks `NoiseBasedChunkGenerator` as `final`. The `stageSmokeGenerator` task puts Forge's version of that one class ahead of vanilla on the test classpath so the adapter can extend it. The test does not launch Forge or verify full-pack placement.
