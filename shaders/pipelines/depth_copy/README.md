# Depth Copy Pipeline

## Overview
Fullscreen fragment pass that copies the path tracer's reversed-Z guide depth from render resolution into the main target's D32 depth attachment before the vanilla weather fallback runs.

## Interface
- `main.frag.slang`:
  - Push constant: `struct DepthCopyPush { float2 sourceScale; }; [[vk::push_constant]] DepthCopyPush pc;` (defined locally in this file).
  - Binding: `[[vk::binding(0, 0)]] public Texture2D<float> sourceDepth`.
  - Entry point: `[shader("fragment")] void main(float4 position : SV_Position, out float depth : SV_Depth)`.
  - Behavior: computes `sourcePixel = clamp(int2(floor(position.xy * pc.sourceScale)), int2(0, 0), int2(max(int(sourceWidth) - 1, 0), max(int(sourceHeight) - 1, 0)))` and writes `sourceDepth.Load(int3(sourcePixel, 0))` to `SV_Depth`.

## Invariants
- `DepthCopyPush` is declared locally in `main.frag.slang` rather than in `shaders/common/display_common.slang`.
- Depth values are copied verbatim (preserving reversed-Z convention) via nearest-neighbor `pc.sourceScale` mapping and clamped to `sourceDepth` bounds.
- Out-of-range source coordinates clamp to `[0, max(dimension - 1, 0)]`.

## Side Effects
- Writes the bound depth attachment (`SV_Depth`); reads `sourceDepth` texture. No color target or storage writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
