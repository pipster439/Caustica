# Bloom Pipeline

## Overview
Scene-referred bloom pyramid compute pass (Jimenez 2014 downsample/upsample chain). Each dispatch performs one pyramid step selected by `BloomPush.mode`: exposure-scaled prefilter with Karis-weighted 13-tap downsample, plain 13-tap downsample, or in-place accumulating 3x3 tent upsample.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> dstImage`
  - `[[vk::binding(1, 0)]] public Sampler2D srcImage`
  - `[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage`
- `main.comp.slang`:
  - Push constants: `[[vk::push_constant]] BloomPush pc` (`mode`, `threshold`, `softKnee`, `radius` from [display_common.slang](../../common/display_common.slang)).
  - Modes: `MODE_PREFILTER = 0`, `MODE_DOWNSAMPLE = 1`, `MODE_UPSAMPLE = 2`.
  - Constants: `ACESCG_LUMA`, `HALF_MAX = 65504.0`, `BLOOM_ROLLOFF_START = 25.0`, `BLOOM_CONTRIBUTION_CEILING = 50.0`.
  - Functions: `tap`, `rollOffBloomContribution`, `prefilter`, `karisWeight`, `downsample`, `upsample`.
  - Entry point: `[shader("compute")] [numthreads(8, 8, 1)] void main(uint3 dispatchId : SV_DispatchThreadID)`.
- Shared push-constant definition (`BloomPush`): [display_common.slang](../../common/display_common.slang).

## Invariants
- Each dispatch writes one pyramid level at `dstImage` dimensions; pixels outside `dstImage` bounds return immediately.
- `MODE_PREFILTER` multiplies the Karis-weighted 13-tap downsample by `max(exposureImage[int2(0, 0)], 0.0)` before applying `prefilter`, so thresholding happens in exposed scene-linear ACEScg luminance.
- `prefilter` clamps color to `[0, HALF_MAX]`, uses soft-knee width `max(pc.softKnee, 1.0e-6)`, rolls excess contribution asymptotically toward `BLOOM_CONTRIBUTION_CEILING`, and preserves hue by scaling the original color by `contribution / max(luminance, 1.0e-6)`.
- `MODE_UPSAMPLE` reads and accumulates into `dstImage[pixel]` in place: `dstImage[pixel].rgb + upsample(...)` with `max(pc.radius, 0.0)` source-texel radius.
- `MODE_DOWNSAMPLE` performs the 13-tap downsample without Karis weighting.

## Side Effects
- Writes `dstImage[pixel]` (`rgba16f`); `MODE_UPSAMPLE` reads and mutates `dstImage` in place. Reads `srcImage` via `SampleLevel(..., 0.0)` and `exposureImage[0, 0]`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
