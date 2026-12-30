# Iris habitat object atlas

The Forge adapter uses 169 surface shapes in nine habitats. They come from [Iris Overworld release 4024](https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip), whose public-domain dedication is preserved in IrisDimensions-license.md beside the atlas. [sources.json](sources.json) records the archive and input SHA-256 values, biome placements, seed, source mask and rejection reasons. [stats.csv](stats.csv) records each retained grid, its donor index and packed runtime index, dimensions, roles, material counts, losses and SHA-256. These are available shapes. Placement rates and actual fit depend on the scheduler and terrain.

The table follows the on-disk family order. Heights and horizontal offsets are in blocks relative to first air. Feet are solid cells on the bottom plane.

| Habitat | Family | Shapes | Heights | Max horizontal offset | Solid feet | Cells per shape |
|---|---|---:|---:|---:|---:|---:|
| Temperate Plains | FIELD_OAK | 8 | 12–15 | 13 | 17–22 | 869–1239 |
| Temperate Plains | BOULDER_NEST | 10 | 4–6 | 8 | 39–56 | 101–189 |
| Temperate Plains | BARE_ROCK | 8 | 1–3 | 9 | 52–109 | 64–183 |
| Osaka Violet Forest | WISTERIA | 12 | 12–14 | 8 | 6–12 | 237–436 |
| Osaka Violet Forest | LEANING_WISTERIA | 10 | 10–12 | 10 | 5–12 | 209–288 |
| Calcite Peaks | CHALK_NEEDLES | 8 | 13–16 | 7 | 59–83 | 356–515 |
| Calcite Peaks | CHALK_OUTCROP | 10 | 4–7 | 8 | 44–105 | 130–431 |
| Umbrella Savanna | UMBRELLA_THORN | 12 | 11–13 | 10 | 9–11 | 202–340 |
| Skyreach Pines | SKYREACH_PINE | 8 | 26–36 | 8 | 20–27 | 447–790 |
| Cambian Drift | DRIFT_MAST | 6 | 41–57 | 7 | 16–22 | 442–498 |
| Tropical Plains | MANGO_TREE | 12 | 12–16 | 9 | 12–19 | 540–857 |
| Mesa Hoodoos | HOODOOS | 8 | 12–13 | 7 | 16–36 | 176–400 |
| Autumn Tundra | GOLDEN_LARCH | 10 | 26–36 | 7 | 7–12 | 491–656 |
| Umbrella Savanna | YOUNG_UMBRELLA_THORN | 8 | 5 | 4 | 3–6 | 31–61 |
| Skyreach Pines | HIGHLAND_NEEDLES | 8 | 12–16 | 8 | 60–91 | 337–513 |
| Cambian Drift | SNAPPED_DRIFT_MAST | 1 | 13 | 15 | 18 | 343 |
| Tropical Plains | JUNGLE_STONES | 12 | 2–4 | 9 | 45–129 | 69–241 |
| Mesa Hoodoos | WINDOW_ARCH | 8 | 14–16 | 11 | 70–114 | 602–977 |
| Autumn Tundra | YOUNG_LARCH | 10 | 10–15 | 3 | 1–2 | 58–82 |

## Rebuild

Run from the Forge adapter directory. The reference bake used Python 3.12, Temurin 17.0.17+10, the Java 17 core from AuramIris-5.2.2.jar (SHA-256 `03b4a74ba5d946755b2f4b787871a904dadc2bc628a5c06a038e07c51651ec55`), and a plain text file containing the OS-separated Forge 47.4.10 compile classpath. The harness compiles only GrowObjects.java in a temporary directory and invokes the core offline.

```sh
python3 -B tools/objects/bake.py /path/to/overworld.zip "$JAVA_HOME" \
  /path/to/AuramIris-5.2.2.jar /path/to/forge-classpath.txt /tmp/iris-object-bake
cmp /tmp/iris-object-bake/habitats.ioa.gz src/main/resources/auram/objects/habitats.ioa.gz
cmp /tmp/iris-object-bake/IrisDimensions-license.md src/main/resources/auram/objects/IrisDimensions-license.md
cmp /tmp/iris-object-bake/stats.csv tools/objects/stats.csv
cmp /tmp/iris-object-bake/sources.json tools/objects/sources.json
```

