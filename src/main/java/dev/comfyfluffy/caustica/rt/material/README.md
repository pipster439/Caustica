# Materials, Textures, and Emission Metadata

## Overview

This package compiles block-atlas and authored entity LabPBR/normal/emission textures into canonical GPU material pages, builds and publishes the bindless Vulkan material descriptor table, evaluates emission heuristics/semantics, decodes LabPBR specular parameters, and loads JSON material override rules.

## Interface

- `RtBlockMaterials`: Singleton `INSTANCE` compiling block/entity LabPBR inputs into canonical pages (`Entry`, `reset`, `prepareAll`, `bindPages`, `entry`, `preparedEntries`, `preparedResourceEntries`, `destroy`, package-private `blockSprites`, `logicalTextureName`, `maxLodFor`, `inverseExtent`).
- `RtMaterialPageTexture` (package-private): Manages one RGBA8 Vulkan material page image, VMA allocation, image view, and semantic mip upload (`view()`, `destroy()`).
- `RtMaterialTextureData` (package-private): `CHANNELS=4`, `Level(width, height, surface0, normalAo, surface1)`, `srgbToLinear`, `mipChain`, `reduce`, `unorm8`.
- `RtMaterialRegistry`: Singleton `INSTANCE` with constants `MODEL_OPAQUE=0`, `MODEL_WATER=1`, `MODEL_DIELECTRIC=3`, `FEATURE_SPEC=1`, `FEATURE_NORMAL=2`, `FEATURE_HEURISTIC_EMISSION=4`, `FEATURE_STOCHASTIC_ALPHA=16`, `FEATURE_OVERRIDE_ROUGHNESS=32`, `FEATURE_OVERRIDE_METALNESS=64`; methods `defaultEmissionLuminanceCdM2()`, `rebuild`, `requireSnapshot`, `epoch`, `isReady`, `tableAddress`, `entityFallbackId`, `withStochasticAlpha`, `resolveEntityTexture`, `resolveEntitySprite`, `destroy`; nested `Snapshot` (`epoch`, `waterId`, `lavaId`, `materialCount`, `material`, `emissionGrid`, `resolve` overloads).
- `RtMaterials`: `Profile` enum (`DEFAULT`, `METAL`, `GLASS`, `SMOOTH`, `WATER`, `LAVA` with `roughness()`, `metalness()`), constants `WATER_ROUGH`, `LAVA_ROUGH`, `ENTITY_ROUGH=0.64f`, and `roughness(BlockState)`, `profile(BlockState)`, `metalness(BlockState)`.
- `RtMaterialDesc`: Immutable record `(model, source, features, roughness, metalness, ior, transmission, emissionSource, emissionStrength, emissionSummary)` with enums `Source` (`OVERRIDE`, `LAB_PBR`, `HEURISTIC`, `NEUTRAL`), `EmissionSource` (`NONE`, `LAB_PBR`, `HEURISTIC_MASK`, `STATE_UNIFORM`), and record `EmissionSummary(averageR, averageG, averageB, integratedLuminance, coverage)` (`NONE`, `emissive()`).
- `RtMaterialAbi`: Constants `TERRAIN_PRIM_FLOATS=12`, `TERRAIN_PRIM_BYTES=48`, `checkedPrimitiveCount`, `requireTriangleParity`.
- `RtMaterialOverrides`: `FORMAT=2`, `EMPTY`, `load()`, package-private `parse(JsonObject, Identifier)`, `rules()`, nested `Rule` record with matcher/apply helpers.
- `RtMaterialDiagnostics`: `reportAtlas(...)` logging atlas compilation statistics.
- `RtLabPbr`: CPU reference decoder `decodeSpec(red, green, blue, alpha, albedoR, albedoG, albedoB)` returning `Specular(roughness, metalness, f0r, f0g, f0b, emission, sss)`.
- `RtDielectrics`: `GLASS_IOR=1.52f`, `WATER_IOR=1.333f`, `ICE_IOR=1.309f`, and `iorForSprite(Identifier)`.
- `RtEmissionHeuristic` (package-private): `compile(float[] linearRgba)` and `summarize(float[] linearRgba, float[] mask)` returning `Result(mask, summary)`.
- `RtEmissionGrid`: Immutable 16×16 emission grid (`SIZE=16`, `r/g/b/weight(cx, cy)`, `cellIndex(float)`, nested package-private `Builder`).
- `RtEmissionSemantics`: Resource-epoch proof (`analyze()`, `permits(sprite)`, `maxStateLight(sprite)`, `spriteCount()`, `emittingStates()`, `failedStates()`).

