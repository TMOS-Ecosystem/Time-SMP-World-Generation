# Time WorldGen (`twg`)

Fabric mod for **Minecraft 26.3** that ships a version-pinned world generator:
terrain, caves and biome *layout* are a port of
**[Larion World Generation](https://github.com/ViciousBadger/larion-world-generation)**
by Badgerson (Apache-2.0) — everything else (biomes, features, structures) is
pure vanilla. The rest of this mod is the **TWG system**: a set of pins and
gates that make sure an update can never silently change or cut the world.

- Source: <https://github.com/TM-Forge/Time-SMP-World-Generation> (`main`)
- **Licence: the combined work — this mod, its jar and everything in it — is
  distributed under GPL-3.0-or-later** (full text in `LICENSE`).
  The vendored **Larion World Generation** files remain **Apache License 2.0**
  under their original author (`LICENSE.larion`, Copyright 2024 Badgerson):
  Apache-2.0 code may be incorporated into a GPL-3 work, and those files keep
  their licence text, the author credit (`fabric.mod.json`, above) and the
  statement of every change in
  [`docs/larion-modifications.md`](docs/larion-modifications.md)
  (each vendored/modified file + every forced schema conversion).
- Build: JDK 25, `./gradlew build` (CI: `.github/workflows/build.yml`).

## World contract (`spec/world.json`)

| key | value |
|---|---|
| `min_y` | **-128** |
| `height` | **640** (build range -128 … 512, `top_y` 512) |
| `logical_height` | **640** |
| `sea_level` | **63** |
| data pin | sha256 of all 114 shipped `data/**` files |
| golden | 16 fixed coordinates, control seed **2026**, epsilon 0 |
| peak | highest `WORLD_SURFACE` heightmap recorded at pin time |

## Lava sea at the bottom (y -128 ... -119)

The floor of the world is not dry: **the bottom ten block layers are a lava
sea**, `y = -128` through `y = -119`, with `y = -118` and above following the
normal fluid rules.

- `NoiseChunkGeneratorMixin` replaces vanilla's `NoiseBasedChunkGenerator.createFluidPicker`.
  Vanilla hardcodes its bedrock-lava level at `-54`, which is ten blocks above
  its `-64` floor; the mixin keeps that same *"ten blocks above the bottom"*
  rule but reads the bottom from the dimension, so a world with `min_y = -128`
  gets `-128 + 10 = -118`. On a vanilla-depth world it computes `-54`, exactly
  what vanilla hardcodes (`docs/larion-modifications.md`, sections 3 and 4.3).
- The aquifer answers every sample below `y = -118` with lava, whatever the
  noise says. That is the point of the mixin: without it, a world that reaches
  down to -128 would leave vanilla's `-54` line in place and drown every deep
  cave in lava.
- At `y >= -118` the picker falls back to the dimension's default fluid -
  water at `sea_level = 63` - subject to the usual aquifer `barrier` and
  `fluid_level_floodedness` noise, so deep caves above the lava line are dry
  unless floodedness says otherwise.
- Lava also reaches higher up on purpose: the cave carvers
  (`larion:overworld/caves/lava_rivers*`, `lava_river_flood`) carve lava
  rivers and pools through the cave system well above the floor.
- History: Larion's own setting was `lava_level: above_bottom 8` (-120 in a
  -128 world); the 26.3 codec dropped the field, so the mixin's `minY + 10`
  (-118) is what ships now - two blocks above Larion's line.

In short: **-128 ... -119 lava, -118 ... 62 dry or flooded per the aquifer,
water from `sea_level` (63) up**, plus whatever lava the cave carvers put
wherever they run.

### How Larion generates lava (upstream: [ViciousBadger/larion-world-generation](https://github.com/ViciousBadger/larion-world-generation))

Three independent mechanisms, all carried over from Larion v4.3.x:

