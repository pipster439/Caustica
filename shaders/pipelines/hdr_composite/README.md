# HDR Composite Pipeline

## Overview
Compute pass that composites an sRGB-authored, premultiplied UI image over the PQ/BT.2020 HDR world image in linear nits, then re-encodes the blended result to PQ in place.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> outputImage`
  - `[[vk::binding(1, 0)]] public Sampler2D sourceImage`
- `main.comp.slang`:
  - Push constant: `struct PresentPush { float uiNits; }; [[vk::push_constant]] PresentPush pc;` (defined locally in this file).
  - Constants and functions: `PQ_M1..PQ_C3`, `pqEncode`, `pqDecode`, `srgbChannelToLinear`, `srgbToLinear`, `BT709_TO_BT2020`.
  - Entry point: `[shader("compute")] [numthreads(16, 16, 1)] void main(uint3 tid : SV_DispatchThreadID)`.

## Invariants
- `outputImage` must contain PQ-encoded BT.2020 world pixels on input and is overwritten in place with the composited PQ result.
- `sourceImage` holds premultiplied sRGB UI; straight color is recovered via `clamp(ui.rgb / alpha, 0.0, 1.0)` and scaled by `pc.uiNits`.
- When `ui.a > 0.0`, world PQ is decoded to nits, UI nits are converted from BT.709 to BT.2020 via `mul(BT709_TO_BT2020, uiNits709)`, blended as `worldNits2020 * (1 - alpha) + uiNits2020 * alpha`, and re-encoded with `pqEncode`. When `ui.a == 0.0`, world PQ is passed through unchanged.
- 16x16x1 workgroup; threads outside `outputImage` dimensions return early. `PresentPush` is declared locally and is not reflected via `shaders/layout/layout_probe.slang`.

## Side Effects
- Reads and overwrites `outputImage[pix]` (`rgba16f`, alpha `1.0`) in place; reads `sourceImage` at integer pixel via `Load(int3(pix, 0))`.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
