# AuramIris for Forge 47.4.10

The mod runs on Java 17 with Minecraft 1.20.1. Build with JDK 21 and make JDK 25 available to Gradle for the Iris root build. From `adapters/forge1201` run

```sh
./gradlew clean build
```

Install only `build/libs/AuramIris-5.0.0.jar`. No separate JVM agent, JVMDowngrader installation or Java API jar is required at runtime. The build does not install the mod.

## How the artifact is built

The adapter uses Gradle 8, ForgeGradle 6 and Java 17 compiler APIs. Its `stageIris` task calls the repository's Gradle 9 wrapper on JDK 25 with `-PirisRuntimeJava=21`. The init script compiles the embedded agent for Java 17 and stages the verified core, SPI, VolmLib stamp and selected dependencies. For a separate adapter copy, pass `-PirisRoot=/absolute/path/to/AuramIris`.

Shadow merges the libraries and ForgeGradle reobfuscates that intermediate jar. `java17Mod` then uses JVMDowngrader 2.0.1 and its matching `downgraded-17` provider to convert the merged bytecode and shade only the required API methods under `art.arcane.iris.auram.internal.compat`. The converter reads Iris and Forge compile classpaths to resolve optional type hierarchies. Only the selected runtime libraries are bundled.

Java 17 lacks virtual threads. Two executor factories that JVMDowngrader cannot translate are redirected in this adapter to bounded platform pools. If a pool is full, the submitting thread runs the task. Pack publication still drains submitted flushes and reports disk failures. Java 21 builds of other adapters retain their original executor behavior. The compatibility layer does not provide live fork-join resizing or virtual-thread scalability.

## Rebuilding with a modified API

Use a compatible JVMDowngrader Java API jar built for Java 17, including the version-provider service descriptor. This replaces the provider for both conversion and shading. The same command works with a relative jar path from this adapter directory.

```sh
./gradlew clean build -PjvmDgApi=/absolute/path/to/modified-api.jar
```

Build intermediates are private to `build/`. Keep the source, dependency versions, compiler versions and Git revision/dirty state fixed when comparing release hashes. Notices bundled with the mod live under `META-INF/auramiris/`.

## Java 17 regression

With Java 17 available to Gradle, supply a local vanilla 1.20.1 jar using official Mojang names. The standalone task loads the compiled development-name adapter ahead of the final jar and exercises that jar's converted engine and resources. It checks executor saturation, shutdown and flush failures, then generates and reopens two 3×3 areas at heights 384 and 1088. This task is separate from `build` and does not start Forge.

```sh
./gradlew engineSmoke17 -PvanillaJar=/absolute/path/to/official-name-1.20.1.jar
```

## Terrain pilot

Choose **Auram Iris** when creating a world or set `level-type=irisworldgen:auram` on a fresh dedicated server. Only the Overworld uses Iris. It reads the live Overworld dimension type, fixes the biome to plains and sets the water surface at Y 62. Minecraft still handles structure starts and biome features. Changing the preset does not convert an existing save.

The first load installs terrain inputs under `<save>/iris/packs/auram` with the resolved height and logical height. Preserve these inputs with the save. A bounds or water mismatch stops loading and reports the expected and installed values.

Use `-Dauramiris.census=true` to record live registries, generator and bounds under `<save>/auramiris/diagnostics/worldgen-census.json`. On disposable saves, `-Dauramiris.probe=true` requests nine distant chunks and writes FULL block, biome and heightmap observations under `logs/`. Add `-Dauramiris.probe.adjacent=true` on restart to include nine neighbors. Both diagnostics record the seed.
