# SDR Present Pipeline

## Overview
Compute pass that converts a complete sRGB/BT.709 SDR frame to a PQ/BT.2020 `rgba16f` image at paper white `pc.uiNits`.

## Interface
- `bindings.slang`:
  - `[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> outputImage`
  - `[[vk::binding(1, 0)]] public Sampler2D sourceImage`
- `main.comp.slang`:
  - Push constant: `struct PresentPush { float uiNits; }; [[vk::push_constant]] PresentPush pc;` (defined locally in this file).
  - Constants and functions: `PQ_M1..PQ_C3`, `pqEncode`, `srgbChannelToLinear`, `srgbToLinear`, `BT709_TO_BT2020`.
  - Entry point: `[shader("compute")] [numthreads(16, 16, 1)] void main(uint3 tid : SV_DispatchThreadID)`.

## Invariants
- Source pixels are loaded at integer coordinates via `sourceImage.Load(int3(pix, 0))`, converted sRGB -> linear, scaled by `pc.uiNits`, transformed BT.709 -> BT.2020 via `mul(BT709_TO_BT2020, nits709)`, and PQ-encoded with `pqEncode`.
- 16x16x1 workgroup; threads outside `outputImage` dimensions return early.
- `PresentPush` is declared locally and is not reflected via `shaders/layout/layout_probe.slang`.

## Side Effects
- Writes `outputImage[pix]` (`rgba16f`, alpha `1.0`); reads `sourceImage`. No storage writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