1. **The aquifer's fluid picker** - `common/src/main/java/com/badgerson/larion/mixin/NoiseChunkGeneratorMixin.java`
   injects `NoiseBasedChunkGenerator.createFluidPicker` and replaces vanilla's
   hardcoded bedrock-lava line (`-54`) with `minY + 10`. Everything an aquifer
   fills below that line is lava; above it the dimension's default fluid
   (water at `sea_level`), subject to `barrier`/`fluid_level_floodedness`.
   Larion's comment: *"allowing for deeper caves without them being flooded"*.
2. **The cave carver's own lava line** - `configured_carver/cave.json`
   (and `cave_extra_underground.json`) carry `"lava_level": {"above_bottom": 8}`,
   so a tunnel carved below `bottom + 8` (-120 here) is filled with lava by the
   carver itself. That is a *second, lower* line than the aquifer's -118;
   26.3 dropped `lava_level` from the carver codec, so on this branch only the
   aquifer line survives (two blocks higher than upstream - see
   `docs/larion-modifications.md` 4.1).
3. **Lava rivers under the surface** - `density_function/overworld/caves/`:
   `lava_river_flood.json` is a `range_choice` on `minecraft:y` that switches
   the whole river system **on only between y -128 and -64**; inside that band
   `lava_rivers.json` (a `flat_cache`/`cache_2d` spline over `ridges_folded`
   and the three noise fields `lava_rivers_a/b/c`) lays the river out along the
   world's ridges, and `lava_river_noodle.json` + `lava_river_noodle_height.json`
   give the tunnel its winding cross-section. `final_density.json` carves them
   only where `sloped_cheese` is out of range (below the terrain shell), and
   mechanisms 1 and 2 then fill the carved space with lava.

So: **rivers are carved first (only in the bottom 64 blocks, along the ridges),
the aquifer and the carver decide what the carved space is filled with**, and
the -118/-120 pair is where the two fill rules disagree by two blocks.

## The four pins (decision D3)

1. **Data pin** — `tools/gen_datapin.py` writes the sha256 manifest;
   `DataPin` re-hashes every shipped `data/**` file at mod init and refuses to
   start on a single flipped byte, a missing file or an extra file (fail-closed).
2. **Contract lock** — `ContractLock` asserts, before the first chunk
   generates, that the loaded `dimension_type` / `noise_settings` registries
   equal the spec, and re-checks the created overworld level after startup.
3. **Golden column** — `/twg pin` records heights at 16 fixed coordinates for
   the control seed; `/twg golden` compares them with epsilon 0. This catches
   a Minecraft bump that changes *meaning* (noise, schema semantics) while
   every hash stays intact.
4. **Peak pin** — `/twg pin` records the highest saved heightmap;
   `/twg peakcheck` decodes heightmaps straight from the region files and
   fails if the terrain on disk exceeds it (or warns if the summit has not
   been generated yet).

`/twg pin` writes the repo spec when run in the dev layout
(`run/../spec/world.json`), and `<game dir>/twg-spec-world.json` anywhere
else. On later boots golden/peak are read from that local file — contract and
manifest always come from the jar, so a local pin can never mask a data-pin
mismatch.

## Commands (permission level 4)

| command | what it does |
|---|---|
| `/twg status` | contract vs live world, data pin, golden/peak inventory, pregen state |
| `/twg verify` | re-run the data pin against the running jar |
| `/twg pin` | write golden column + peak pin into `spec/world.json` (commit it) |
| `/twg golden` | compare live heights at the pinned coordinates (control seed only) |
| `/twg peakcheck` | decode saved heightmaps from disk vs the pinned peak |
| `/twg pregen info [radius]` | on-disk chunk counts + the exact Chunky command set |

