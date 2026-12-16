# Rain and Snow Composite Pipeline

## Overview
Post-DLSS-RR display-resolution precipitation composite compute pass. Composites procedural falling rain streaks, surface splash rings, and wind-drifted snow particles over the denoised scene image, using render-resolution reversed-Z depth and normal guides for occlusion and splash placement, a host-published 256x256 column heightmap for roof/surface openness and direct celestial glint shadowing, static light-grid alias sampling, dynamic point lights, optional sky-view LUT ambient, and optional transmittance-LUT celestial light.

## Interface
- `bindings.slang`:
  - Push constants: `[[vk::push_constant]] public RainPush pc` (from [rain_common.slang](../../common/rain_common.slang)): device addresses `worldPushAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`, `heightmapAddr`, plus `renderWidth`, `renderHeight`, `displayWidth`, `displayHeight`, `flags`, `frameIndex`.
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> rainOutput`
  - `[[vk::binding(1, 0)]] public Sampler2D sceneImage`
  - `[[vk::binding(2, 0)]] public Sampler2D depthImage`
  - `[[vk::binding(3, 0)]] public Sampler2D normalImage`
  - `[[vk::binding(4, 0)]] public Sampler2D skyViewLut`
  - `[[vk::binding(5, 0)]] public Sampler2D transmittanceLut`
- `main.comp.slang`:
  - Constants: `RAIN_FLAG_SKY_LUT = 1u << 31u`, `RAIN_FLAG_TRANSMITTANCE_LUT = 1u << 30u`, `RAIN_WORLD_FLAG_CLOUDS = 1u << 8u`, `DYNAMIC_LIGHT_ACTIVE = 1u`, `RAIN_HALF_MAX = 65504.0`, `RAIN_HEIGHTMAP_SIZE = 256`, `RAIN_HEIGHTMAP_HALF = 128`, `RAIN_HEIGHTMAP_SNAP = 16`, `RAIN_HEIGHTMAP_EMPTY = 0x7FFFFFFF`, `RAIN_STREAK_INTERIOR_SAMPLES = 7`, `RAIN_STATIC_LIGHT_SAMPLES_LOW/MEDIUM/HIGH = 2/4/6`, `RAIN_LIGHT_MIN_DISTANCE_SQ = 0.0625`, `RAIN_LIGHT_RESPONSE = 0.0127`, `RAIN_AMBIENT_RESPONSE = 0.22`, `SNOW_LIGHT_RESPONSE = 0.24`, `SNOW_AMBIENT_RESPONSE = 0.72`, `SNOW_CELESTIAL_RESPONSE = 0.035`, `RAIN_CELESTIAL_RESPONSE = 0.012`, `SNOW_PARTICLE_TINT`, `RAIN_STREAK_RESPONSE = 0.90`, `RAIN_SPLASH_RESPONSE = 0.20`, `SNOW_PARTICLE_RESPONSE = 0.86`, `RAIN_STREAK_MIN_PIXELS = 16.0`.
  - Helpers: `rainHash22Component`, `rainUnpackUnsignedFloat3`, `rainLightHalfU`, `rainLightHalfV`, `rainLightRadiance`, `rainLightArea`, `rainLightSectionCoord`, `rainRandom`, `rainStaticLightSamples`, `rainShadowSteps`, `rainStaticLightAt`, `rainDynamicLightAt`, `rainSkyAmbient`, `rainLightAt`, `rainCelestialLight`, `rainCelestialTransmittance`, `rainProject`, `rainCapsuleDistance`, `rainCapsuleCoverage`, `rainHeightmapTop`, `rainColumnOpen`, `rainCelestialVisibility`, `rainStreakColumnOpen`, `rainSurfaceOpen`, `rainSplashAt`.
  - Entry point: `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 dispatchId : SV_DispatchThreadID)`.
- Shared contracts: [rain_common.slang](../../common/rain_common.slang), [rain.slang](../world/rain.slang), [world_common.slang](../world/world_common.slang), [sky.slang](../world/sky.slang).

## Invariants
- Runs at display resolution (`rainOutput`); `sceneImage` is sampled at display UV while `depthImage` and `normalImage` are nearest-sampled at render resolution (`pc.renderWidth` x `pc.renderHeight`) with `floor(uv * renderSize)` to avoid blending across display-pixel edges.
- The jittered render-texel ray (`guideUv + push.jitter / renderSize`) is used only to recover scene view-space depth matching the guide buffer. Particle lattices, depth-band points, and splash world coordinates use the unjittered display-pixel ray (`uv * 2 - 1`) so DLSS upscaling and sub-pixel jitter do not quantize or shake precipitation.
- Output starts as `max(scene.rgb, 0.0)`; early-outs when `pc.worldPushAddr == 0`, `pc.renderWidth == 0`, `pc.renderHeight == 0`, `!rainPrecipitationActive(weather)`, or `coverage <= 0`.
- Rain streaks run when `rainStreakActive(weather)` (realistic rain on, snow flag clear, `rainParams.x > 0`) and draw capsule streaks plus splash rings; snow particles run when `rainSnowActive(weather)` (realistic rain on, snow flag set, `weatherSnowAmount > 0`, `weatherMotion.w > 0`) and draw circular wind-drifted flakes with soft/bokeh falloff and no elongation. `PRECIPITATION_QUALITY` (`skyLook2.y`, 0..2) scales cell density, snow depth-band count, static light samples, and heightmap glint shadow steps.
- `pc.flags` bit 31 (`RAIN_FLAG_SKY_LUT`) selects `skyViewLut` ambient via `skyViewRadiance`; otherwise `rainSkyAmbient` uses an analytic sun/moon/airglow fallback. Ambient is storm-scaled by `push.weatherStorm.y` and converted from BT.709 to ACEScg once via `bt709ToAcesCg`.
- `pc.flags` bit 30 (`RAIN_FLAG_TRANSMITTANCE_LUT`) selects `transmittanceLut` for `dominantCelestialLight` direct sun/moon irradiance; otherwise a horizon-faded fallback picks the brighter body. Direct glint is multiplied by broad storm/cloud transmittance (`weatherStorm.x`, `weatherLight.x`) and a cheap heightmap shadow march (`rainCelestialVisibility`) that rejects rays dipping below `MOTION_BLOCKING` column tops.
- Static light-grid records are in hierarchy rebase space: `rainStaticLightAt` adds `push.lightRebase.xyz` to `light.pos`; `rainDynamicLightAt` reads `DynamicLight.pos` directly in terrain rebase space and does not add `lightRebase`.
- `pc.heightmapAddr` points to a 256x256 `int` column-top grid centered on `floor(push.camOffset.xz / 16) * 16`; streaks check head, tail, and 7 interior samples (`rainStreakColumnOpen`); snow checks `rainColumnOpen` per depth band; splashes require upward normals (`> RAIN_PUDDLE_NORMAL_Y = 0.85`) and `rainSurfaceOpen` (`y + occlusion.y >= topY - 0.9`).
- Splash rings and particle bands are rejected behind scene geometry (`bandRayDistance > sceneDistance - 0.20/0.25`); final precipitation radiance is scaled by `max(push.preExposure, 0.0)` and added to the scene, clamped to `RAIN_HALF_MAX = 65504.0`.

## Side Effects
- Writes `rainOutput[pixel]` (`rgba16f`, alpha `1.0`). Reads `sceneImage`, `depthImage`, `normalImage`, optional `skyViewLut`/`transmittanceLut`, and device buffers addressed by `RainPush` (`worldPushAddr`, `dynamicLightAddr`, `lightBufAddr`, `lightGridCellAddr`, `lightGridSpanAddr`, `lightLocalAliasAddr`, `heightmapAddr`).

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
