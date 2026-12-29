# AuramIris for Forge 47.4.10

This standalone build targets Minecraft 1.20.1 and Java 21. Install JDKs 21 and 25 where Gradle can find them. From `adapters/forge1201`, run the adapter wrapper with JDK 21.

```sh
./gradlew clean build
```

The production jar in `build/libs/` is shaded and reobfuscated. The build does not install it.

The adapter wrapper uses Gradle 8 and ForgeGradle 6. Its `stageIris` task runs the repository's Gradle 9 wrapper on JDK 25 with `-PirisRuntimeJava=21`. The init script stages core, SPI, the VolmLib stamp and selected dependencies from the verified generation revision. To build an adapter copy outside the repository, pass `-PirisRoot=/absolute/path/to/AuramIris`.

## Terrain pilot

Choose **Auram Iris** when creating a world or set `level-type=irisworldgen:auram` on a fresh dedicated server. Only the Overworld uses Iris. It reads the live Overworld dimension type, fixes the biome to plains and sets the water surface at Y 62. Minecraft still handles structure starts and biome features. Changing the preset does not convert an existing save.

The first load installs terrain inputs under `<save>/iris/packs/auram` with the resolved height and logical height. Preserve these inputs with the save. A bounds or water mismatch stops loading and reports the expected and installed values.

Use `-Dauramiris.census=true` to record live registries, generator and bounds under `<save>/auramiris/diagnostics/worldgen-census.json`. On disposable saves, `-Dauramiris.probe=true` requests nine distant chunks and writes FULL block, biome and heightmap observations under `logs/`. Add `-Dauramiris.probe.adjacent=true` on restart to include nine neighbors. Both diagnostics record the seed.
