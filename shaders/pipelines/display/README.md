# Display Pipeline

## Overview
Display-transform compute pass that maps display-resolution scene-linear ACEScg `rtImage` through exposure, additive bloom, optional scene-referred ACES look LUT (LMT), and baked ACES 2.0 output-transform LUTs into sRGB SDR (`outputImage`) and optionally PQ/BT.2020 HDR (`hdrImage`).

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba8")] public RWTexture2D<float4> outputImage`
  - `[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> rtImage`
  - `[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> exposureImage`
  - `[[vk::binding(3, 0)]] [format("rgba16f")] public RWTexture2D<float4> hdrImage`
  - `[[vk::binding(4, 0)]] public Sampler3D toneLut`
  - `[[vk::binding(5, 0)]] public Sampler3D hdrToneLut`
  - `[[vk::binding(6, 0)]] public Sampler3D lookLut`
  - `[[vk::binding(7, 0)]] public Sampler2D bloomImage`
- `main.comp.slang`:
  - Push constants: `[[vk::push_constant]] DisplayPush pc` (`hdrEnabled`, `lutSize`, `gamma`, `hdrPeakNits`, `lookEnabled`, `lookLutSize`, `bloomStrength` from [display_common.slang](../../common/display_common.slang)).
  - Shaper constants: `LUT_SHAPER_LO_STOPS = -12.0`, `LUT_SHAPER_HI_STOPS = 12.0`.
  - Functions: `shaperEncode`, `lutTexCoord`, `shaperDecode`, `applyLook`, `sampleBloom`, `luminanceGamma`, `srgbDecodeChannel`, `srgbEncodeChannel`, `srgbDecode`, `srgbEncode`, `displayGammaSdr`, `pqDecode`, `pqEncode`, `displayGammaHdr`, `tonemap`, `tonemapHdr`.
  - Entry point: `[shader("compute")] [numthreads(16, 16, 1)] void main(uint3 dispatchId : SV_DispatchThreadID)`.
- Shared push-constant definition (`DisplayPush`): [display_common.slang](../../common/display_common.slang).

## Invariants
- `LUT_SHAPER_LO_STOPS = -12.0` and `LUT_SHAPER_HI_STOPS = 12.0` must match `SHAPER_LO_STOPS`/`SHAPER_HI_STOPS` in `tools/bake_display_lut.py`.
- `toneLut` and `hdrToneLut` share `pc.lutSize`; `lookLut` uses `pc.lookLutSize` independently. All LUT samples use `SampleLevel(..., 0.0)` with edge-aligned texel-centre remapping `uvw * ((size - 1.0) / size) + 0.5 / size` via `lutTexCoord`.
- Exposure is read from `exposureImage[0, 0]` and clamped `>= 0`; bloom from `bloomImage` is scaled by `max(pc.bloomStrength, 0.0)` and added before `applyLook`.
- `applyLook` is identity when `pc.lookEnabled == 0`; otherwise encodes/decode through the `-12..12` EV log2 shaper around `lookLut`.
- `pc.gamma` is clamped to `[0.1, 5.0]` in `luminanceGamma` and scales RGB uniformly by luminance power with a gamut-limiting cap (`1 / max(maxChannel, 1.0e-8)`); skipped when `abs(pc.gamma - 1.0) < 1.0e-6`.
- `outputImage` always receives SDR output; `hdrImage` is written only when `pc.hdrEnabled != 0`, using `max(pc.hdrPeakNits, 1.0)` for HDR gamma scaling.
- 16x16x1 workgroup; pixels outside `outputImage` dimensions return early.

## Side Effects
- Writes `outputImage[pix]` (`rgba8`, alpha `1.0`) and, when `pc.hdrEnabled != 0`, writes `hdrImage[pix]` (`rgba16f`, alpha `1.0`). Reads `rtImage`, `exposureImage[0, 0]`, `bloomImage`, `toneLut`, `hdrToneLut`, and `lookLut`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
