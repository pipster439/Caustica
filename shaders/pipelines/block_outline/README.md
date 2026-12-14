# Block Outline Pipeline

## Overview
Raster pipeline for the block-breaking selection outline. Vertex and fragment stages share `OverlayPush` from [overlay_common.slang](../../common/overlay_common.slang) to project camera-relative outline edges and test each edge endpoint against the TLAS with an inline ray query so occluded segments are discarded.

## Interface
- `bindings.slang`: `[[vk::binding(0, 0)]] public RaytracingAccelerationStructure tlas`.
- `vertex.vert.slang`: `[shader("vertex")] main(VertexInput)` reads `VertexInput.position` (`vk::location(0)`), subtracts `pc.camOffset`, writes `VertexOutput.cameraRelative` (`vk::location(0)`) and `VertexOutput.position = mul(pc.curViewProj, float4(output.cameraRelative, 1.0))`.
- `fragment.frag.slang`: `[shader("fragment")] main(FragmentInput)` reads `cameraRelative` (`vk::location(0)`), returns `pc.color` when `length(input.cameraRelative) < 1.0e-4`, otherwise casts a `RayQuery<RAY_FLAG_FORCE_OPAQUE | RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH>` inline ray from `pc.camOffset` toward `input.cameraRelative / distanceToEdge` (`TMin = 0.001`, `TMax = max(distanceToEdge - 0.01, 0.001)`) using `CULL_PRIMARY = 0x02u`, discards on `CommittedStatus() != COMMITTED_NOTHING`, and outputs `pc.color`.
- Shared push-constant definitions (`OverlayPush`: `curViewProj`, `camOffset`, `color`): [overlay_common.slang](../../common/overlay_common.slang).

## Invariants
- Vertex and fragment stages must use the identical `OverlayPush` layout defined in `shaders/common/overlay_common.slang`.
- `vertex.vert.slang` transforms `input.position - pc.camOffset` through `pc.curViewProj`; `fragment.frag.slang` reconstructs the ray origin as `pc.camOffset` and direction as the normalized `cameraRelative` vector.
- Endpoints within `1.0e-4` of the camera always emit `pc.color` without tracing.
- Visibility queries use `CULL_PRIMARY = 0x02u` with `RAY_FLAG_FORCE_OPAQUE | RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH`; any committed hit discards the fragment.

## Side Effects
- Reads the bound `tlas` via inline `RayQuery`; discards fragments or writes `SV_Target0` color. No storage or image writes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
