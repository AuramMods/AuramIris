# Forge 47 source companion

The mod contains modified Iris and VolmLib code under GPLv3 and a relocated subset of the JvmDowngrader Java API under LGPL 2.1 or later. The corresponding source download belongs beside every binary download, including mirrors and packs. Give recipients equivalent access at no extra charge, with an explicit link to the matching archive and instructions for rebuilding. Keep it available while the binary is offered. Include the library credit and license location wherever the mod displays copyright notices during execution.

## Prepare a release

Pair the **AuramIris 5.2.3 candidate** with **AuramTerrain 1.0.5**. Use both with the [opt-in preset on a fresh world](../README.md#start-a-fresh-world). This companion covers the AuramIris repository and its bundled dependencies. AuramTerrain is a separate mod. Record its release and source revision alongside the pair. Keep earlier source companions with their original binaries.

Use a clean checkout of the **exact commit** used for the jar, including the Java 17 build, these notices, the packaging script and both input lists. Run from the AuramIris repository root. Use JDK 21 with JDK 25 discoverable, Git, Python 3.9+, curl, unzip and shasum. Keep any local VolmLib checkout out of the build. The nested Gradle process reads the environment setting below. Run the preparation and verification commands in the same shell.

```sh
set -eu
rev=$(git rev-parse HEAD)
adapter=adapters/forge1201
export ORG_GRADLE_PROJECT_useLocalVolmLib=false
(cd "$adapter" && ./gradlew clean build)
mod="$adapter/build/libs/AuramIris-5.2.3.jar"
src="$adapter/build/libs/AuramIris-5.2.3-$rev-sources.zip"
python3 "$adapter/tools/package_sources.py" "$rev" "$src"
shasum -a 256 "$mod" "$src"
```

The adapter sets its own version and passes `-PirisVersion=5.2.3` to the nested build. Use that adapter version for both filenames.

To include the [Java 17 regression suite](../README.md#java-17-regression), add `engineSmoke17 -PvanillaJar=/absolute/path/to/official-name-1.20.1.jar` to the Gradle command above. The suite includes checks for `/iris` command access, terrain inspection and biome lookup in loaded chunks.

The packaging script takes the requested revision and output path directly and writes a new ZIP. It exports Git blobs with the original modes, a fixed timestamp and no compression. It skips the separate Studio editor submodule, which this adapter does not build. It uses the source lock beside the running script. Any change to that lock, the packager or the build must be committed before producing the pair. Working tree edits, generated files and Git metadata are outside the export. Keep the full revision and both SHA-256 values with the release.

Check the actual inputs and the final jar before copying them anywhere. The last input in the checksum list is the Java API that the converter copies to its task directory. Compare the full staging directory inventory too. Only core and SPI are built locally among its jars. The Python check compares the notices, installed pack manifest and entries, atlas, registry data and translations in both archives with the checkout. It also checks the access transformer, adapter guides and atlas tools in the source ZIP. Verify that the final jar carries the access transformer for the ore rules.

```sh
(cd "$adapter/build/iris" && ls -1 *.jar && cat META-INF/volmit/volmlib.properties &&
  sed 's|  jvmdowngrader-java-api-.*\.jar$|  ../tmp/java17Mod/api.jar|' \
    ../../tools/bundled-inputs.sha256 | shasum -a 256 -c -)
unzip -tq "$src"
unzip -p "$src" COMMIT.txt
unzip -p "$mod" META-INF/auramiris/NOTICE.txt
python3 - "$mod" "$src" "$rev" "$adapter/src/main/resources" <<'PY'
from pathlib import Path
import sys, zipfile

mod, src, rev, resources = sys.argv[1:]
root = Path(resources)
pack = root / "auram/pack"
manifest = pack / "files.txt"
files = [manifest]
for line in manifest.read_text(encoding="utf-8").splitlines():
    name = line.strip()
    if name and not name.startswith("#"):
        files.append(pack / name)
for folder in ("META-INF/auramiris", "auram/objects", "data", "assets"):
    files.extend(p for p in (root / folder).rglob("*") if p.is_file())

with zipfile.ZipFile(mod) as jar, zipfile.ZipFile(src) as companion:
    if companion.read("COMMIT.txt").decode().strip() != rev:
        raise SystemExit("Source revision differs from the release checkout")
    for path in files:
        name = path.relative_to(root).as_posix()
        expected = path.read_bytes()
        if jar.read(name) != expected or companion.read(f"AuramIris/{resources}/{name}") != expected:
            raise SystemExit(f"Resource differs from the release checkout: {name}")
    adapter = root.parents[2]
    for name in ("README.md", "docs/release-sources.md", "src/main/resources/META-INF/accesstransformer.cfg"):
        path = adapter / name
        if companion.read(f"AuramIris/{path.as_posix()}") != path.read_bytes():
            raise SystemExit(f"Adapter source differs from the release checkout: {path}")
    if b"f_223021_" not in jar.read("META-INF/accesstransformer.cfg"):
        raise SystemExit("Missing ChunkGenerator generation settings field in access transformer")
    tools = adapter / "tools/objects"
    for name in ("bake.py", "GrowObjects.java", "README.md", "sources.json", "stats.csv"):
        path = tools / name
        if companion.read(f"AuramIris/{path.as_posix()}") != path.read_bytes():
            raise SystemExit(f"Atlas source differs from the release checkout: {path}")
PY
```

The published stamp should identify VolmLib 1.1.0.9. Reconcile any added, changed or missing inputs with the source and notice inventory. If a release uses a locally modified library, include the actual modified source, dated change notices and build instructions. A stock source archive cannot explain such a build.

## Rebuild and relink

Extract the companion in a new directory. From its root, read `COMMIT.txt` and [the adapter instructions](../README.md). Run the following with JDK 21 and JDK 25 available to Gradle. Network access is needed for build tools, Forge and Maven dependencies. The extracted tree has no Git history, so build identity fields can differ from a checkout. For the original Git metadata use the recorded revision from [AuramIris](https://github.com/AuramMods/AuramIris) and the original checkout state and toolchains.

```sh
export ORG_GRADLE_PROJECT_useLocalVolmLib=false
(cd AuramIris/adapters/forge1201 && ./gradlew clean build)
```

You may modify the work for your own use and reverse engineer it to debug those changes. To replace the Java API, extract `dependencies/JvmDowngrader-2.0.1.zip`, edit the desired implementations in its `java-api` project and retain the version provider service descriptor. The upstream wrapper uses Foojay toolchain resolution and requests Azul JDKs for the supported Java versions, including 7 and 26. Its Java 17 classifier task is defined in `java-api/build.gradle.kts`. From the companion root after editing, run

```sh
dg="$PWD/JvmDowngrader-3a561342fb09fbb19022e0f910d765e51e9711e9"
(cd "$dg" && sh ./gradlew :java-api:downgradeJar17)
api="$dg/java-api/build/libs/jvmdowngrader-java-api-2.0.1-downgraded-17.jar"
(cd AuramIris/adapters/forge1201 && ./gradlew clean build "-PjvmDgApi=$api")
```

You can also set `api` to an existing compatible replacement. The adapter uses it for conversion and shading. Inspect the affected class under `art/arcane/iris/auram/internal/compat/` in the result and exercise your changed code. Install the rebuilt `AuramIris/adapters/forge1201/build/libs/AuramIris-5.2.3.jar` in place of the original mod in the Forge 47.4.10 instance's `mods` directory. Keep `AuramTerrain-1.0.5.jar` installed alongside it and test the preset on a fresh Minecraft 1.20.1 world with Java 17. The provider is embedded in the rebuilt jar.

## Reproduce the habitat atlas

The normal mod build uses the checked-in atlas. To regenerate the 169 shapes in 19 families, use the [object baker instructions](../tools/objects/README.md#rebuild) from the adapter directory. The [input manifest](../tools/objects/sources.json) pins the [IrisDimensions Overworld 4024 ZIP](https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip) and each biome, recipe, theme and part. Use the original archive bytes.

The offline baker uses Python 3.12, Java 17, the Forge 47.4.10 compile classpath and **AuramIris-5.2.2.jar** (SHA-256 `03b4a74ba5d946755b2f4b787871a904dadc2bc628a5c06a038e07c51651ec55`). Keep that earlier jar and its matching sources with the rebuild inputs. Use 5.2.3 for candidate runtime testing. Compare the generated atlas, dedication, manifest and statistics against the Git export. If gzip differs, compare the uncompressed SHA-256 in the baker guide.

## Source inventory

* `AuramIris/` includes core, SPI, the nested installer, both Gradle wrappers, the Forge adapter, tests and editable terrain data. The adapter's `gradle/stage-iris.init.gradle`, `build.gradle` and `src/downgrade/java/Java17Mod.java` describe input selection, executor call substitutions, remapping, conversion and shading.
* The [pack manifest](../src/main/resources/auram/pack/files.txt) lists 52 JSON files for pack v4. Terrain and the two cave profiles account for 15, Plains Camp for 14, Old Burrow for 16 and Plains Stone Circle for seven. This includes the Iris loot sources. The first install sets the height bounds. Existing saves keep their own files.
* The fresh preset records `habitat_version` 2. The atlas, nine biome definitions, nine pairs of configured and placed object features, three structures and their sets, tags, modifiers, translations and four converted chest tables are jar resources outside the installed pack. The adapter references Minecraft's trail ruins archaeology table. Minecraft and the other Auram mods are supplied separately.
* Keep the [public domain dedication](../src/main/resources/META-INF/auramiris/IrisDimensions-license.md) and its copy beside the atlas. The [notice](../src/main/resources/META-INF/auramiris/NOTICE.txt) records the IrisDimensions archive URL, SHA-256, revision, biome variants, material substitutions, cave adjustments and site adaptations. The Git export includes the adapted resources, atlas and baker. Supply the original Overworld ZIP and earlier baker jar separately when regenerating the atlas.
* `dependencies/release-sources.lock` records SHA-256, relative path and source URL for every dependency file. ZIPs from GitHub use full commit IDs. The VolmLib tree corresponds to [JitPack 1.1.0.9](https://jitpack.io/api/builds/com.github.VolmitSoftware/VolmLib/1.1.0.9). The JvmDowngrader tree includes shared code and build scripts in addition to the published Java API sources.
* For native rebuilds unpack the contents beneath the single root of `libdeflate-92e6a0d.zip` into jlibdeflate's `native/libdeflate/` and of `lz4-d443718.zip` into lz4-java's `src/lz4/`. These are the exact gitlinks in the parent revisions. Their build files and JNI sources are in the parent archives.
* Maven sources include generated Java. Additional files under `caffeine-3.3.1/` include the original JavaPoet generators and Gradle logic. The dependency directory is for inspection, modification and reconstruction. It is not a Gradle cache.
* [The bundled notices](../src/main/resources/META-INF/auramiris/NOTICE.txt) contain the component credits and license references. Retain the original source notices. Paralithic v0.8.1 has an MIT LICENSE and a README naming GPLv3. Both are preserved. VolmLib's JSON utilities credit JSON.org. See the [original author's request](https://github.com/stleary/JSON-java/issues/686) and [subsequent public domain change](https://github.com/stleary/JSON-java/pull/688) when reviewing the older code.

For an offline repeat of the packaging step, extract the original companion's `dependencies/` directory, then run from the same release checkout with a new destination.

```sh
python3 adapters/forge1201/tools/package_sources.py "$(git rev-parse HEAD)" \
  repeat.zip --offline /absolute/path/to/dependencies
cmp "$src" repeat.zip
```

If an upstream ZIP is regenerated, its byte digest can change. Use retained verified inputs for that release. Investigate the difference before updating a future lock.