## Invariants

- `RtBlockMaterials`: Candidate pages decode at `max(albedo, spec, normal)` frame dimensions (block sprites use the top-left square frame), resampling smaller maps with box/area filtering in linear physical/semantic space; normal tangent Y is stored in the +V (top-down image row) convention. Normal maps whose alpha varies by at least 2/255 set `FEATURE_HEIGHT`, enabling height-based parallax in `closest-hit`. Page size is 32 with no authored candidates, else `max(2048, nextPowerOfTwo(largest + 2*GUTTER))` clamped to `MAX_PAGE_SIZE=8192`; cells align to `PACK_ALIGNMENT=8` with `GUTTER=8` border replication across main-page mip levels `0..3`; candidates sorted by height desc, width desc, name asc; throws `IllegalStateException` if main plus tail page count exceeds `materialPageCapacity`. Mips beyond level 3 are packed into per-sprite tail strips in 512×512 tail pages (`MaterialHeader.tailInfo`) so semantic mips converge to 1×1; strips wider than half a tail page clamp the sprite to the main-page LOD cap. `FEATURE_SPEC` suppresses `FEATURE_HEURISTIC_EMISSION`. Fallback entry uses page 0 with `features=0`, `maxLod=0`, `tailInfo=0`, roughness 1, f0≈0.0392. `entries` is an `IdentityHashMap` keyed by sprite identity.
- `RtMaterialPageTexture`: Levels must be non-empty; image is `RGBA8_UNORM` 2D optimal with `mipLevels=levels.size()`, `arrayLayers=1`, `samples=1`, `SAMPLED|TRANSFER_DST`; transitions `UNDEFINED → TRANSFER_DST_OPTIMAL → GENERAL`; `destroy` is idempotent; constructor cleans up on failure and always destroys staging buffer.
- `RtMaterialTextureData`: `Level` requires `width > 0`, `height > 0`, and all three channel arrays of length `width * height * 4` (checked via `Math.multiplyExact`); `resample` applies a separable area/box filter with clamped linear reconstruction for upscaling; `reduce` halves dimensions with `ceil`, reconstructs/averages/renormalizes normals, applies Toksvig variance to roughness, and clamps channels to `[0,1]`.
- `RtMaterialRegistry`: Variant index is `(profileOrdinal * 2 + glassVariant) * 2 + emittingVariant`; header order is fixed (neutral fallbacks, water, lava, entity fallback, sorted block sprite variants, block-conditional overrides, sorted entity resource headers); dynamic records append up to `max(64, sprites + entityResources*3)` extra slots; table size must not exceed `Integer.MAX_VALUE`. Snapshot is immutable and published via volatile swap; old table destroyed after publication. Packed header layout: features bits 0..7, 16-bit fixed emission strength bits 8..23, `maxLod` bits 24..31. `compileDesc`: `MODEL_DIELECTRIC` forces roughness `0.0025`, transmission `1.0`; `MODEL_WATER` uses `WATER_IOR` and transmission `1.0`; `MODEL_OPAQUE` uses `ior=1.0`, transmission `0.0`; emission precedence `LAB_PBR > HEURISTIC_MASK > STATE_UNIFORM > NONE`. `withStochasticAlpha` and `resolveEntitySprite` are synchronized, append-only, and flush mapped buffer writes.
- `RtMaterials`: Roughness values are linear GGX alpha; classification order is metal sounds → `METAL`, `SoundType.GLASS` → `GLASS`, smooth block set → `SMOOTH`, else `DEFAULT`; `WATER`/`LAVA` exist only for fluid singletons.
- `RtMaterialDesc`: Validates non-null enums/summary, finite `[0,1]` roughness/metalness/transmission, finite `ior > 0`, finite `emissionStrength >= 0`; `EmissionSummary.emissive()` requires `integratedLuminance > 0 && coverage > 0`.
- `RtMaterialAbi`: `checkedPrimitiveCount` requires non-negative float count divisible by 12; `requireTriangleParity` requires non-negative index count divisible by 3 matching primitive count.
- `RtMaterialOverrides`: `format` must equal 2; `match.sprite` required, `match.block` optional; `model` in `{opaque, water, dielectric}`; roughness/metalness/transmission factor in `[0,1]`, `ior > 0`; explicit roughness/metalness set `FEATURE_OVERRIDE_ROUGHNESS`/`FEATURE_OVERRIDE_METALNESS` so the rule remains authoritative over LabPBR page channels; `emission.strength` is rejected (removed), `emission.color_source` must be `albedo`, out-of-range `strength_cd_m2` clamped to `[0, 65504]` with warning. Rules sorted block-specific before sprite-wide, then by source ID; per-resource parse errors are logged without aborting load. Entity matching applies only to sprite-wide rules.
- `RtLabPbr`: `roughness = (1 - red)^2`; green `< 229.5` dielectric (`f0=green`), `229.5..237.5` predefined metal index `round(g)-230`, `>= 237.5` custom metal (`f0=albedo`); alpha `255` means no emission else `a/254`; blue `> 64.5` gives `sss=(b-65)/190`.
- `RtEmissionHeuristic`: Requires `linearRgba.length % 4 == 0`; mask is `clamp01(luma^3 * alpha)` when `luma >= 0.1` else `0`; `summarize` requires `linearRgba.length == mask.length * 4` and returns `NONE` if total energy `<= 0`.
- `RtEmissionGrid`: 16×16 row-major grid `{r,g,b,weight}`; `Builder.build` averages non-empty cells and returns `null` when total summed cell mean weight `<= 0`; `cellIndex` clamps to `[0, 15]`; `r/g/b/weight` do not bounds-check.
- `RtEmissionSemantics.analyze`: Scans `BuiltInRegistries.BLOCK` states with `lightEmission > 0` and `RenderShape.MODEL`, probing 8 deterministic variants per state; collects max light emission per `TextureAtlasSprite` identity; per-state exceptions increment `failedStates` without aborting.

## Side Effects

- `RtBlockMaterials` allocates/uploads GPU `RtMaterialPageTexture` images via `RtMaterialPageTexture` (3 per page), reads resource-pack resources/native images, executes parallel decode on `ForkJoinPool`, binds pages via `pipeline.setMaterialPage`, and logs via `CausticaMod.LOGGER`.
- `RtMaterialPageTexture` allocates VMA images/views, uploads staging buffers via `ctx.createUploadBuffer`, `ctx.submitSync`, and destroys GPU resources in `destroy`.
- `RtMaterialRegistry` runs parallel sprite scans via `sprites.parallelStream()`, allocates/flushes/destroys a mapped Vulkan material storage buffer, mutates mapped memory on `withStochasticAlpha`/`resolveEntitySprite`, and logs warnings/epoch summaries.
- `RtMaterialOverrides.load` reads JSON resources under resource-pack directory `materials/*.json` and logs warnings/summary.
- `RtEmissionSemantics.analyze` reads registries and `ModelManager`, logs summary and per-state failure debug messages.
- `RtMaterialDiagnostics.reportAtlas` logs formatted atlas statistics.

## Verification

- Run: `./gradlew test`
