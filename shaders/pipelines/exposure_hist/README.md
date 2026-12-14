# Exposure Histogram Pipeline

## Overview
Strided log2-luminance histogram compute pass over the post-DLSS-RR trace color. Accumulates weighted counts into three 256-bin populations (ordinary surfaces, sky, emissive surfaces) using workgroup shared memory to minimize global atomic traffic.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> colorImage`
  - `[[vk::binding(1, 0)]] public RWStructuredBuffer<uint, Std430DataLayout> histBins`
  - `[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> depthImage`
  - `[[vk::binding(3, 0)]] [format("rgba16f")] public RWTexture2D<float4> albedoImage`
- `main.comp.slang`:
  - Push constants: `[[vk::push_constant]] ExposureHistPush pc` (`stride`, `centerWeightSigma`, `centerWeightFloor` from [display_common.slang](../../common/display_common.slang)).
  - Constants: `LOG_MIN = -12.0`, `LOG_MAX = 12.0`, `INV_LOG_RANGE = 1.0 / (LOG_MAX - LOG_MIN)`, `ACESCG_LUMA`.
  - Shared memory: `groupshared uint localBins[768]`.
  - Entry point: `[shader("compute")] [numthreads(16, 16, 1)] void main(uint3 dispatchId : SV_DispatchThreadID, uint groupIndex : SV_GroupIndex)`.
- Shared push-constant definition (`ExposureHistPush`): [display_common.slang](../../common/display_common.slang).

## Invariants
- Workgroup size is 16x16x1 (256 threads), matching the 256 bins per population; `localBins[0..255]` is surface, `[256..511]` is sky (`depthImage <= 1.0e-6`), and `[512..767]` is emissive (`!sky && albedoImage.a > 0.5`).
- `histBins` must contain at least 768 `uint` entries and is additive across dispatches (host must clear before accumulating a frame).
- Samples `colorImage` at `int2(dispatchId.xy * pc.stride)`, skipping out-of-bounds pixels and non-finite RGB values.
- Luminance uses ACEScg luma on clamped `rgb >= 0`, mapped via `log2(max(lum, 1.0e-5))` clamped to `[-12, 12]` EV into bins `0..255`.
- Center weight is `lerp(clamp(pc.centerWeightFloor, 0.0, 1.0), 1.0, exp(-0.5 * dot(centered, centered) / sigma^2))` with `sigma = max(pc.centerWeightSigma, 0.01)`, quantized to `uint(round(weight * 256.0))`.
- Guide `depthImage`/`albedoImage` are nearest-sampled at UV against their own dimensions; `LOG_MIN`/`LOG_MAX` must match `exposure_resolve/main.comp.slang`.

## Side Effects
- Performs atomic additions (`InterlockedAdd`) into global `histBins` RWStructuredBuffer for non-empty bins. Reads `colorImage`, `depthImage`, and `albedoImage`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
