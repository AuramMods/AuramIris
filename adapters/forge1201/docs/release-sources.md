# Forge 47 source companion

The AuramIris binary contains modified Iris and VolmLib code under GPLv3 and a
relocated subset of the JvmDowngrader Java API under LGPL 2.1 or later. Put the
matching source companion beside every binary download, including mirrors and
packs. Give recipients equivalent access at no extra charge and keep the link
available while the binary is offered. Preserve the bundled component credits
and license paths in `META-INF/auramiris/NOTICE.txt`.

## Release pairing

This companion is for **AuramIris 5.3.1** on Minecraft 1.20.1 and Forge
47.4.10. Pair it with **AuramTerrain 1.0.6**. AuramTerrain remains a separate
mod and has its own source companion. Record its exact binary and source
revision beside the pair. Keep earlier companions with their original binaries.

The Studio editor is also a separate source project. This release uses Studio
revision `8c2953629c908931c32347d971ad276f077238c3`, archive SHA-256
`290ac075813b0f43bbbb12555ef210fe67e0d53a27b2459a9368978b7622b673`, and the
web source overlay under
`AuramIris/adapters/forge1201/tools/studio-web/`. The companion packager stores
the exact tar bytes and a second copy of the small overlay under
`studio-source/`. That snapshot includes the three ordered patches, the
reconstruction and media tools, the manifest, the Studio GPLv3 license, the
IrisDimensions dedication, icon notices and the shape-credit inputs.

## Package a release

Use a clean checkout of the exact AuramIris commit for both outputs. Run
the [Studio build guide](../tools/studio-web/README.md) through **Rebuild the
indexes and compile the browser** first. Generate the registry export,
Iris data archive and web site from this revision. The initial exporter jar
omits Studio. Only distribute the final jar with the unpacked site embedded.

Run the following blocks in one Bash shell from the AuramIris root. Use Git,
Python 3.12, unzip and shasum. Use JDK 21 for Forge with JDK 17 and 25
discoverable by Gradle. Offline builds require both Gradle distributions and
populated build caches. Keep the following absolute paths outside the adapter
build directory so they survive `clean`.

| Variable | Local input |
| --- | --- |
| `JDK21` | JDK 21 home |
| `OVERWORLD` | Original [Overworld 4024 ZIP](https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip), SHA-256 `e3001b2d516a16c916becd1d056c53d300799b58589494cef821987be30c3fa1` |
| `VANILLA` | Officially mapped Minecraft 1.20.1 jar from the exporter step |
| `STUDIO_WEB` | Unpacked `$work/web/studio-build` with `files.json` and `index.html` |
| `STUDIO_TAR` | Original `$work/studio.tar` from the pinned Studio revision above |
| `DEPS` | Extracted `dependencies/` directory from a matching source companion |

