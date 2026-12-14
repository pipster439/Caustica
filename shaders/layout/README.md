# Shader Layout Reflection Probe

## Overview
Build-time Slang reflection probe consumed by the `generateShaderRecords` Gradle task (`probeSource = file("shaders/layout/layout_probe.slang")` in `build.gradle`). Exposes GPU data structs and every reflected push-constant block in a single module so Slang JSON reflection reports exact Std430 byte offsets, total sizes, array strides, and matrix modes for Java record/serializer generation.

## Interface
- `layout_probe.slang` (no stage suffix; not compiled by `compileShaders`):
  - Imports: `world_common`, `display_common`, `rain_common`.
  - Wrapper structs: `WorldPushLayoutProbe` (`WorldPush values[2]`), `MaterialHeaderLayoutProbe` (`MaterialHeader values[2]`), `ExposureStateLayoutProbe` (`ExposureState values[2]`).
  - Bindings: `worldPushLayoutProbe` (`vk::binding(0, 0)`), `materialHeaderLayoutProbe` (`vk::binding(1, 0)`), `exposureStateLayoutProbe` (`vk::binding(2, 0)`), all `StructuredBuffer<..., Std430DataLayout>`.
  - Push constants and compute entry points (all `[shader("compute")] [numthreads(1, 1, 1)]`, guarded by `if (id.x == 0xFFFFFFFFu)`):
    - `pushConstantsLayoutProbe` (`WorldPushConstants`) — `main`
    - `exposureHistPushProbe` (`ExposureHistPush`) — `probeExposureHistPush`
    - `exposureResolvePushProbe` (`ExposureResolvePush`) — `probeExposureResolvePush`
    - `rainPushProbe` (`RainPush`) — `probeRainPush`
    - `displayPushProbe` (`DisplayPush`) — `probeDisplayPush`
    - `debugPresentPushProbe` (`DebugPresentPush`) — `probeDebugPresentPush`
    - `pushAddrLayoutProbe` (`PushAddr`) — `probePushAddr`
    - `bloomPushProbe` (`BloomPush`) — `probeBloomPush`
- Referenced type definitions: [world_common.slang](../pipelines/world/world_common.slang), [display_common.slang](../common/display_common.slang), [rain_common.slang](../common/rain_common.slang).

## Invariants
- Build-time probe only: `layout_probe.slang` has no `.comp.slang` stage suffix and is not packaged as a runtime SPIR-V shader by `compileShaders`; it is compiled/reflected by `generateShaderRecords`.
- Each wrapper uses `values[2]` so Slang's reflected array stride reports the complete, tail-padded byte size of `WorldPush`, `MaterialHeader`, and `ExposureState`.
- Each push-constant struct has its own dedicated entry point because SPIR-V allows only one push-constant block reachable per entry point, while reflection parameters are enumerated module-wide.
- Every entry point keeps its parameter reachable through an impossible dispatch guard (`id.x == 0xFFFFFFFFu`) so reflection sees the type without requiring a writable output resource.

## Side Effects
- None at runtime. At build time, `generateShaderRecords` invokes `slangc` reflection on this file and emits Java records/serializers under `build/generated/sources/shaderRecords`.

## Verification
- Run: `./gradlew test`
- Reflection generation: `./gradlew generateShaderRecords`
