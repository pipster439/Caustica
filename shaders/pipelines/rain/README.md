# Rain Composite Pipeline

## Overview
Post-DLSS-RR display-resolution rain composite compute pass. Composites procedural falling rain streaks and surface splash rings over the denoised scene image, using render-resolution reversed-Z depth and normal guides for occlusion and splash placement, a host-published 256x256 column heightmap for roof/surface openness, static light-grid alias sampling, dynamic point lights, and optional sky-view LUT ambient.

## Interface
- `bindings.slang`:
  - Push constants: `[[vk::push_constant]] public RainPush pc` (from [rain_common.slang](../../common/rain_common.slang)): device addresses `worldPushAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`, `heightmapAddr`, plus `renderWidth`, `renderHeight`, `displayWidth`, `displayHeight`, `flags`, `frameIndex`.
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> rainOutput`
  - `[[vk::binding(1, 0)]] public Sampler2D sceneImage`
  - `[[vk::binding(2, 0)]] public Sampler2D depthImage`
  - `[[vk::binding(3, 0)]] public Sampler2D normalImage`
  - `[[vk::binding(4, 0)]] public Sampler2D skyViewLut`
- `main.comp.slang`:
  - Constants: `RAIN_FLAG_SKY_LUT = 1u << 31u`, `DYNAMIC_LIGHT_ACTIVE = 1u`, `RAIN_HALF_MAX = 65504.0`, `RAIN_HEIGHTMAP_SIZE = 256`, `RAIN_HEIGHTMAP_HALF = 128`, `RAIN_HEIGHTMAP_SNAP = 16`, `RAIN_HEIGHTMAP_EMPTY = 0x7FFFFFFF`, `RAIN_STREAK_INTERIOR_SAMPLES = 7`, `RAIN_STATIC_LIGHT_SAMPLES = 4`, `RAIN_LIGHT_MIN_DISTANCE_SQ = 0.0625`, `RAIN_LIGHT_RESPONSE = 0.0127`, `RAIN_AMBIENT_RESPONSE = 0.22`, `RAIN_STREAK_RESPONSE = 0.90`, `RAIN_SPLASH_RESPONSE = 0.20`, `RAIN_STREAK_MIN_PIXELS = 16.0`.
  - Helpers: `rainHash22Component`, `rainUnpackUnsignedFloat3`, `rainLightHalfU`, `rainLightHalfV`, `rainLightRadiance`, `rainLightArea`, `rainLightSectionCoord`, `rainRandom`, `rainStaticLightAt`, `rainDynamicLightAt`, `rainSkyAmbient`, `rainLightAt`, `rainProject`, `rainCapsuleDistance`, `rainCapsuleCoverage`, `rainHeightmapTop`, `rainColumnOpen`, `rainStreakColumnOpen`, `rainSurfaceOpen`, `rainSplashAt`.
  - Entry point: `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 dispatchId : SV_DispatchThreadID)`.
- Shared contracts: [rain_common.slang](../../common/rain_common.slang), [rain.slang](../world/rain.slang), [world_common.slang](../world/world_common.slang), [sky.slang](../world/sky.slang).

## Invariants
- Runs at display resolution (`rainOutput`); `sceneImage` is sampled at display UV while `depthImage` and `normalImage` are nearest-sampled at render resolution (`pc.renderWidth` x `pc.renderHeight`) with `floor(uv * renderSize)` to avoid blending across display-pixel edges.
- Output starts as `max(scene.rgb, 0.0)`; early-outs when `pc.worldPushAddr == 0`, `pc.renderWidth == 0`, `pc.renderHeight == 0`, `!rainStreakActive(weather)`, or `saturate(intensity * density) <= 0`.
- `pc.flags` bit 31 (`RAIN_FLAG_SKY_LUT`) selects `skyViewLut` ambient via `skyViewRadiance`; otherwise `rainSkyAmbient` uses an analytic sun/moon/airglow fallback. Ambient is storm-scaled by `push.weatherStorm.y` and converted from BT.709 to ACEScg once via `bt709ToAcesCg`.
- Static light-grid records are in hierarchy rebase space: `rainStaticLightAt` adds `push.lightRebase.xyz` to `light.pos`; `rainDynamicLightAt` reads `DynamicLight.pos` directly in terrain rebase space and does not add `lightRebase`.
- `pc.heightmapAddr` points to a 256x256 `int` column-top grid centered on `floor(push.camOffset.xz / 16) * 16`; streaks check head, tail, and 7 interior samples (`rainStreakColumnOpen`); splashes require upward normals (`> RAIN_PUDDLE_NORMAL_Y = 0.85`) and `rainSurfaceOpen` (`y + occlusion.y >= topY - 0.9`).
- Splash rings and streak bands are rejected behind scene geometry (`bandRayDistance > sceneDistance - 0.20`); final rain radiance is scaled by `max(push.preExposure, 0.0)` and added to the scene, clamped to `RAIN_HALF_MAX = 65504.0`.

## Side Effects
- Writes `rainOutput[pixel]` (`rgba16f`, alpha `1.0`). Reads `sceneImage`, `depthImage`, `normalImage`, optional `skyViewLut`, and device buffers addressed by `RainPush` (`worldPushAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`, `heightmapAddr`).

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
