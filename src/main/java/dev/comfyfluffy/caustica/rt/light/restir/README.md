# ReSTIR Reservoir Storage

## Overview

GPU ping-pong storage for ReSTIR DI primary-hit emitter reservoirs and ReSTIR GI first-diffuse-bounce reservoirs. `RtReservoirBuffer` stores one 64-byte `RestirReservoir` per render pixel at trace resolution; `RtGiReservoirBuffer` stores one 64-byte `RestirGiReservoir` per GI texel at half render resolution by default or full render resolution when forced or when quality is High. Both are owned by `RtComposite`, resized with render resolution and feature/quality state, and destroyed during RT teardown.

## Interface

- `RtReservoirBuffer`:
  - Constants: `RECORD_BYTES = 64`, `SLOT_COUNT = 2`, `QUALITY_LOW/MEDIUM/HIGH`, `CONFIG_ENABLED`, `CONFIG_QUALITY_SHIFT`, `CONFIG_RESET`, `CONFIG_TILE_POOL`, `CONFIG_DISOCLUSION_BOOST`, `CONFIG_VISIBILITY_REUSE`, `DISOCLUSION_MIN_CANDIDATES`.
  - `Frame`: `previousAddress`, `currentAddress`, `resetHistory`.
  - Static helpers: `bufferBytes(width, height)`, `spatialRadius(quality)`, `spatialSamples(quality)`, `reuseStrength(quality)`, `maxSampleCount(quality)`, `disocclusionCandidateCount(candidates, poolSize)`, `packConfig(enabled, quality, resetHistory, tilePool[, disocclusionBoost[, visibilityReuse]])`.
  - Lifecycle: `ensure(ctx, width, height, enabled)` creates or retires the two storage slots, `beginFrame(graphicsUse)` alternates the previous/current slots and marks both slots' graphics-use tokens, `resetHistory()` invalidates temporal history without reallocating, `destroy()` frees both slots after the device is idle.
- `RtGiReservoirBuffer`:
  - Constants: `RECORD_BYTES = 64`, `SLOT_COUNT = 2`, `QUALITY_LOW/MEDIUM/HIGH`, `MAX_CANDIDATES = 4`, `CONFIG_ENABLED`, `CONFIG_QUALITY_SHIFT`, `CONFIG_RESET`, `CONFIG_FULL_RES`, `CONFIG_DISOCLUSION_BOOST`, `CONFIG_VISIBILITY_REUSE`.
  - `Frame`: `previousAddress`, `currentAddress`, `resetHistory`.
  - Static helpers: `fullResolution(quality, forceFullRes)`, `resolutionWidth(renderWidth, quality, forceFullRes)`, `resolutionHeight(renderHeight, quality, forceFullRes)`, `bufferBytes(width, height)`, `candidateCount(quality)`, `spatialRadius(quality)`, `spatialSamples(quality)`, `reuseStrength(quality)`, `maxSampleCount(quality)`, `disocclusionCandidateCount(candidates)`, `qualityModeChanged(previousQuality, previousForceFullRes, quality, forceFullRes)`, `packConfig(enabled, quality, resetHistory, forceFullRes, disocclusionBoost, visibilityReuse)`.
  - Lifecycle: `ensure(ctx, renderWidth, renderHeight, enabled, quality, forceFullRes)` derives the GI resolution (half unless forced full or quality High) and creates or retires the two slots; a quality or full-resolution override change at the same resolution invalidates temporal history without reallocating. `beginFrame(graphicsUse)` publishes the ping-pong addresses, `resetHistory()` invalidates temporal history, `destroy()` frees both slots after the device is idle.

## Invariants

- `RtReservoirBuffer` record layout and bytes match `RestirReservoir` in `shaders/pipelines/world/lighting.slang`.
- `RtReservoirBuffer.packConfig` bit layout matches `WorldPushConstants.restirConfig` and `lighting.slang`'s `RESTIR_CONFIG_*` constants.
- DI quality tiers match `restirSettings()` in `lighting.slang`: Low = 4 spatial taps at radius 1 (`reuseStrength 0.5`, `maxM 10`), Medium = 8 taps at radius 1 (`0.75`, `16`), High = 8 taps at radius 2 (`1.0`, `20`).
- `RtGiReservoirBuffer` record layout and bytes match `RestirGiReservoir` in `shaders/pipelines/world/restir_gi.slang`.
- `RtGiReservoirBuffer.packConfig` bit layout matches `WorldPushConstants.restirGiConfig` and `restir_gi.slang`'s `RESTIR_GI_CONFIG_*` constants.
- GI quality tiers match `restirGiSettings()` in `restir_gi.slang`: Low = half-res, 1 candidate, 4 spatial taps at radius 1 (`reuseStrength 0.5`, `maxM 8`), Medium = half-res, 2 candidates, 8 taps at radius 1 (`0.75`, `16`), High = full-res, 2 candidates, 8 taps at radius 2 (`1.0`, `20`). `full-res` forces full resolution on Low/Medium; disocclusion boost doubles candidates with a floor of 2 and cap of 4.
- Each slot's `TrackedGraphicsUse` records the latest frame referencing it; replacement slots are retired with `retireAfterGraphics` so earlier frames never observe freed storage.

## Side Effects

- Allocates and retires two device-local storage buffers at render resolution (DI) or half/full render resolution (GI).

## Verification

- Run: `./gradlew test --tests dev.comfyfluffy.caustica.rt.light.restir.RtReservoirBufferTest`
