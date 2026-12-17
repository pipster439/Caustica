# Camera-Segment Participating Media Compute Pass

## Overview
Render-resolution compute pass evaluating camera-segment participating media (height fog, cave dust, mist, local light cones, shadow-traced light shafts, and volumetric cloud decks) outside the ray-tracing pipeline. When half-resolution fog is active, each render pixel bilaterally upsamples `fogHalfRes` with depth- and sky-aware weights plus an 8-tap radius-2 ring probe, falling back to an inline full-resolution fast march only on silhouette discontinuities; when half-resolution fog is disabled, the full-resolution fog/shaft/cloud march runs directly using inline `RayQuery` shadows. Output is stored in `cameraMedia` for `world/indirect.rgen.slang` to read once per pixel.

## Interface
- **Bindings** (`bindings.slang`):
  - `[[vk::push_constant]] public WorldPushConstants pc` (supplies `worldPushAddr`, `pathQueueAddr`, `tableAddr`, `materialTableAddr`, `terrainLodAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`).
  - Set 0 bindings 0..10: `topLevelAS`, `cameraMedia` (`rgba16f` storage image, output), `fogHalfRes` (`rgba16f`), `fogHalfResDepth` (`r32f`), `fogHalfResNormal` (`rgba16f`), `gDepth` (`r32f`), `gNormal` (`rgba16f`), `blockAlbedoAtlas` (`Sampler2D`), `skyViewLut` (`Sampler2D`), `transmittanceLut` (`Sampler2D`), `cloudTransmittanceMap` (`Sampler2D`).
- **Entry point & helpers** (`main.comp.slang`):
  - Constants: `MEDIA_CULL_SECONDARY = 0x05u`, `MEDIA_CULL_SECONDARY_NO_SELF = 0x01u`, `MEDIA_ALPHA_CUTOFF = 0.5`, `MEDIA_TRANSLUCENT_NEUTRAL_EXTINCTION = 0.15`.
  - Structs & functions: `MediaShadowVisibility`, `mediaShadowVisibility`, `MediaRayQueryShadowTracer` (`IWeatherShadowTracer`), `sampleHalfResFogMedia`, `mediaMarchFog`, `mediaGodRayShafts`, `fullResFogFallback`, and `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 tid : SV_DispatchThreadID)`.
  - Module-scope per-frame state: `mediaPathSky`, `mediaPathCelestialLight`.

## Invariants
- Out-of-bounds threads (`pix.x >= renderW || pix.y >= renderH`) return without writing. Submerged cameras (`(worldPush.flags & 1u) != 0u`) or disabled weather (`!weatherCloudsEnabled && !weatherAnyFogEnabled`) write identity `float4(0.0, 0.0, 0.0, 1.0)`.
- Dielectric prefix segments (`(packed.pathFlags & 15u) == 1u` in `pc.pathQueueAddr`) measure `tScene` from `packed.ro` along `camDir`; non-prefix pixels reconstruct `tScene` from `gDepth[pix]` via `invViewProj` (defaulting to `10000.0`).
- **Short-air-prefix bypass**: `tScene <= 0.0` or `(hasPrefix && tScene < 0.5 && (!weatherLowCloudsEnabled || camOrigin.y < weatherLowCloudBaseY - 8.0))` skips media integration and writes identity `float4(0.0, 0.0, 0.0, 1.0)`, avoiding full-resolution fallback spikes when the camera straddles a waterline.
- `sampleHalfResFogMedia` separates sky vs. geometry using `dot(N, N) <= 1.0e-8` (rejecting mismatched sky/geometry taps), uses a 3×3 tent kernel when `weatherFogHalfResQuality >= 2` else 2×2 bilinear with depth tolerance `sigma = max(0.08 * max(min(tFull, tSample), 1.0), 1.0)`, probes an 8-tap radius-2 ring when `closestDiff > max(0.25 * max(min(tFull, closestT), 1.0), 4.0)`, and falls back to `fullResFogFallback` (`silhouetteFast = true` forcing quality 0 and `weatherCompositeSegmentCloudOnlyFastAt`) only when no compatible tap exists.
- Full-resolution fallback forwards integer pixel coordinates `pix` as `jitterPixel` into `weatherMarchFogWithQualityAt`, `weatherGodRayShaftsImplAt`, and `weatherCompositeSegmentCloudOnly*At` for pixel-space blue-noise jitter; when clouds are active, front fog stops at `weatherNearestCloudEntryDistance` and analytic back-fog (`weatherAnalyticFogSegment`) composites behind clouds.
- `mediaShadowVisibility` mirrors the terrain any-hit shadow contract using `MEDIA_CULL_SECONDARY_NO_SELF` (`0x01u`) when `excludeSelf` is true (e.g., held dynamic light cones) and `MEDIA_CULL_SECONDARY` (`0x05u`) otherwise; `ENTITY_BIT | PARTICLE_BIT` hits act as opaque blockers, water records minimum `waterHitT`, translucent terrain applies Beer-Lambert + `MEDIA_TRANSLUCENT_NEUTRAL_EXTINCTION`, and cutout terrain alpha-tests `blockAlbedoAtlas` at `MEDIA_ALPHA_CUTOFF = 0.5`.
- Output encodes pre-exposed ACEScg radiance clamped to `[0.0, HALF_MAX]` in RGB (`preExposure = max(worldPush.preExposure, 1.0e-6)`) and `saturate(merged.transmittance)` in A.

## Side Effects
- Writes `cameraMedia[pix]` (`rgba16f`) for every in-bounds dispatch thread.
- Populates imported globals `worldPush` and `weatherLocalLightBuffers` from `pc`, plus module-scope `mediaPathSky` and `mediaPathCelestialLight` on full-resolution fallback.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew validateShaders`
