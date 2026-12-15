# ReSTIR Reservoir Storage

## Overview

GPU ping-pong storage for primary-hit ReSTIR DI emitter reservoirs, one 64-byte `RestirReservoir` record per render pixel at trace resolution. `RtReservoirBuffer` is owned by `RtComposite`, resized with render resolution and the ReSTIR feature toggle, and destroyed during RT teardown.

## Interface

- `RtReservoirBuffer`:
  - Constants: `RECORD_BYTES = 64`, `SLOT_COUNT = 2`, `QUALITY_LOW/MEDIUM/HIGH`, `CONFIG_ENABLED`, `CONFIG_QUALITY_SHIFT`, `CONFIG_RESET`, `CONFIG_TILE_POOL`, `CONFIG_DISOCLUSION_BOOST`, `CONFIG_VISIBILITY_REUSE`, `DISOCLUSION_MIN_CANDIDATES`.
  - `Frame`: `previousAddress`, `currentAddress`, `resetHistory`.
  - Static helpers: `bufferBytes(width, height)`, `spatialRadius(quality)`, `spatialSamples(quality)`, `reuseStrength(quality)`, `maxSampleCount(quality)`, `disocclusionCandidateCount(candidates, poolSize)`, `packConfig(enabled, quality, resetHistory, tilePool[, disocclusionBoost[, visibilityReuse]])`.
  - Lifecycle: `ensure(ctx, width, height, enabled)` creates or retires the two storage slots, `beginFrame(graphicsUse)` alternates the previous/current slots and marks both slots' graphics-use tokens, `resetHistory()` invalidates temporal history without reallocating, `destroy()` frees both slots after the device is idle.

## Invariants

- Record layout and bytes match `RestirReservoir` in `shaders/pipelines/world/lighting.slang`.
- `packConfig` bit layout matches `WorldPushConstants.restirConfig` and `lighting.slang`'s `RESTIR_CONFIG_*` constants.
- Quality tiers match `restirSettings()` in `lighting.slang`: Low = 4 spatial taps at radius 1 (`reuseStrength 0.5`, `maxM 10`), Medium = 8 taps at radius 1 (`0.75`, `16`), High = 8 taps at radius 2 (`1.0`, `20`).
- Each slot's `TrackedGraphicsUse` records the latest frame referencing it; replacement slots are retired with `retireAfterGraphics` so earlier frames never observe freed storage.

## Side Effects

- Allocates and retires two device-local storage buffers at render resolution.

## Verification

- Run: `./gradlew test --tests dev.comfyfluffy.caustica.rt.light.restir.RtReservoirBufferTest`
