# Overlay Composite Pipeline

## Overview
Fullscreen raster pipeline that composites a source overlay texture into the target, supporting both direct passthrough and Sobel-edge glow extraction. The vertex stage synthesizes a fullscreen triangle from `SV_VertexID`; fragment stages read `sourceImage` directly by integer pixel coordinates.

## Interface
- `bindings.slang`: `[[vk::binding(0, 0)]] public Texture2D<float4> sourceImage`.
- `vertex.vert.slang`: `[shader("vertex")] float4 main(uint vertexIndex : SV_VertexID) : SV_Position` maps `vertexIndex` to `float2((vertexIndex << 1u) & 2u, vertexIndex & 2u) * 2.0 - 1.0` with `z = 0.0, w = 1.0`.
- `passthrough.frag.slang`: `[shader("fragment")] float4 main(float4 position : SV_Position) : SV_Target0` returns `sourceImage[int2(position.xy)]`.
- `glow.frag.slang`:
  - Constant: `EDGE_THRESHOLD = 0.02`.
  - Helper: `coverage(int2 pixel, int2 size)` returns `sourceImage[clamp(pixel, int2(0), size - int2(1))].a`.
  - Entry point: `[shader("fragment")] float4 main(float4 position : SV_Position) : SV_Target0` suppresses interior pixels (`coverage(pixel) > 0.5`), computes Sobel edge magnitude from 8 neighbor alphas (`edge = clamp(length(float2(gx, gy)), 0.0, 1.0)`), returns `float4(0.0)` when `edge <= EDGE_THRESHOLD`, and otherwise returns `float4(meanRgb, edge)` averaged over 3x3 neighbors with `alpha > 0.5` (or `float4(0.0)` if `count <= 0.0`).

## Invariants
- `vertex.vert.slang` draws a single fullscreen triangle from 3 vertex invocations (`SV_VertexID` 0..2) with no vertex buffer.
- Fragment shaders index `sourceImage` using clamped integer `SV_Position.xy` coordinates rather than normalized UVs.
- `glow.frag.slang` outputs zero RGB and zero alpha inside opaque regions (`coverage > 0.5`) and in low-gradient regions (`edge <= EDGE_THRESHOLD`), and uses `edge` as output alpha.

## Side Effects
- Writes `SV_Target0`; reads `sourceImage`. No storage writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
