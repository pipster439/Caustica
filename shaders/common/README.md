# Common Shader Contracts

## Overview
Shared Slang struct definitions imported across pipeline packages. These files contain no executable entry points; they define push-constant blocks and GPU state layouts whose field order and byte offsets are reflected at build time into Java writers and serializers.

## Interface
- `display_common.slang`:
  - `ExposureHistPush`: `stride` (`uint`), `centerWeightSigma` (`float`), `centerWeightFloor` (`float`); imported by [exposure_hist](../pipelines/exposure_hist/README.md).
  - `ExposureResolvePush`: `key`, `minEv`, `maxEv`, `adaptDarken`, `adaptBrighten`, `frameTimeSeconds`, `evBias`, `lowPercentile`, `highPercentile`, `skyWeightCap`, `curveScene0..3`, `curveCompensation0..3`, `emissiveWeightCap`, `evOffset`, `preExposure`, `resetSeq` (`uint`), `sceneEvBias`, `sceneFlags` (`uint`); imported by [exposure_resolve](../pipelines/exposure_resolve/README.md).
  - `ExposureState`: `previous`, `initialized` (`uint`), `evScene`, `evTarget`, `evApplied`, `clipLowFrac`, `clipHighFrac`, `resetSeq` (`uint`), `meteringSkyScale`, `meteringSkyFrac`, `curveCompensation`, `effectiveSlope`, `meteringEmissiveScale`, `meteringEmissiveFrac`; imported by `exposure_resolve`, `debug_present`, and [layout_probe.slang](../layout/layout_probe.slang).
  - `DisplayPush`: `hdrEnabled` (`int`), `lutSize`, `gamma`, `hdrPeakNits`, `lookEnabled` (`int`), `lookLutSize`, `bloomStrength`; imported by [display](../pipelines/display/README.md).
  - `BloomPush`: `mode` (`int`), `threshold`, `softKnee`, `radius`; imported by [bloom](../pipelines/bloom/README.md).
  - `DebugPresentPush`: `debugView` (`uint`), `centerWeightSigma`, `centerWeightFloor`; imported by [debug_present](../pipelines/debug_present/README.md).
- `overlay_common.slang`:
  - `OverlayPush`: `curViewProj` (`float4x4`), `camOffset` (`float3`), `color` (`float4`); imported by [block_outline](../pipelines/block_outline/README.md) and [entity_glow](../pipelines/entity_glow/README.md).
  - `NameTagPush`: `curViewProj` (`float4x4`), `camOffset` (`float3`); imported by [name_tag](../pipelines/name_tag/README.md).
- `rain_common.slang`:
  - `RainPush`: `uint64_t` device addresses `worldPushAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`, `heightmapAddr`; `uint` fields `renderWidth`, `renderHeight`, `displayWidth`, `displayHeight`, `flags`, `frameIndex`; imported by [rain](../pipelines/rain/README.md) and probed by [layout_probe.slang](../layout/layout_probe.slang).

## Invariants
- Every push-constant struct in `display_common.slang` is imported into exactly one production shader and has a dedicated probe entry point in [layout_probe.slang](../layout/layout_probe.slang), because SPIR-V permits only one push-constant block per entry point and reflection JSON enumerates parameters module-wide by type name. Struct names must remain distinct.
- `ExposureResolvePush.evOffset` equals `RtSceneUnits.EV100_OFFSET - log2(preExposure)`; `adaptDarken` applies when target EV exceeds previous EV (scene darkened), `adaptBrighten` when target EV is below previous; `sceneFlags` bit 0 marks a submerged camera and bit 1 marks a night scene.
- `ExposureState` is reflected into `ExposureStateData.java` with Std430 layout; `ExposureResolvePush.resetSeq` invalidates GPU exposure history without host writes or fences.
- `BloomPush.radius` is in source texels and resolution-independent; `DisplayPush.bloomStrength` is applied by `RtComposite` to the sum-normalized bloom level 0.
- `RainPush` reaches frame world state via `worldPushAddr` and the current frame's host-published column heights via `heightmapAddr`.

## Side Effects
- Type definitions only; no runtime resource access, memory mutation, or side effects. Build-time reflection is performed via [layout_probe.slang](../layout/layout_probe.slang).

## Verification
- Run: `./gradlew test`
- Reflection generation: `./gradlew generateShaderRecords`, `./gradlew generateRtBindings`
