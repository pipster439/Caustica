# Exposure Resolve Pipeline

## Overview
Single-invocation auto-exposure controller compute pass. Resolves the 3-population histogram into a percentile-trimmed log2 luminance average, applies the piecewise scene-compensation curve, clamps to absolute EV bounds, smooths in EV space with separate darken/brighten time constants, and writes persistent GPU `ExposureState` plus the residual multiplier consumed by the display pass.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] public StructuredBuffer<uint, Std430DataLayout> histBins`
  - `[[vk::binding(1, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage`
  - `[[vk::binding(2, 0)]] public RWStructuredBuffer<ExposureState, Std430DataLayout> stateBuf`
- `main.comp.slang`:
  - Push constants: `[[vk::push_constant]] ExposureResolvePush pc` (`key`, `minEv`, `maxEv`, `adaptDarken`, `adaptBrighten`, `frameTimeSeconds`, `evBias`, `lowPercentile`, `highPercentile`, `skyWeightCap`, `curveScene0..3`, `curveCompensation0..3`, `emissiveWeightCap`, `evOffset`, `preExposure`, `resetSeq`, `sceneEvBias`, `sceneFlags` from [display_common.slang](../../common/display_common.slang)).
  - Constants: `LOG_MIN = -12.0`, `LOG_MAX = 12.0`, `LOG_STEP = (LOG_MAX - LOG_MIN) / 256.0`.
  - Functions: `binCenter`, `curveSegment`, `curveCompensation`, `curveEffectiveSlope`.
  - Entry point: `[shader("compute")] [numthreads(1, 1, 1)] void main()`.
- Shared definitions (`ExposureResolvePush`, `ExposureState`): [display_common.slang](../../common/display_common.slang).

## Invariants
- `histBins` must hold 768 bins (surface `0..255`, sky `256..511`, emissive `512..767`) with `LOG_MIN = -12.0`, `LOG_MAX = 12.0` matching `exposure_hist/main.comp.slang`.
- Population capping: when `surfacePopulation > 0`, solves exact final-share caps for `skyWeightCap` and `emissiveWeightCap` (both active, one active, or none); when no surface population exists, `skyScale = emissiveScale = 1.0`.
- Percentile bounds are ordered via `min`/`max` and clamped to `[0, 1]`; `evScene = avgLogLum + pc.evOffset`; piecewise linear compensation uses the 4-point curve `(curveScene0..3, curveCompensation0..3)`.
- `preExposure` falls back to `1.0` when non-finite or non-positive; `residualTarget = pc.key * exp2(pc.evBias + pc.sceneEvBias - avgLogLum + compensation)`; absolute target is `clamp(residualTarget * preExposure, exp2(pc.minEv), exp2(pc.maxEv))`.
- Reset occurs when `!initialized` or `stateBuf[0].resetSeq != pc.resetSeq`, snapping directly to `targetEv` and updating `resetSeq`.
- Smoothing is performed in EV space: `deltaEv = targetEv - prevEv`, `rate = deltaEv > 0.0 ? pc.adaptDarken : pc.adaptBrighten`, `alpha = 1 - exp(-pc.frameTimeSeconds / max(rate, 1.0e-4))`. `stateBuf[0].previous` stores absolute exposure.
- `exposureImage[int2(0, 0)]` stores the residual `exposure / preExposure` consumed by `display`.

## Side Effects
- Mutates `stateBuf[0]` (`previous`, `initialized`, `evScene`, `evTarget`, `evApplied`, `clipLowFrac`, `clipHighFrac`, `resetSeq`, `meteringSkyScale`, `meteringSkyFrac`, `curveCompensation`, `effectiveSlope`, `meteringEmissiveScale`, `meteringEmissiveFrac`) and writes `exposureImage[0, 0]`. Reads `histBins`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