Gzip compression may differ between zlib versions. The reference file has 109,013 compressed bytes. The 254,765 decompressed bytes have SHA-256 `a3e2add889c72981218b6b5f7992ad7f627174fad2539e319a0c7af492fcd178`. The first 91,559 bytes match the original 66-shape atlas exactly, including the IOA1 header.

## Growth and surface cut

The script expands references recursively, including the shortened tree child paths. GrowObjects uses VariantRecipe.draw with ParamFiller, PartGrower and EdgeJoiner. Each draw uses the original number of variants and the first long from RNG(recipe seed + 7919 × donor index). The harness paints the roles with weighted unseeded IrisMaterialPalette noise and the height, UP and PartNoise rules in these recipes. It uses stand-ins to tell EdgeJoiner which painted blocks are firm. Mesa palettes follow BlockChoice.at. For band width b above zero, sample at floorDiv(y,b) and add 31 times that band index to the palette seed.

Keep authored X/Z offsets and Y ≥ 0. Skip below-ground roots, root extension, surface decorations, fixtures, carpet and stair/slab smoothing. The atlas stores quarter turns. Random mirror placement is outside this bake. The following adaptations keep the 1.20.1 shapes stable.

- Replace 220 exposed red sand cells in hoodoos and window arches with orange terracotta to prevent falling blocks.
- Use biome-tinted jungle leaves for 945 orange and 1,523 yellow poplar leaves absent in 1.20.1. Keep existing jungle and mangrove leaves. The two poplar shades now share a tint, subject to biome blending.
- Recompute leaf distances by six-face traversal from wood through all leaf species. Trim 42 original wisteria tips, one drift mast leaf and three snapped mast leaves beyond distance six. Wisterias retain 1,904 hanging bloom cells. All retained leaves are dry and nonpersistent.
- Reject four drift masts without a central foot and seven snapped masts with disconnected wood or offsets over 15. The retained source masks are 0x279 and 0x80 respectively, with bit zero denoting the first donor variant. All other draws remain. Each retained tree has one connected trunk network rooted at the center. Every rock component reaches a foot.

## Decode and place

IOA1 stores big-endian fields. After four ASCII magic bytes each family starts with an int32 recipe seed and uint8 packed variant count. Each variant has a uint16 cell count followed by signed X, unsigned Y, signed Z and unsigned palette index, one byte each. Cells are ordered by solids before leaves, then Y, X, Z. There are no mask bytes in the atlas. Enumerate retained donor indices in ascending order to recover packed indices.

| Codes | Materials in order |
|---|---|
| 0–5 | Oak and dark oak wood, each X/Y/Z |
| 6–16 | Stone, andesite, cobblestone, mossy cobblestone, coarse dirt, grass block, moss block, calcite, diorite, tuff, white terracotta |
| 17–40 | Oak, azalea, jungle and cherry leaves, each distance 1–6 |
| 41–49 | Acacia wood, spruce wood and stripped dark oak wood, each X/Y/Z |
| 50–73 | Acacia, spruce, dark oak and mangrove leaves, each distance 1–6 |
| 74–81 | Terracotta, orange, red, light gray, brown and yellow terracotta, deepslate and cobbled deepslate |

Use ObjectAtlas.shape(family, variant, quarterTurns) with packed variant in [0, family.variants()). One positive turn maps (x,z) to (−z,x) and swaps X/Z timber axes relative to each species base code. Bounds are inclusive. Check every foot before footCount(), every destination before size(), then write in order. Solids end at solidCount(). Some leaves also touch the bottom plane. A rock origin may be empty. Radius plus a one-block update halo fits within the center chunk and its eight neighbors. Callers still need region, height, biome, ground support, obstacle and structure checks. The Java smoke entry is art.arcane.iris.auram.objects.ObjectAtlasSmoke on the adapter's engineSmoke17 classpath.