Pregen itself is deliberately **not** shipped: use
[Chunky](https://github.com/pop4959/Chunky) — `/twg pregen info` prints the
ready-made commands (default radius 2000 blocks ≈ 63 001 chunks ≈ 1.6–3 GiB).

## Gates

| gate | what | where |
|---|---|---|
| G1 | `./gradlew build` passes | build |
| G2 | every JSON `type` exists in a 26.3 registry | `tools/migrate_larion_data.py` |
| G3 | every reference resolves from the roots (router/material rule/carvers/noise) | `tools/migrate_larion_data.py` |
| G4 | contract == loaded registries + level | `ContractLock` (runtime) + `ContractSpecTest` |
| G5 | one flipped data byte → startup fails closed | `DataPin` (runtime) + `DataPinTest` |
| G6 | `/twg pin`, `/twg golden`, `/twg peakcheck` on a real world | `tools/gate_g6.sh` (RCON) |
| G7 | no biome files shipped; biome set == pinned vanilla 26.3 | `BiomePurityTest` |
| G8 | all of the above, in order, before release | checklist below |
| G9b | every shipped density function evaluates **numerically identical** to its 1.21.1 original (52 pairs, 12 sample points, stub noise) | `tools/df_equiv.py` |
| G10 | world pin: content-only update auto-accepts; terrain/contract change blocks the boot (full reference: [`docs/world-pin.md`](docs/world-pin.md)) | `WorldPin` (runtime) + `WorldPinTest` |

G8 order: `python3 tools/migrate_larion_data.py` (must report OK + no changes)
→ `./gradlew build` (G1, G2/G3 audit, G4/G5/G7 unit tests)
→ `bash tools/gate_g6.sh` (G6 on `run/world_twg`, control seed 2026)
→ manual G5 spot check if data changed (flip a byte, expect the crash,
revert).

## Branch `26.2`

A build for Minecraft **26.2** is developed on branch [`26.2`](../../tree/26.2).
It does **not** compile yet: 26.3 restructured world generation (a new
density-function sampling API, the `material`/steep-condition system), so 26.2
support is a code port rather than a wider version range, and the world
contract has to be re-pinned for 26.2 - the terrain will not be identical to
26.3's. What exactly differs, and the work order, is in
[`docs/mc-26.2.md`](docs/mc-26.2.md).

## Bumping Minecraft to the next version

1. Bump `mcVersion` (and the Fabric API property) in `gradle.properties`;
   run `./gradlew build`. Fix compile errors in the ported Java first —
   the vendored Larion files must stay diffable against tag `v4.3.0`.
2. Re-run `python3 tools/migrate_larion_data.py` — it is idempotent and
   re-audits **G2** (registry ids) and **G3** (references) against the new
   schema. New mandatory fields or renamed types show up as errors here.
3. Diff the vanilla datapack for the new version against
   `docs/larion-modifications.md`: any conversion listed there that Mojang
   changed again must be re-verified (this document is the contract for what
   was already decided once).
4. `./gradlew build` → **G1/G4/G5/G7** unit gates.
5. `bash tools/gate_g6.sh` → **G6**. A `golden` FAIL means the *meaning* of
   worldgen changed even though every hash matched — investigate before
   touching the pin. Only after understanding the delta:
   `python3 tools/gen_datapin.py` (data changes) and/or re-run `/twg pin`
   on the control world (**re-pin is a conscious, committed decision** —
   decision D4: the pin taken first on 26.3 defines "not cut").
6. `python3 tools/df_equiv.py` — must report `0 difference(s)` (G9b: data
   value-parity against the 1.21.1 originals; catches float-rounded or
   structurally wrong migrations that schema audits cannot see).
7. Deploy, then on the live server run `/twg verify` — a content update
   is accepted automatically (history recorded); a **TERRAIN MISMATCH**
   means the bump would cut the world: stop and roll back instead.
   Full update-round reference (tiers, decision matrix, recovery):
   [`docs/world-pin.md`](docs/world-pin.md).
8. G8 checklist, then tag and release.

Never edit `data/**` without regenerating the manifest (step 5's
`gen_datapin.py`) — the server will refuse to start otherwise, by design.
