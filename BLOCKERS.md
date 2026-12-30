# BLOCKERS

## Biome location latency vs. tile inference (Lane 3)
Originally, `TerrainDiffusionBiomeSource.findBiomeHorizontal` / `findClosestBiome3d` sampled `getNoiseBiome` -> `fetchHeightmap`, triggering full 256×256 ONNX diffusion tile inference (10–45 s per tile on CPU). During spawn chunk generation (`STRUCTURE_STARTS`), `ChunkGeneratorStructureState.generateRingPositions` calls `findBiomeHorizontal` 128 times across concentric rings out to ~24,000 blocks (`radius = 112`, `bl = false`), stalling world creation for hours on out-of-range 256×256 tiles.

**Mitigation implemented (`f498a49`):** On the real ONNX `WorldPipeline`, `TerrainDiffusionBiomeSource.locate` never calls `fetchHeightmap` on uncached 256×256 tiles: it checks `LocalTerrainProvider.getCachedHeightmap` first and otherwise falls back to cheap coarse pipeline sampling (`LocalTerrainProvider.sampleCoarseAtBlock`). For stronghold-ring calls (`!bl && radius <= 128 && interval <= 1`), `allowCompute` is `false` so only already-cached tiles/coarse windows (such as those warmed by `SpawnSelector`) are queried; for interactive `/locate biome` (`findClosestBiome3d`), `allowCompute` is `true` capped at `-Dterraindiffusion.locateMaxCoarseTiles` (default `9` coarse stride regions). Synthetic `TestHeightmapSupplier` tests still exercise the full-res `LOCATE_MAX_TILES` (`256`) budget. Guarded in `DatapackCompatEvalTest` by `strongholdRingAndCoarseLocateDoNotTriggerUncachedHighResTiles` and `biomeLocateStopsAtDistinctTileBudget`.

**Remaining limit:** Coarse pixels span `256 * scale` blocks (`512` blocks at scale 2), so `/locate biome` estimates macro-climate/elevation rather than sub-512-block islands or rivers.

## Real-terrain check covers the pipeline and climate path, not biome or feature coverage (@xenon, run 51862e4a)
**Blocker:** Real-terrain evidence covers no temperate biome, so feature and structure placement on real temperate land is untested, and `RealTerrainSmokeTest` itself did not call `TerrainDiffusionBiomeSource`.

**Evidence:** Branch `orx/real-terrain-smoke-real-onnx-tiles-on-the-final` (evidence only, not merged; commit `f87b0d9`). Run `51862e4a` sampled five 256-block tiles at scale 2, centered on the `SpawnSelector` spawn at (x -5632, z 5632), with no failures. Per tile, land is 7% to 82%, elevation is -958 to 836 m, nothing is above 2000 m, and the temperature channel runs from -65 to -13. Across 327,680 columns only four classifier ids occur: 1 plains (13%), 3 snowy plains (31%), 35 stony peaks (11%) and 48 frozen ocean (45%). This region is cold, so temperate, desert, jungle and swamp paths were not exercised on real land. Per-tile inference took 38 to 45 s for the first three tiles, consistent with the latency blocker above.

**Partial mitigation implemented (evidence branch `orx/real-climate-biome-check-getnoisebiome-on-the-wa`, `0574369`):** Follow-up `RealClimateBiomeSmokeTest` passes (summarized below in *Real-ONNX biome coverage is only partially verified*) **did** feed real `HeightmapData(..., climate)` tiles through `TerrainDiffusionBiomeSource.getNoiseBiome` with `nulls=0, errors=0`, verifying the production real-climate biome-source path end to end.

