# Sky LUT Pipeline

## Overview
Three compute passes that bake Hillaire 2020 physically based atmosphere LUTs: static transmittance (256x64), static multiple-scattering (32x32), and per-frame two-body sky-view (192x108 sun slice + 192x108 moon slice). All three read shared atmosphere physics from [sky.slang](../world/sky.slang) and push only `PushAddr.worldPushAddr`.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> transmittanceImage`
  - `[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> multiScatterImage`
  - `[[vk::binding(2, 0)]] [format("rgba16f")] public RWTexture2D<float4> skyViewImage`
  - `[[vk::binding(3, 0)]] public Sampler2D transmittanceLut`
  - `[[vk::binding(4, 0)]] public Sampler2D multiScatterLut`
- `transmittance.comp.slang`: `[[vk::push_constant]] PushAddr pcAddr`; `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 tid : SV_DispatchThreadID)`; bounds `TRANSMITTANCE_LUT_W` x `TRANSMITTANCE_LUT_H` (256x64); maps `uv = tid / (size - 1)`, calls `transmittanceLutParams`, marches `TRANSMITTANCE_STEPS` (40) samples of `sampleMedium` up to `ATMOS_TOP_KM` via `raySphereFarthest` without ground test, writes `exp(-opticalDepth)` to `transmittanceImage[tid.xy]`.
- `multiscatter.comp.slang`: `[[vk::push_constant]] PushAddr pcAddr`; `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 tid : SV_DispatchThreadID)`; `SQRT_DIRS = 8` (`MULTISCATTER_DIRS = 64`); bounds `MULTISCATTER_LUT_W` x `MULTISCATTER_LUT_H` (32x32); reads `groundAlbedo = push.skyLook3.x`; maps `uv = tid / (size - 1)`, calls `multiScatterLutParams`, averages `integrateScatteredLuminance` over 64 fixed uniform sphere directions (`MULTISCATTER_STEPS = 20`, `applyPhase = false`, `useMultiScatter = false`, `clipGround = true`), computes geometric series `1.0 / max(1.0 - scatteredFraction, 1e-4)`, writes `secondOrder * series` to `multiScatterImage[tid.xy]`.
- `view.comp.slang`: `[[vk::push_constant]] PushAddr pcAddr`; `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 tid : SV_DispatchThreadID)`; bounds `SKY_VIEW_LUT_W` x `SKY_VIEW_LUT_TOTAL_H` (192x216); loads `WorldPush` from `pcAddr.worldPushAddr` and `skyState(push)`; splits `body = tid.y / SKY_VIEW_LUT_H` (`SKY_VIEW_BODY_SUN = 0`, `SKY_VIEW_BODY_MOON = 1`); half-texel `uv`; calls `skyViewLutParams` and `skyViewLocalDirections`; integrates `SKY_VIEW_STEPS` (32) with `applyPhase = true`, `useMultiScatter = true`, `clipGround = true`; below the geometric horizon, blends log2 luminance toward the ground-tangent no-ground-clip march (`clipGround = false`) over `sky.horizonSoften` radians; writes `max(luminance, 0)` to `skyViewImage[tid.xy]`.
- Shared contracts: [world_common.slang](../world/world_common.slang) (`PushAddr`), [sky.slang](../world/sky.slang).

## Invariants
- LUT dimensions in `sky.slang` (`TRANSMITTANCE_LUT_W/H = 256/64`, `MULTISCATTER_LUT_W/H = 32/32`, `SKY_VIEW_LUT_W/H = 192/108`, `SKY_VIEW_LUT_TOTAL_H = 216`) must match `RtSkyLut.java` exactly.
- `transmittance.comp.slang` and `multiscatter.comp.slang` map texels over the closed `[0, 1]` range using `tid / (size - 1)`; `view.comp.slang` uses half-texel mapping `(tid + 0.5) / size` matching `skyViewLutParams` inversion.
- `transmittance.comp.slang` intentionally omits a ground intersection test so below-horizon rays accumulate full sea-level chord optical depth (transmittance near zero).
- `multiscatter.comp.slang` uses fixed deterministic directions (no stochastic noise frozen into the LUT), disables `useMultiScatter` during the bake to avoid circular sampling, and clamps `1.0 - scatteredFraction` to at least `1.0e-4`.
- `view.comp.slang` reads all celestial/look state from the single frame `WorldPush` at `pcAddr.worldPushAddr`; sun rows `[0, 108)` and moon rows `[108, 216)` are integrated independently with their own direction and illuminance.
- All three passes use 8x8x1 workgroups and `PushAddr` from `shaders/pipelines/world/world_common.slang`.

## Side Effects
- Writes `transmittanceImage` (transmittance pass), `multiScatterImage` (multiscatter pass), or `skyViewImage` (view pass); reads `transmittanceLut`, `multiScatterLut`, and `WorldPush` device memory via `pcAddr.worldPushAddr`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
