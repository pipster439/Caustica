# Entity Glow Pipeline

## Overview
Minimal camera-relative raster pipeline for entity glow geometry. The vertex stage projects `OverlayPush`-transformed vertices and the fragment stage emits `OverlayPush.color`.

## Interface
- `vertex.vert.slang`: `[[vk::push_constant]] OverlayPush pc`; `VertexInput { [[vk::location(0)]] float3 position }`; `VertexOutput { float4 position : SV_Position }`; `[shader("vertex")] main` computes `mul(pc.curViewProj, float4(input.position - pc.camOffset, 1.0))`.
- `fragment.frag.slang`: `[[vk::push_constant]] OverlayPush pc`; `[shader("fragment")] float4 main() : SV_Target0` returns `pc.color`.
- Shared push-constant definition (`OverlayPush`): [overlay_common.slang](../../common/overlay_common.slang).

## Invariants
- Both stages share the exact `OverlayPush` layout from `shaders/common/overlay_common.slang`.
- Vertex positions are made camera-relative (`input.position - pc.camOffset`) before projection with `pc.curViewProj`.

## Side Effects
- Writes vertex `SV_Position` and fragment `SV_Target0` color. No descriptor bindings or storage writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