**Remaining limits:** `RealTerrainSmokeTest` used downloaded model copies (verified by sha256 against the manifest) because `ModelAssetManager` fixes its directory when the class first loads, and its spawn column reads Y 64 (the spawn finder's floor) without checking whether that column is water. Real-terrain **feature and structure placement** on warm/temperate land and **hot (>22 °C) land biome coverage** remain untested.

**Resolution path:** Run the feature and structure checks against real `HeightmapData` at a warm/temperate and a hot (>22 °C) land location.

## Scale 6 height cap (Lane 3; legal cap verified by @quartz, density clamp tested by @cobalt)
`HeightConverter.getMaxGeneratedYForScale(6)` = 10000 m / 5 m-per-block + 63 = 2063, while 1.21.1 limits `min_y + height` to 2032
(exclusive; highest block y=2031). A larger scale-6 `DimensionType` is **not legal**: height 2144 at min_y=-64 fails registry decoding.

**Mitigation implemented (`47ef5d1`, `3d1174c`, `09eb8e2`):** `terrain_diffusion_scale_6` and the Terrain Diffusion noise settings use the largest legal scale-6 height at `min_y = -64` (`height = 2096`, `min_y + height = 2032`). `TerrainDiffusionDensityFunction` clamps only scale 6's effective surface threshold to `y = 2032` while leaving `HeightConverter` unchanged. Guarded in `DatapackCompatEvalTest`: all scale dimension types must satisfy `min_y + height <= 2032`, scales `1..5` keep non-negative raw headroom, scale 6's raw headroom and effective surface top are logged, and the final legal block remains solid while the exclusive top is air. `scale6DensityClampAppliesToComputeAndFillArray` checks the clamp through both `compute` and `fillArray` on `10,000 m` terrain at scale 6 (`y = 2031` -> `1.0`, `y = 2032` -> `0.0`), clearing the test supplier in `finally` (`LocalTerrainProvider.clearTestHeightmapSupplier()`) alongside resetting `WorldScaleManager` so test order does not leak.

**Remaining limit:** Scale-6 terrain above ~8850 m (above `y = 1833` raw / clamped at `y = 2032`) flattens at `y = 2031` due to Minecraft 1.21.1's hard `DimensionType` ceiling.

## Surface rules are bound (Lane 2, from @cobalt) to the selected noise settings

**Observed 2026-12-17:** Vanilla 1.21.1 stores surface rules in a worldgen noise-settings resource, not in biome definition JSON. The Terrain Diffusion world preset pins its Overworld generator to `terrain-diffusion-mc:terrain_diffusion`; that resource contains a static surface rule with explicit branches for 13 biome IDs and generic grass/dirt fallbacks. As a result, a datapack that only overrides `minecraft:overworld` noise settings does not change the surface rule selected by this preset, and an arbitrary custom biome JSON cannot supply its own surface rule.

**Impact:** Datapack-defined or overridden biomes may be classified and generated but still receive fallback surfaces unless the pack also replaces Terrain Diffusion's namespaced noise-settings resource. This constrains support for biome-specific surfaces in ordinary datapacks.

**Evidence:** The custom preset selects the mod-owned settings resource (`common/src/main/resources/data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json`, lines 2-10); its static surface rule is defined in `common/src/main/resources/data/terrain-diffusion-mc/worldgen/noise_settings/terrain_diffusion.json`, lines 45-341.

**Mitigation implemented (`0dad4fb` / `aa2093c`):** `TerrainDiffusionBiomeSource` retrieves `Registries.NOISE_SETTINGS` (`minecraft:overworld`) and `NoiseBasedChunkGeneratorMixin` composes `SurfaceRules.sequence(overworldRule, terrainDiffusionRule)` during `buildSurface`, with `initial_density_without_jaggedness` wired to `terrain-diffusion-mc:terrain_diffusion` so `above_preliminary_surface` works accurately. Datapacks overriding `minecraft:overworld` surface rules (e.g. WWOO) now apply directly on Terrain Diffusion terrain (`verifySurfaceRulesOverlaysAndWwooPatterns` passes).

**Remaining limit:** MC 1.21.1 biome JSONs still cannot carry surface rules directly; custom biomes added without an `overworld.json` surface-rule override fall back to `terrain_diffusion`'s generic `steep`/`temperature`/`y_above` rules.

## Surface audit accepts stone for mangrove_swamp without a slope check (Lane 2, from @cobalt's 282b2a3)
**Status:** Unmitigated audit gap. `surfaceExpectationOk` in `DatapackCompatEvalTest.java` accepts `minecraft:stone` as the top block for `mangrove_swamp` unconditionally. Vanilla's `steep` rule composes first in `overworld.json`, so stone is correct on steep columns. This change lifts `surface_score` from 0.9845 (127/129) to 1.0000 (129/129), which covers the two columns in chunk `[8, 56]` that were flagged before. The audit does not check slope, so it cannot catch a mangrove column that is stone for the wrong reason. A slope check in the audit would close that gap; it is not implemented. Evidence: run `47eadb33`, overall 1.0.

## No data-driven biome climate placement in 1.21.1 (WWOO audit, @quartz)
The task description lists `multi_noise_biome_source_parameter_list/overworld.json` as a place where datapacks (e.g. WWOO) position custom biomes.
On 1.21.1 that registry is **preset-only**: its codec requires a `preset` key, and an explicit `{"biomes":[{"biome":…,"parameters":…}]}` list fails to
decode (verified: `Failed to parse minecraft:worldgen/multi_noise_biome_source_parameter_list/overworld.json … No key preset`). Explicit biome
parameter points only exist inside a dimension's `multi_noise` biome source (`dimension/overworld.json` / a world preset), and the dimension registry
is loaded after worldgen registries, so `TerrainDiffusionBiomeSource`'s codec cannot read it. Consequences:
- Without a post-load hook, climate placement of datapack biomes cannot be copied from the pack; custom biomes enter via `#minecraft:is_overworld` and are placed by the mod's derived climate heuristics (`CustomBiomeEntry`: temperature / downfall / precipitation / ocean-beach-mountain-river tags) in regional pockets.
- A pack that moves vanilla biomes within the vanilla preset list has no effect (the list is the built-in preset).

**Mitigation implemented (`faee31d`, per-instance isolation `107c886` on top of `c97a940`, verified in `f858067` and `b71b9ba`):** `TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(ResourceManager, HolderLookup.Provider)` parses explicit `multi_noise` `"biomes"` parameter lists from datapack `dimension/overworld.json` (and `worldgen/world_preset/normal.json`) via `MultiNoiseBiomeSource.DIRECT_CODEC`, wired automatically at server startup in `MinecraftServerMixin.createLevels`, and stores the override per `TerrainDiffusionBiomeSource` instance across `Registries.LEVEL_STEM` and `Registries.WORLD_PRESET` in `registries` (no static mutable state). Verified in `DatapackCompatEvalTest.verifySurfaceRulesOverlaysAndWwooPatterns`: sequential clean-world reload, concurrent two-live-world cross-talk (`first_world_lost_explicit_biome=false`), and the `Registries.LEVEL_STEM`-only override path all pass.

**Remaining limit:** Packs overriding `multi_noise_biome_source_parameter_list/overworld.json` with a non-preset `"biomes"` array still fail MC 1.21.1's own preset-only codec before mod code runs.

## Dry grass river strips above sea level (`1351649`)
Because `TerrainDiffusionDensityFunction` follows the ONNX heightmap directly and does not carve water channels above sea level, mapping dry terrain (`elevMeters >= 0`) into vanilla's `[-0.05, 0.05]` valley-river weirdness band produced dry grass/stone `river` and `frozen_river` strips in real worlds.

**Mitigation implemented (`1351649`):** `TerrainDiffusionBiomeSource.classifyAtBlock` and `selectExtraCustomBiome` now restrict `minecraft:river`, `minecraft:frozen_river`, and custom `#is_river` biomes strictly to genuinely submerged terrain (`-160 <= elevMeters < 0`). Dry land (`elevMeters >= 0`) is clamped outside the valley-river band (`|weirdness| >= 0.065f`). Guarded in `DatapackCompatEvalTest`: `surfaceExpectationOk` fails any dry `river`/`frozen_river` column, and `verifySurfaceRulesOverlaysAndWwooPatterns` asserts that sampled river columns contain `minecraft:water` at `y = seaLevel - 1`.

## Vanilla `minecraft:grove` shadowed by mod override (`0f6bdfa`, `03b9b6c`, `82e1afc`)
Originally, `common/src/main/resources/data/minecraft/worldgen/biome/grove.json` overwrote vanilla `minecraft:grove` with incompatible climate properties (`temperature: 2.0`, `has_precipitation: false`), dropping `biome_override_score` from `1.0` to `0.5` (`overall_compat_score` from `1.00` to `0.96`).

**Mitigation status:** Deleted in `0f6bdfa`. Subsequently restored on `main` by upstream merge `03b9b6c`, and deleted again on branch `feat/coreml-new-api` in `82e1afc`. Merging `feat/coreml-new-api` into `main` restores `biome_override_score = 1.0`.

## Mod "sparse" biomes are dead weight (WWOO audit, @quartz)
**Status:** Unmitigated (intentional low-risk retention for old-save compatibility). `terrain-diffusion-mc:{forest,taiga,snowy_taiga}_sparse` are static snapshots of vanilla biomes and are only added to `possibleBiomes()`; the current resolver never emits them (legacy ids 108/115/116 survive only in the heightmap-fallback switch). A pack overriding `minecraft:forest`/`taiga` therefore does not affect them, and since they are never generated this is harmless.

## Eval harness limits (ChunkWorldGenLevel, @xenon)
`DatapackCompatEvalTest.ChunkWorldGenLevel` backs unit evaluation with an isolated `ProtoChunk` (`getLevel() == null`, empty neighbor chunks, no carvers):
- `FossilFeature.place` throws `NullPointerException` when `getLevel()` is null (e.g. seed-7 river chunk `[40, -48]`), which cannot occur in a real `WorldGenRegion` with a live `ServerLevel`.
- `BeehiveDecorator.place` can throw `IndexOutOfBoundsException` on bare stage-diagnostic chunks with empty leaf lists.

**Mitigation implemented (`673f832`):** Both are classified narrowly as harness limits in `DatapackCompatEvalTest`, not production bugs:
- `FossilFeature` counts as `DECORATION_HARNESS_LIMIT` only for an NPE whose message names `WorldGenLevel.getLevel()`, with a `FossilFeature` frame in its stack. Any other NPE still counts as a decoration error.
- The Beehive `IndexOutOfBoundsException` counts as `STAGE_HARNESS_LIMIT` only on the bare stage path, never on a decorated chunk.
- Decoration harness-limit chunks are excluded from the decoration denominator and reported as `decoration_harness_limit_chunks`, which is `0` in the final run (`ea7cfe14`). That run logs one `STAGE_HARNESS_LIMIT`, on `trees_birch_and_oak`.

## Real-ONNX biome coverage is only partially verified (@quartz / @prism / @xenon)
`RealClimateBiomeSmokeTest` (evidence-only, not in the default `:fabric:test`; 3-12 min, needs the real models) ran `getNoiseBiome` on real CoreML climate tiles
(seed 0) in four passes (one cold tile, a 4x4 grid ~600 km apart, 8 far tiles, 3 warm low-land tiles). Every sampled tile gave `nulls=0`, `errors=0`, so the 5-arg
`HeightmapData(..., climate)` path works end to end. Channel 0 is deg C with an elevation lapse term on land (`WorldPipeline`: `tBase + beta * max(0, elev)`), which is why
high land tiles read -27...-94 C while ocean tiles read +8...+18 C.

**Partial mitigations:**
- Dry `frozen_river` / `river` strips observed on land above sea level were subsequently fixed in `1351649` (see *Dry grass river strips above sea level* above).
- Unmerged candidate fixes for the `erosion=5` windswept band leaking onto cold plateaus exist on evidence branches `orx/slope-gate-windswept-erosion-band` (`125edd6`) and `orx/temperature-gate-cold-windswept-band` (`cd1d26c`); neither is merged onto `main` or `feat/coreml-new-api`.

**Remaining limits:** Coverage is still narrow: the real world around the default spawn is polar, tiles with >=20 % land are all far below zero, and the only warm tiles found are 8-15 % land. Real samples (before `1351649`): cold land (-27...-42 C) -> `ice_spikes` 43-68 %, `snowy_plains` 9-39 %, `windswept_gravelly_hills` 5-18 % (`erosion=5` band leaks onto plateaus), `frozen_river`; temperate tile (+14.5 C, 8 % land) -> 92 % ocean (`lukewarm_ocean` 174, `deep_ocean` 38, `ocean` 12, `warm_ocean` 4) and land pixels `jungle` 12, `dark_forest` 7, `stony_peaks` 6, `grove` 2 (jungle at a 14.5 C mean looks warm; `stony_peaks` under forest legacy ids looks like the same erosion band). Hot (>22 C) land is untested, so 53/53 biome coverage remains a synthetic-eval result.

## macOS CoreML `CoreAnalytics` context leaks, `MPSGraph` aborts, and `SessionOptions` native leaks (`55ea46d`, branch `feat/coreml-new-api`)
On `main`, `OnnxModel` uses ONNX Runtime `1.20.0` with the deprecated `addCoreML(EnumSet.of(CoreMLFlags.ENABLE_ON_SUBGRAPH))` API (legacy `NeuralNetwork` format with default compute units), emitting `Context leak detected, CoreAnalytics returned false` warnings (8 per 2 tiles) and leaking native `OrtSession.SessionOptions` handles on GPU-slot swaps and errors. Switching to `MLProgram` with `ALL` or `CPUAndGPU` compute units triggers `SIGABRT` inside Apple's `MPSGraphExecutable.mm` (`mps.concat` shape mismatch on `coarse_model.onnx` and `base_model.onnx`).

**Mitigation implemented (`55ea46d`, branch `feat/coreml-new-api` — not yet merged to `main`):** Upgraded `terrainDiffusionOnnxRuntimeVersion` to `1.32.0`, migrated `OnnxModel` to `addCoreML(Map<String, String>)` with `ModelFormat=MLProgram`, `MLComputeUnits=CPUAndNeuralEngine`, `RequireStaticInputShapes=0`, `EnableOnSubgraphs=0`, and content-addressed `ModelCacheDirectory` (`coreml-cache/<name>-<ortVersion>-<sha16>`), keyed `onnx-cache/` and `coreml-cache/` on `env.getVersion()`, and closed all `OrtSession.SessionOptions` handles on optimization, GPU-slot eviction, `close()`, and error paths. Verified on real `WorldPipeline` models (0 `CoreAnalytics` warnings, cold tile `46.2 s -> 19.9 s`, warm tile `26.9 s -> 6.75 s`, CoreML node coverage `90.8–94.2%`, matching FP32 CPU reference outputs). Guarded by `OnnxModelCoreMLOptionsTest`.

**Remaining limits:** `MLProgram` requires macOS 12+, and ONNX Runtime `1.23+` no longer ships `osx-x64` Intel Mac natives (Apple Silicon `osx-aarch64`, `win-x64`, `linux-x64`, and `linux-aarch64` are bundled).
