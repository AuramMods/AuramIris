# Build Iris Studio for AuramIris on Forge 1.20.1

Run these Bash blocks in order from the **AuramIris checkout root** in one
shell. The Forge adapter uses its own Gradle 8 wrapper with JDK 21. Its
staging step and the Studio archive use the repository's Gradle 9 wrapper
with JDK 25. Install both JDKs and JDK 17 for the exporter and smoke tests.
Make all three discoverable by Gradle, and set `JDK17`, `JDK21` and `JDK25`
to the absolute JDK home directories.

Use Git, tar, patch, Python 3.12 with venv, and standalone
[Dart 3.13.7](https://dart.dev/get-dart/archive) on PATH. For the local inputs,
set these environment variables to absolute paths outside the adapter build directory.

| Variable | Input |
| --- | --- |
| `CLIENT` | Original Minecraft Java 1.20.1 client JAR from your launcher installation |
| `FORGE` | [Forge 1.20.1-47.4.10 universal JAR](https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.10/forge-1.20.1-47.4.10-universal.jar) |
| `OVERWORLD` | Original [Overworld 4024 release ZIP](https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip) |

The media generator verifies both original JARs by SHA-256. The adapter
verifies the pack ZIP. Keep game binaries and populated caches local.

## Prepare the pinned Studio source

The Studio submodule can be shallow or configured to skip updates. Fetch the
exact compatible commit into a separate repository so the checkout stays
unchanged. If the commit already exists locally, replace the two Git setup
commands (`git init` and `git fetch`) with `studio="$root/studio"`. The output directory survives the
adapter's `clean` task.

```bash
set -euo pipefail
root=$(pwd -P)
adapter="$root/adapters/forge1201"
tools="$adapter/tools/studio-web"
mkdir -p "$root/build"
work=$(mktemp -d "$root/build/studio-web.XXXXXXXX")
version=5.3.0
rev=8c2953629c908931c32347d971ad276f077238c3
studio="$work/studio.git"
git init --bare "$studio"
git -C "$studio" fetch --depth=1 "$(git config -f .gitmodules submodule.studio.url)" "$rev"
git -C "$studio" archive --format=tar --prefix=studio/ "$rev" > "$work/studio.tar"
tar -xf "$work/studio.tar" -C "$work"

python3 -m venv "$work/venv"
source "$work/venv/bin/activate"
python3 -m pip install fonttools==4.69.1 brotli==1.2.1
(cd "$work/studio/app" && dart pub get --enforce-lockfile)
(cd "$work/studio/web" && dart pub get --enforce-lockfile)
```

The first setup needs access to the dependencies. The packager resolves the
same two lockfiles offline using the same Pub cache. For cached Gradle builds
add `--offline` to `flags` below. Keep the same `version` for the exporter,
archive and final mod. Change it when targeting another adapter release.

## Export the native registry and placement tables

The exporter needs a vanilla 1.20.1 JAR with official class names and game
resources. The verified build used an existing officially mapped 1.20.1
vanilla JAR from Loom. To reuse one, set `VANILLA` to its absolute path.
Otherwise the adapter provides `mapVanillaForExport` when `-PvanillaJar`
is absent. The original `CLIENT` has different class names.

```bash
export JAVA_HOME="$JDK21"
export ORG_GRADLE_PROJECT_useLocalVolmLib=false
flags=(--no-daemon --max-workers=1 --no-parallel --no-watch-fs --console=plain --stacktrace)
cd "$adapter"
if [[ -z ${VANILLA:-} ]]; then
  ./gradlew "${flags[@]}" mapVanillaForExport
  VANILLA="$work/client-official.jar"
  cp build/intermediates/vanilla/client-official.jar "$VANILLA"
fi

forgeArgs=("${flags[@]}" "-PirisVersion=$version" "-PoverworldZip=$OVERWORLD" "-PvanillaJar=$VANILLA")
./gradlew "${forgeArgs[@]}" clean
./gradlew "${forgeArgs[@]}" testClasses java17Mod stageSmokeGenerator

build="$adapter/build"
lookup=$(cat "$build/iris/lookup.txt")
all=$(cat "$build/tmp/java17Mod/classpath.txt")
game=${all%:"$lookup"}
mod="$build/libs/AuramIris-$version.jar"
classes="$build/classes/java/test:$build/classes/java/main"
runtime="$classes:$mod:$build/smoke/generator:$VANILLA:$game"
registries="$work/registries"
(cd "$work" && "$JDK17/bin/java" -Xverify:all -Xmx1g -Djava.awt.headless=true \
  -cp "$runtime" art.arcane.iris.auram.studio.ForgeStudioRegistries "$registries")
```

This first adapter build compiles the test exporter against mapped Forge
and creates the Java 17 mod without Studio. The shell removes the converter's
lookup suffix to recover the game libraries. The runtime follows
`engineSmoke17` order, with the Forge generator override before vanilla
and the remaining game libraries last. The separate JVM writes
`registries.json`, `placed-blocks.json` and `block-joins.json`.

## Generate the matching Iris archive

Use the **repository root** wrapper for this step. The init script targets
Minecraft 1.20.1, world data version 3465, while keeping the shared runtime
on Java 21. It compiles the TeaVM browser module and passes it and the
three exported files to `StudioDataExport`.

```bash
archive="$work/iris.zip"
(cd "$root" && JAVA_HOME="$JDK25" ./gradlew "${flags[@]}" \
  -I "$adapter/gradle/forge-studio.init.gradle" -Prelease -PirisRuntimeJava=21 \
  "-PirisVersion=$version" "-Pforge1201RegistryDir=$registries" \
  "-Pforge1201StudioArchive=$archive" :probe:forge1201StudioData)
```

## Rebuild the indexes and compile the browser

Copy only the patches. Generate `media.gz`, `land.gz` and Forge's original
`CREDITS.txt` and `LICENSE.txt` into the overlay consumed by the packager.
The indexes contain client byte ranges and hashes, plus Forge tags and
release metadata. The browser reads textures from a client JAR selected
locally by the player.

```bash
mkdir "$work/overlays"
cp "$tools"/overlays/*.patch "$work/overlays/"
python3 -B "$tools/tools/forge_media.py" --client "$CLIENT" --forge "$FORGE" \
  --iris-data "$archive" --out "$work/overlays/20-webmedia/files"
python3 -B "$tools/tool/package_web.py" --source-archive "$work/studio.tar" \
  --revision "$rev" --patch-overlay "$work/overlays" --iris-data "$archive" \
  --output "$work/web"
```

The patches apply in order `10-webnames`, `20-webmedia`, `30-previewui`.
The media patch builds on the block alias tests. The packager supplies
`IRIS_DATA` to Studio's importer, compiles three workers and the main Dart
entry point serially, then verifies the site against `files.json`.

## Package the mod and run the Java 17 smoke suite

Pass the unpacked site directory, including `files.json`, to the **adapter**
wrapper. The separate clean removes the initial mod without removing the site.

```bash
cd "$adapter"
forgeArgs+=("-PstudioWebBuild=$work/web/studio-build")
./gradlew "${forgeArgs[@]}" clean
./gradlew "${forgeArgs[@]}" build engineSmoke17
printf 'Mod written to %s\n' "$mod"
```

`stageStudioWeb` and `processResources` put the site under
`META-INF/auramiris/studio/` in `build/libs/AuramIris-5.3.0.jar`. Keep
`iris.zip`, the site ZIP and the packaging receipt outside the mod.

## Reference results and licenses

For an optional source comparison, run the following against the original
65-path manifest. The initial build used Python 3.12.9 and zlib 1.2.12.
Compression versions can change the index bytes.

```bash
python3 -B "$tools/tool/reconstruct.py" --source-archive "$work/studio.tar" \
  --overlay "$work/overlays" --manifest "$tools/manifest.json"
```

These initial SHA-256 values are historical references only. Registry
changes, including Proving Halls, and the Iris source revision can change
the archive and compiled site. Regenerate both from the same checkout.

| Initial file | SHA-256 |
| --- | --- |
| `studio.tar` | `290ac075813b0f43bbbb12555ef210fe67e0d53a27b2459a9368978b7622b673` |
| `iris.zip` | `0893ffeb6d1313afe450b204f5c67d906d945a34fd71dd4e3332e7a7321ad1e7` |
| `studio-build.zip` | `85fc9a8f62f65a5780c9bb6176792e92987dceb31f08793dde49878aaa911c86` |

Preserve the [Studio GPLv3 license](LICENSE), [template dedication](IrisDimensions-license.txt),
shape credits, Forge LGPL 2.1 and credits, and the icon and font notices
when distributing the modified Studio sources and site.
