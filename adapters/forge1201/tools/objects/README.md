# Iris habitat object atlas

The seven surface object families come from [Iris Overworld release 4024](https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip). The archive publishes its public-domain dedication in IrisDimensions-license.md, preserved beside the atlas. The archive SHA-256, exact recipe placements, reference paths and individual SHA-256 hashes are in [sources.json](sources.json). [stats.csv](stats.csv) records each drawn variant, retained geometry, and loss counts. Coverage is limited to objects in the table. Scheduling and fit are separate from the atlas.

| Habitat | Family | Shapes | Heights | Max horizontal offset | Solid feet | Cells per shape |
|---|---|---:|---:|---:|---:|---:|
| Temperate Plains | FIELD_OAK | 8 | 12–15 | 13 | 17–22 | 869–1,239 |
| Temperate Plains | BOULDER_NEST | 10 | 4–6 | 8 | 39–56 | 101–189 |
| Temperate Plains | BARE_ROCK | 8 | 1–3 | 9 | 52–109 | 64–183 |
| Osaka Violet Forest | WISTERIA | 12 | 12–14 | 8 | 6–12 | 237–436 |
| Osaka Violet Forest | LEANING_WISTERIA | 10 | 10–12 | 10 | 5–12 | 209–288 |
| Calcite Peaks | CHALK_NEEDLES | 8 | 13–16 | 7 | 59–83 | 356–515 |
| Calcite Peaks | CHALK_OUTCROP | 10 | 4–7 | 8 | 44–105 | 130–431 |

## Rebuild

Run from the Forge adapter directory with Python 3.12, Java 17 and a plain text file containing the OS-separated Forge 47.4.10 compile classpath. Supply the **5.2.1** AuramIris mod jar, SHA-256 `8259ede62e3c8c7f2c74e577620fe59e1f0334db4acc495ec773eb59de616035`. The packaged Iris core contains the Java 17 version of its procedural classes. The reference bake used Python 3.12.9 and Microsoft Java 17.0.15.

```sh
python3 -B tools/objects/bake.py /path/to/overworld.zip "$JAVA_HOME" \
  /path/to/AuramIris-5.2.1.jar /path/to/forge-classpath.txt /tmp/iris-object-bake
cmp /tmp/iris-object-bake/habitats.ioa.gz src/main/resources/auram/objects/habitats.ioa.gz
cmp /tmp/iris-object-bake/IrisDimensions-license.md src/main/resources/auram/objects/IrisDimensions-license.md
cmp /tmp/iris-object-bake/stats.csv tools/objects/stats.csv
cmp /tmp/iris-object-bake/sources.json tools/objects/sources.json
```

The compressed resource is 40,176 bytes. Decompressed SHA-256 is `47164d5b112c41662d2156a5233e92922086f527439b44b9f3b6c9681e6d0df4`. Gzip compression can vary across zlib versions.

The tool expands the donor part and theme snippets, runs VariantRecipe.draw with ParamFiller, then PartGrower and EdgeJoiner. The RNG matches ProceduralVariants and ObjectBaker with first long from RNG(recipe seed + 7919 × variant). As in AuramTerrain's redwood tools, stand-ins answer whether each cell is firm for joining. GrowObjects applies the subset of MaterialPainter used by these recipes, including height and open-top tests, PartNoise patches and the weighted unseeded IrisMaterialPalette generators. This is an offline bake. It does not need a running game.

The surface cut keeps original offsets at Y ≥ 0 and leaves the supporting ground intact. There are no buried roots, tree extensions, fixture decorations, surface tufts, carpet or stair/slab smoothing. Coordinates stay relative to the recipe origin. Wisteria keeps the twisting or leaning dark oak stems, oak crowns, azalea accents and downward jungle-leaf bloom clusters flecked with cherry leaves. Their violet tint depends on the Osaka foliage color and biome blending. Six-face breadth-first distances include paths through other leaf species. Forty-two unsupported wisteria tips were trimmed, retaining 1,904 bloom cells across 22 variants. The longest continuous vertical bloom strand in every variant is five or six blocks. Each tree is connected to the central wood at Y=0. Separate rock and rubble components each reach Y=0. Decorative effects, survival and interaction with other features still depend on actual placement and world updates.

## Consume

Use `ObjectAtlas.shape(family, variant, quarterTurns)` with variant in [0, family.variants()). Rotation 1 maps (x,z) to (−z,x) and exchanges X/Z timber axes. Shapes are cached immutable arrays with indexed offsets and canonical block states. Bounds are inclusive, height is maxY + 1. Anchor Y is first air. Test support for [0, footCount), check all [0, size()) destinations, then write the complete shape in order. Solids end at solidCount(). Some azalea leaves also touch Y=0. A rock origin can be empty. The radius plus a one-block shape update halo fits inside the center and its eight immediate neighbors when anchored in the center chunk. Callers still need actual region, height, biome, support and obstruction checks.

IOA1 uses big-endian fields. After the four ASCII magic bytes, each family in table order starts with its int32 recipe seed and uint8 variant count. Each variant starts with uint16 cell count, then four bytes per cell in signed X, unsigned Y, signed Z, unsigned palette index order. Wood indices 0–5 are oak then dark oak, each X/Y/Z. Indices 6–16 are full rock and soil blocks in bake.py ROCK order. Indices 17–40 are oak, azalea, jungle and cherry leaves, each at distance 1–6, nonpersistent and dry. The Java smoke entry is `art.arcane.iris.auram.objects.ObjectAtlasSmoke.main` on the adapter's engineSmoke17 classpath. It checks all four orientations against real vanilla block states.
