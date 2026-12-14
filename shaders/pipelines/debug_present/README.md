# Debug Present Pipeline

## Overview
Post-display debug visualization compute pass that renders `DebugPresentPush.debugView` modes 1..9 into the final `rgba8` output image. Guide buffers are sampled at render resolution and nearest-mapped to display resolution; exposure views reuse the exact metering weight formula from the histogram and resolve passes.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba8")] public RWTexture2D<float4> outputImage`
  - `[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> gNormal`
  - `[[vk::binding(2, 0)]] [format("rgba16f")] public RWTexture2D<float4> gAlbedo`
  - `[[vk::binding(3, 0)]] [format("r32f")] public RWTexture2D<float> gDepth`
  - `[[vk::binding(4, 0)]] [format("rg16f")] public RWTexture2D<float2> gMotion`
  - `[[vk::binding(5, 0)]] [format("rgba16f")] public RWTexture2D<float4> gSpecAlbedo`
  - `[[vk::binding(6, 0)]] [format("rg16f")] public RWTexture2D<float2> gSpecMotion`
  - `[[vk::binding(7, 0)]] [format("rgba16f")] public RWTexture2D<float4> sceneImage`
  - `[[vk::binding(8, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage`
  - `[[vk::binding(9, 0)]] public StructuredBuffer<ExposureState, Std430DataLayout> exposureState`
- `main.comp.slang`:
  - Push constants: `[[vk::push_constant]] DebugPresentPush pc` (`debugView`, `centerWeightSigma`, `centerWeightFloor` from [display_common.slang](../../common/display_common.slang)).
  - Helpers: `linearToSrgbChannel`, `acesCgToSrgb` (using ACES 2.0 `ACESCG_TO_BT709_R/G/B`), `exposureFalseColor`, `meteringWeight`.
  - Entry point: `[shader("compute")] [numthreads(16, 16, 1)] void main(uint3 dispatchId : SV_DispatchThreadID)`.
  - Debug views: `1` normal (`gNormal.xyz * 0.5 + 0.5`), `2` albedo (`acesCgToSrgb(gAlbedo.rgb)`), `3` depth (`gDepth`), `4` roughness (`gNormal.w`), `6` specular albedo (`acesCgToSrgb(gSpecAlbedo.rgb)`), `7` specular motion (`0.5 + gSpecMotion * motionToDisplay * 0.05`), `8` exposure false color (from `sceneImage * exposureImage[0,0]` relative to `0.18` mid-grey), `9` metering weight (`meteringWeight`), default/`5` ordinary motion (`0.5 + gMotion * motionToDisplay * 0.05`).
- Shared push-constant and state definitions (`DebugPresentPush`, `ExposureState`): [display_common.slang](../../common/display_common.slang).

## Invariants
- Dispatched only when `pc.debugView != 0` (values `1..9`); 16x16x1 workgroup; output pixels outside `outputImage` dimensions return early.
- Guide buffers are sampled at their real render resolution via nearest mapping `guidePix = min(int2(uv * guideDims), guideDims - 1)`, and motion vectors scale by `motionToDisplay = outputDims / guideDims`.
- `meteringWeight` matches `exposure_hist`: Gaussian center weighting with `sigma = max(pc.centerWeightSigma, 0.01)` and `centerWeightFloor` clamped to `[0, 1]`, multiplied by `exposureState[0].meteringSkyScale` when `depth <= 1.0e-6`, `exposureState[0].meteringEmissiveScale` when `gAlbedo.a > 0.5`, else `1.0`.
- ACEScg linear colors (views 2 and 6) cross to sRGB via ACES 2.0 matrix; semantic debug views (1, 3, 4, 7, 8, 9, default motion) emit literal display-referred values directly.

## Side Effects
- Writes `outputImage[pix]` (`rgba8`, alpha `1.0`). Reads `gNormal`, `gAlbedo`, `gDepth`, `gMotion`, `gSpecAlbedo`, `gSpecMotion`, `sceneImage`, `exposureImage`, and `exposureState`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