The [5.2.3 source companion](https://github.com/AuramMods/AuramIris/releases/download/v5.2.3/AuramIris-5.2.3-sources.zip)
has the same 97 locked inputs. Its SHA-256 is
`2877962cee841f3d47b9a33791478506c4fe30bf9ab654b05c40f14f4d322975`.
Extract only `dependencies/*` into an empty directory and point `DEPS` at
the resulting `dependencies` subdirectory. The packager checks each payload
against the current checkout's lock.

Set the shared Forge arguments for both checkout and extracted builds.

```bash
set -euo pipefail
export JAVA_HOME="$JDK21" ORG_GRADLE_PROJECT_useLocalVolmLib=false
forge_args=(--offline --no-daemon --max-workers=1 --no-parallel --no-watch-fs
  -PirisVersion=5.3.1 "-PstudioWebBuild=$STUDIO_WEB"
  "-PoverworldZip=$OVERWORLD" "-PvanillaJar=$VANILLA")
```

From the checkout root, build the release jar, run the Java 17 suite and
package the sources offline. Keep the Studio revision separate from the
AuramIris commit recorded in `COMMIT.txt`.

```bash
rev=$(git rev-parse --verify HEAD)
adapter=adapters/forge1201
studio_rev=8c2953629c908931c32347d971ad276f077238c3
(
  cd "$adapter"
  ./gradlew "${forge_args[@]}" clean
  ./gradlew "${forge_args[@]}" build engineSmoke17
)
mod="$adapter/build/libs/AuramIris-5.3.1.jar"
src="$adapter/build/libs/AuramIris-5.3.1-$rev-sources.zip"
GIT_NO_LAZY_FETCH=1 python3 -B "$adapter/tools/package_sources.py" "$rev" "$src" \
  --offline "$DEPS" \
  --studio-archive "$STUDIO_TAR" \
  --studio-revision "$studio_rev" \
  --studio-overlay "$adapter/tools/studio-web"
shasum -a 256 "$mod" "$src"
```

The script exports Git blobs with their original modes, a fixed timestamp and
no compression. It omits the Gitlink entry for `studio` and adds only the
explicitly verified Studio archive. It uses the source lock beside the running
script. Any change to that lock, the packager or the build must be committed
before producing a release pair. Working-tree edits, generated files and Git
metadata are outside the export.

Before distribution, verify the companion CRCs and revision. Compare the
embedded site byte for byte with the unpacked site and check the adapted
pack against its embedded digest. The original 4024 ZIP and the adapted
pack have different hashes.

```bash
unzip -tq "$src"
test "$(unzip -p "$src" COMMIT.txt)" = "$rev"
unzip -p "$src" "studio-source/studio-$studio_rev.sha256" | sed -n '1,4p'
python3 -B - "$mod" "$STUDIO_WEB" <<'PYTHON'
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile
import sys

site = Path(sys.argv[2])
prefix = "META-INF/auramiris/"
web = prefix + "studio/"
with ZipFile(sys.argv[1]) as jar:
    expected = {web + p.relative_to(site).as_posix(): p
                for p in site.rglob("*") if p.is_file()}
    actual = [n for n in jar.namelist() if n.startswith(web) and not n.endswith("/")]
    if sorted(actual) != sorted(expected):
        raise SystemExit("Studio file list differs")
    for name, path in expected.items():
        if jar.read(name) != path.read_bytes():
            raise SystemExit(f"Studio file differs {name}")
    jar.read(web + "index.html")
    jar.read(web + "files.json")
    digest = sha256(jar.read(prefix + "overworld-4024.zip")).hexdigest()
    if digest != jar.read(prefix + "overworld-4024.sha256").decode().strip():
        raise SystemExit("Adapted Overworld digest differs")
    print(f"Verified {len(actual)} Studio files and adapted Overworld SHA-256 {digest}")
PYTHON
unzip -p "$mod" META-INF/auramiris/NOTICE.txt
(cd "$adapter/build/iris" && ls -1 *.jar && cat META-INF/volmit/volmlib.properties &&
  sed 's|  jvmdowngrader-java-api-.*\.jar$|  ../tmp/java17Mod/api.jar|' \
    ../../tools/bundled-inputs.sha256 | shasum -a 256 -c -)
```

The source companion retains the earlier dependency lock and all previous
license coverage. It includes core and SPI inputs, VolmLib 1.1.0.9,
JvmDowngrader 2.0.1, native source archives, Maven source jars, the
Overworld adaptation scripts, the public-domain dedication, bundled notices and the
object baker inputs. A stock source archive cannot explain a locally modified
library or a modified Studio overlay.

## Rebuild and relink

Extract the companion in a new directory. Read `COMMIT.txt` and this guide.
The extracted tree has no Git history, so build identity fields can differ from
a checkout. Use the recorded AuramIris revision when reproducing the original
metadata. From the extracted root, use the Studio guide with
`AuramIris/` as its source root. Replace the Studio Git setup and archive
commands with a copy of the supplied `studio-source/studio-<revision>.tar`
at `$work/studio.tar`, then continue from the extraction step. Keep the
same local inputs and run the shared Forge arguments block above.
Return to the extracted root for the commands below. With cold
caches, allow network access for the build tools, Forge and Maven dependencies
and omit Gradle's `--offline` flag.

```bash
(cd AuramIris/adapters/forge1201 && ./gradlew "${forge_args[@]}" clean &&
  ./gradlew "${forge_args[@]}" build engineSmoke17)
```

To rebuild the relocated Java API, extract
`dependencies/JvmDowngrader-2.0.1.zip`, edit the desired implementation in its
`java-api` project and retain the version provider service descriptor. Build
its Java 17 classifier, then pass the resulting API jar to the adapter.

```bash
dg="$PWD/JvmDowngrader-3a561342fb09fbb19022e0f910d765e51e9711e9"
(cd "$dg" && sh ./gradlew :java-api:downgradeJar17)
api="$dg/java-api/build/libs/jvmdowngrader-java-api-2.0.1-downgraded-17.jar"
(cd AuramIris/adapters/forge1201 && ./gradlew "${forge_args[@]}" clean &&
  ./gradlew "${forge_args[@]}" "-PjvmDgApi=$api" build engineSmoke17)
```

The adapter uses that jar for conversion and shading. Inspect the affected
classes under `art/arcane/iris/auram/internal/compat/` and exercise the changed
code. Install the rebuilt mod beside `AuramTerrain-1.0.6.jar` in a Forge
47.4.10 instance only when a separate runtime test has been authorized.

## Reproduce Studio offline

The canonical reproducible recipe is packaged at
`AuramIris/adapters/forge1201/tools/studio-web/README.md` and duplicated in the
companion overlay snapshot. It uses the exact Studio revision above, a
standalone Dart 3.13.7 toolchain, Python 3.12 with `fonttools==4.69.1` and
`brotli==1.2.1`, and the locked `app/pubspec.lock` and `web/pubspec.lock`.
Use JDK 17 for the exporter and smoke tests, JDK 21 for the Forge adapter and
JDK 25 for the Iris root archive task.

For an offline replay, start with the pinned tar and populated tool caches.
Use the locked Pub packages and the local client and Forge jars. Export the
1.20.1 registry data and generate `iris.zip` for 5.3.1, world data version
3465, **before** generating the media indexes and compiling the browser.
The web packager uses the archive for the importer, applies the three patches
in order and verifies `files.json`. Pass the resulting `studio-build` directory
to the adapter as shown above.

The Studio build consumes local client and Forge jars only to generate indexes
and registry metadata. It does not redistribute either jar. Do not put client
or Forge jars, `iris.zip`, a browser site ZIP, Dart or Gradle caches, virtual
environments, secrets, pairing links or upstream generated outputs in the
source companion. The web source overlay, its licenses and the reproducible
commands are the distributable inputs.

The initial verified references are the Studio tar SHA-256 above, Iris data
archive SHA-256
`0893ffeb6d1313afe450b204f5c67d906d945a34fd71dd4e3332e7a7321ad1e7`, and
Studio build SHA-256
`85fc9a8f62f65a5780c9bb6176792e92987dceb31f08793dde49878aaa911c86`.
They are historical references and must not replace fresh hashes for a release.

## Reproduce the habitat atlas

The normal mod build uses the checked-in atlas. To regenerate the 169 shapes in
19 families, follow the object baker guide at
`../tools/objects/README.md#rebuild`. The input manifest pins the
IrisDimensions Overworld 4024 ZIP and each biome, recipe, theme and part. Use
the original archive bytes.

The offline baker uses Python 3.12, Java 17, the Forge 47.4.10 compile
classpath and AuramIris-5.2.2.jar with SHA-256
`03b4a74ba5d946755b2f4b787871a904dadc2bc628a5c06a038e07c51651ec55`. Keep
that earlier jar and its matching sources with the rebuild inputs. Use 5.3.1
for current runtime testing. Compare the generated atlas, dedication, manifest
and statistics against the Git export. If gzip differs, compare the
uncompressed SHA-256 in the baker guide.

## Source inventory and licenses

* `AuramIris/` includes core, SPI, the nested installer, both Gradle wrappers,
  the Forge adapter, tests and editable terrain data. The adapter staging
  scripts describe input selection, executor substitutions, remapping,
  conversion and shading.
* The production build adapts Overworld 4024 with `tools/overworld/` and
  exports the matching biome resources. The jar contains the adapted
  `META-INF/auramiris/overworld-4024.zip` and its SHA-256 sidecar. Supply
  the original ZIP separately for rebuilds.
* The legacy pilot manifest lists 52 JSON files for pack v4. Terrain and the two cave
  profiles account for 15, Plains Camp for 14, Old Burrow for 16 and Plains
  Stone Circle for seven. This includes the Iris loot sources. The first install
  sets height bounds and existing saves keep their own files.
* The pilot records `habitat_version` 2. The atlas, biome definitions,
  configured and placed object features, structures and sets, tags, modifiers,
  translations and converted chest tables are jar resources outside the
  installed pack. Minecraft and the other Auram mods are supplied separately.
* Keep the IrisDimensions public-domain dedication beside the atlas. The
  bundled notice records its archive URL, SHA-256, revision, biome variants,
  material substitutions, cave adjustments, site adaptations and the Studio
  source revision. Supply the original Overworld ZIP and earlier baker jar
  separately when regenerating the atlas.
* `dependencies/release-sources.lock` records SHA-256, relative path and source
  URL for every dependency file. GitHub ZIPs use full commit IDs. VolmLib is
  pinned to JitPack 1.1.0.9. JvmDowngrader includes shared code and build
  scripts in addition to the published Java API sources.
* For native rebuilds unpack `libdeflate-92e6a0d.zip` beneath
  `jlibdeflate/native/libdeflate/` and `lz4-d443718.zip` beneath
  `lz4-java/src/lz4/`. Their build files and JNI sources are in the parent
  archives.
* Maven sources include generated Java. Caffeine also includes its JavaPoet
  generators and Gradle logic. The dependency directory is for inspection,
  modification and reconstruction. It is not a Gradle cache.
* Retain the original component notices. Paralithic 0.8.1 carries its MIT
  grant and a README naming GPLv3. VolmLib's JSON utilities credit JSON.org.
  The Studio GPLv3 license, IrisDimensions dedication, icon Apache notice and
  shape credits remain in the Studio source overlay.

## Offline repeat

From the same release checkout, extract the completed companion's
dependencies into fresh scratch. Reuse the same revision, Studio tar and
tracked overlay. The packager requires a new destination. Compare the two
source ZIPs byte for byte.

```bash
repeat=$(mktemp -d)
unzip -q "$src" 'dependencies/*' -d "$repeat"
GIT_NO_LAZY_FETCH=1 python3 -B "$adapter/tools/package_sources.py" "$rev" \
  "$repeat/repeat.zip" --offline "$repeat/dependencies" \
  --studio-archive "$STUDIO_TAR" \
  --studio-revision "$studio_rev" \
  --studio-overlay "$adapter/tools/studio-web"
cmp "$src" "$repeat/repeat.zip"
```

If an upstream ZIP is regenerated, its digest can change. Use retained verified
inputs for the release and investigate any difference before updating the
source lock. This source-preparation change does not provide the separate
AuramTerrain source, the local Minecraft or Forge jars, the Overworld ZIP, JDKs,
Dart packages or populated dependency caches. Those remain explicit release
inputs.
