# Name Tag Pipeline

## Overview
Camera-relative raster pipeline for rendering textured text name tags. The vertex stage transforms position, UV, and color using `NameTagPush`; the fragment stage samples the font atlas alpha channel and multiplies it into the incoming color alpha.

## Interface
- `bindings.slang`: `[[vk::binding(0, 0)]] public Sampler2D fontAtlas`.
- `vertex.vert.slang`:
  - Push constant: `[[vk::push_constant]] NameTagPush pc` (`curViewProj`, `camOffset` from [overlay_common.slang](../../common/overlay_common.slang)).
  - Inputs: `VertexInput` (`location(0) float3 position`, `location(1) float2 uv`, `location(2) float4 color`).
  - Outputs: `VertexOutput` (`SV_Position position`, `location(0) float2 uv`, `location(1) float4 color`).
  - Entry point: `[shader("vertex")] VertexOutput main(VertexInput input)` computes `mul(pc.curViewProj, float4(input.position - pc.camOffset, 1.0))` and forwards `uv` and `color`.
- `fragment.frag.slang`:
  - Inputs: `FragmentInput` (`location(0) float2 uv`, `location(1) float4 color`).
  - Entry point: `[shader("fragment")] float4 main(FragmentInput input) : SV_Target0` samples `fontAtlas.Sample(input.uv).a` and returns `float4(input.color.rgb, input.color.a * alpha)`.
- Shared push-constant definition (`NameTagPush`): [overlay_common.slang](../../common/overlay_common.slang).

## Invariants
- Push constants use `NameTagPush` (`curViewProj`, `camOffset`) defined in `shaders/common/overlay_common.slang`.
- Vertex outputs location 0 = `uv` and location 1 = `color` match fragment inputs exactly.
- Vertex position is made camera-relative (`input.position - pc.camOffset`) before projection with `pc.curViewProj`.
- Fragment output RGB is passed through unmultiplied from `input.color.rgb`; only alpha is multiplied by the sampled font atlas alpha.

## Side Effects
- Writes vertex `SV_Position` and fragment `SV_Target0` color; samples `fontAtlas`. No storage or image writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
