# AuramIris 5.3.3 for Forge 1.20.1

**Normal remains the default.** Choose **Auram Iris** for a new world using the adapted IrisDimensions Overworld 4024 pack.

**Try Studio** — As the owner of a private single-player Normal or Iris world, run `/iris studio` in the Overworld. Click **[Open Iris Studio]** and choose **Pair** in the browser on this computer. Keep the world open and the one-time link private.

Use Minecraft Java 1.20.1, Forge 47.4.10 and Java 17. Install `AuramIris-5.3.3.jar` and `AuramTerrain-1.0.7.jar` together in `mods/` on client and server. Replace older copies and keep the rest of Auram. Studio requires an Iris JAR with browser assets.

## Start a new world

- **Single-player** — Choose **Create New World → World → Auram Iris**. The preset starts with **Bundled Overworld**.
- **Dedicated server** — Set an unused `level-name` and `level-type=irisworldgen:auram` in `server.properties` before the first start. This selects the bundled pack.

Iris replaces only the Overworld generator. **Back up the whole save before upgrading.** Changing `level-type` or updating JARs does not convert a world. Generator and mod updates can affect newly generated chunks. See [legacy pilot saves](#legacy-pilot-saves-only) for older Iris worlds.

Use `/iris` or `/iris help` for help. `/iris status` shows the current dimension's generator, biome source and Iris activity, including from the console. In an Iris Overworld, `/iris here` shows your terrain profile, raw bed and water data and in-game biome. At unloaded chunk boundaries the biome may be unavailable.

## Edit a pack in Iris Studio

Run Studio commands directly in chat as the local owner. No cheats are needed. Dedicated servers, LAN sessions, guests, consoles and command blocks cannot use Studio.

1. Pair using `/iris studio` or `/iris studio open`. The first session copies the bundled pack into your `overworld` project. Your profile shares that project across worlds. The open world supplies the preview seed. Other Iris packs are unsupported here.
2. In **Iris → Iris checks**, enter **Chunk X** and **Chunk Z** and choose **Generate chunk**. Use signed chunk indices from −1875000 to 1874999. For a quick chat sample, `/iris studio preview -1 0` reports the top non-air block and Iris biome at that chunk's center.
3. Edit a file in **Pack**. **Draft saved** means the browser saved your draft locally. In **Iris → Server changes**, review the changes, resolve conflicts and choose **Apply to server** once. This saves the project and reloads the isolated preview. The running world's generator and chunks stay untouched.
4. **Apply can take several minutes with the full Auram pack.** Wait for **Applied** and **Studio world reloaded**. Check `/iris studio status` for the ready revision. Generate the same chunk again and check **Applied revision** in the preview.

The link grants local read and edit access. Never share the URL or screenshots of it. Run `/iris studio stop` to revoke access or `/iris studio` for a fresh link. Leaving the world or opening it to LAN also ends the session.

### Try a terrain edit

**Generate chunk** uses the Iris engine before native decoration. Browser maps and 3D world views are estimates. For textures, use **Textures offline → Choose client JAR** with the original Minecraft Java 1.20.1 client JAR.

1. For this example, open a world with seed `104729`. In Studio, generate chunks (0, 0) and (−1, 0).
2. In `biomes/ocean/dark-depth-ocean.json`, change the `underwater` generator's `min` from `-80` to `-48` and `max` from `-70` to `-38`. Apply, regenerate and compare the seabed below the water. Chat may still show water at Y 62.
3. To undo, restore both original values and apply again. Any export made before undo keeps its own copy.

In a standalone Studio preview test, all 512 seabed columns rose. Median floor height went from Y 4 to 12 in (0, 0) and Y 10 to 17 in (−1, 0). Undo restored every sampled block and biome. In-game results can differ after modded generation.

### Recover from a failed preview reload

If **Applied** appears with **Studio world not reloaded**, Studio saved the edit but cannot preview or export that revision. Fix the error in the editor, then use **Iris → Server changes → Apply to server** again. Wait for **Studio world reloaded** and regenerate the chunk.

- **Water level** — The adapted pack requires water at Y 62. If changing it to 61 was your last edit, choose **Undo**. Otherwise open **Pack → Dimension → Design → Geography → Edit build limits**, set **Sea level** to `62` and choose **Apply limits**. Keep the floor at `-64` and the exclusive ceiling at `1024`.
- **Missing biome** — Changing `skyColor` from `#B0B8E2` to `#B0B8E3` in `biomes/estranged/candlewood-grove.json` gives Candlewood Grove a new biome ID. Restore `#B0B8E2`. You can still change the `woodland` height range from 9–31 to 13–35. New registrations require rebuilt biome resources and a restart.

### Use an export in a new world

1. Finish applying your edits. Check that the preview's **Applied revision** matches the start of the revision in `/iris studio status`. Run `/iris studio export`. This checks world bounds, biome definitions and tags. Browser-only changes stay out of the export.
2. Wait for the chat confirmation. Record the revision, fingerprint and preview seed. An identical export can reuse an earlier recorded seed. Stop Studio and leave the world.
3. With the same profile, choose **Create New World → World → Auram Iris → Customize**. Select the row whose **Revision** and **Pack** match the first 12 characters of the revision and fingerprint respectively.
4. To match the recorded seed, click **Copy seed**. Confirm the row with the button labeled **Use** followed by the revision prefix. Paste the copied seed on the **World** tab. Selecting a pack alone leaves the seed unchanged.
5. After data pack changes, **Re-Create** or a failed export copy, recheck **Customize** before creating the world. For stock terrain choose **Bundled Overworld → Use bundled**.

## Backups and recovery

Keep the entire save, including `iris/`. Back up projects and exports separately. Paths below start in the game instance or the indicated save.

| Location | Contents |
| --- | --- |
| `iris/studio/<owner UUID>/packs/overworld/` | Applied project shared by that profile's worlds |
| `iris/studio/<owner UUID>/exports/<fingerprint>/` | Verified export with `manifest.json` and `overworld/` |
| `<save>/iris/overworld-4024/<cache slot>/overworld/` | Verified bundled pack for a stock Iris world |
| `<save>/iris/runtime/overworld/` | Iris engine data for the 4024 world |
| `<save>/iris/generation/epochs/<fingerprint>/pack/` | Exact pack copied into a new world from an export |

The saved `auram_pack` is `overworld` for bundled terrain or `studio-v2-<fingerprint>` for an export. An exported pack is copied into the new save. Later edits, exports and undo operations leave that copy unchanged. Reopening uses the save's own copy without Studio. If it is missing or damaged, restore the exact snapshot from backup. Keep edits out of the save.

## What to expect in Auram

Iris generates terrain, layers, caves and objects from Y −64 through 1023. Native structure and feature passes still run. The biome source preserves modded selections, Deep Dark, Lush Caves, Dripstone Caves and some vanilla regions. Your biome can differ from the Iris preview. Features requiring particular biomes or materials may be rare or absent.

The following observations come from earlier 5.3.0 candidates tested with Auram. Sampled blocks and biomes matched across the first restart in nine Iris and ten Normal chunks. Iris and modded biomes coexisted in the Iris sample. Iris stayed inactive in Normal. These samples do not establish full progression or coverage across seeds.

- **Proving Halls** use custom trial spawners, vaults and keys for 1.20.1. Four sampled spawners and one vault kept their expected settings across a server restart. The test did not cover combat, key use or rewards. Barrels replace loot-bearing pots and tridents substitute for maces.
- **Structures** — A dedicated server located an airship village, an Ancient City and a stronghold from YUNG’s Better Strongholds. All three retained their recorded pieces after restart. The stronghold contained all 12 inward-facing End portal frames, with no eyes installed. Player access, activation and travel remain untested.
- **Witchery Dream** listed 147 possible biomes on both Iris starts. Normal listed 417 on creation and 148 on restart. Only Normal included `terramity:scorched_caves` after restart. The effect on play is unknown.
- **Exploration** can be slow. Distant chunks took minutes to generate in one test and Streams Reflowing reported water-check timeouts.

## Optional StreamsReflowing currents

With StreamsReflowing 2.17.5 installed, Iris contributes a current layer for water in authored Overworld channels, cascades and waterfalls. Direction follows the downstream reach even on level stretches. Iris leaves ponds, banks, other fluids and legacy pilot worlds alone. Existing StreamsReflowing currents take priority at overlaps.

For currents with Iris owning terrain, set `generateStreams=false`, `generateLakes=false`, `vanillaWaterFlow=true` and `flowVanillaRivers=true` in StreamsReflowing. The last two options keep its flow calculation and client updates active. The bridge does not change these settings, place blocks or load chunks. Other StreamsReflowing versions skip the bridge because the layer layout is version-specific.

## Legacy pilot saves only

For older Iris worlds without `auram_pack`, preserve `<save>/iris/packs/auram/` and the saved `habitat_version` marker.

| Marker | Usual pack | Pilot content |
| --- | --- | --- |
| Missing or 0 | v2 or earlier | No Iris habitat selection. v2 adds coastal channels. |
| 1 | v3 | Three habitats, Plains Camp and sealed tunnels |
| 2 | v4 | Nine habitats, three sites, sealed tunnels and High Passes |

With cheats or operator permission, try `/locate biome irisworldgen:temperate_plains` or `/locate structure irisworldgen:plains_camp` on markers 1 and 2. Marker 2 with v4 adds `/locate structure irisworldgen:old_burrow` in plains and `/locate structure irisworldgen:plains_stone_circle` in forests. Searches have limited range.

See the [pilot object atlas](tools/objects/README.md), [biome survey](docs/biome-survey.md) and [content probe](docs/content-probe.md). Use disposable worlds for probes that generate chunks. Reports can contain the seed.

## Building and licensing

Follow the [Studio and Forge build guide](tools/studio-web/README.md) to reproduce the site, package the adapter and run the Java 17 smoke suite. Supply `-PstudioWebBuild` with the unpacked site path for the final build.

See [release sources and relinking](docs/release-sources.md), [Overworld credits and adaptations](src/main/resources/META-INF/auramiris/NOTICE.txt) and the [IrisDimensions dedication](src/main/resources/META-INF/auramiris/IrisDimensions-license.md).
