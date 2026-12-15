# Half-Resolution Fog & God-Ray Compute Pass

## Overview
Compute pass that evaluates the camera-segment volumetric fog, cave dust, roof shelter, lightning, and shadow-traced god rays at half render resolution. The indirect raygen samples the resulting media, linear-distance, and representative-normal images per render pixel with depth- and normal-aware bilateral upsampling, replacing the full-resolution per-pixel camera-segment fog and shadow-shaft march while leaving secondary bounces and underwater segments on the existing path.

## Interface
- **Bindings** (`bindings.slang`):
  - `[[vk::push_constant]] public WorldPushConstants pc` (same layout as the world ray-tracing pipeline; `worldPushAddr` supplies `WorldPush`, and `tableAddr`/`materialTableAddr`/`terrainLodAddr` supply the terrain shadow any-hit tables).
  - Set 0 bindings 0..9: `topLevelAS` (acceleration structure), `fogHalfRes` (`rgba16f` storage image), `fogHalfResDepth` (`r32f` storage image), `gDepth` (`r32f` storage image), `blockAlbedoAtlas` (`Sampler2D`), `skyViewLut` (`Sampler2D`), `transmittanceLut` (`Sampler2D`), `cloudTransmittanceMap` (`Sampler2D`, per-frame top-down cloud transmittance map), `fogHalfResNormal` (`rgba16f` storage image), `gNormal` (`rgba16f` storage image).
- **Entry point** (`main.comp.slang`): `[shader("compute")] [numthreads(8, 8, 1)] main`; `fogShadowVisibility` traces inline `RayQuery<RAY_FLAG_NONE>` shadow rays with `CULL_SECONDARY = 0x05u`; `FogRayQueryShadowTracer` implements `godrays.IWeatherShadowTracer`; `representativeSceneDistanceAndNormal` picks the nearest valid reversed-Z depth in the 2x2 full-resolution block under each half-resolution texel, reconstructs its linear distance once, and reads the matching full-resolution normal (zero for sky). The fog march and shaft loop are kept in `[noinline]` helpers reading module-level frame state so no `WorldPush` copy crosses the call boundary.
- **Outputs**: `fogHalfRes` stores pre-exposed ACEScg fog+shaft radiance in RGB and fog transmittance in A; `fogHalfResDepth` stores the representative linear scene distance; `fogHalfResNormal` stores the representative surface normal (zero for sky).
- **Dispatch**: recorded by `RtComposite` after the primary trace (which writes `gDepth` and `gNormal`) and before the indirect trace when `fog.half-res.enabled` is true, the camera is not submerged, and effective fog or cave dust is active. The indirect pass skips camera-segment fog and shafts when `WORLD_FLAG_FOG_HALF_RES` (`weatherAdvection.z`) is set and instead merges the upsampled fog media with cloud-only deck media. A compute-to-ray-tracing shader barrier publishes the half-res images to the indirect raygen.

## Invariants
- Sample placement, phase, lightning flash, extinction, shelter, and cave dust math are shared with the full-resolution path through `world/weather.slang` and `world/godrays.slang`; only the shadow-ray transport differs (inline RayQuery vs world SBT `TraceRay`). Fog sun fill and shaft gain query `cloudTransmittanceMap` at the fog segment midpoint when the cloud transmittance map is active, falling back to the broad cloud transmittance otherwise.
- Shadow rays mirror the terrain any-hit contract: water records the nearest crossing and passes through, translucent surfaces accumulate Beer-Lambert tint, cutout terrain alpha-tests `blockAlbedoAtlas` at 0.5, and entity any-hit geometry acts as an opaque blocker.
- The bilateral upsample in `indirect.rgen` weights each tap by bilinear/tent coverage, a relative depth tolerance of `max(0.02 * min(tFull, tSample), 0.25)` blocks, and normal agreement (`smoothstep(0.65, 0.95, dot)`), treating sky (`normal == 0`) as its own surface class. Pixels whose neighborhood has no compatible tap evaluate camera fog and shafts on the full-resolution path instead of accepting a mismatched half-res texel.
- `fog.half-res.quality` (`weatherAdvection.z` packed as `1 + quality`) selects the half-res sample tier and bilateral kernel: Low reduces the fog/god-ray sample tier by one and uses 2x2 taps, Medium keeps configured sample tiers with 2x2 taps, High uses 3x3 tent taps.
- Underwater camera segments remain on the full-resolution path because water in-scatter and wave-refracted shafts are coupled to the per-segment medium stack.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
- Visual A/B: `-Dcaustica.visualTest=fog-half-res` (or `perf-fog-clouds`).
