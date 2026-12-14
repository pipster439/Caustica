# Shaders Blueprint

## System Overview
Slang shader sources for Caustica's Vulkan ray-tracing and post-processing renderer, compiled to SPIR-V at build time by the `compileShaders` Gradle task (requires `slangc` and `spirv-val`) and accompanied by reflection-generated Java shader records (`generateShaderRecords`) and descriptor bindings (`generateRtBindings`). The tree is divided into shared ABI contracts (`common/`), the build-time reflection probe (`layout/`), and 15 GPU pipelines (`pipelines/`).

## Subdirectories & System Boundaries
- [common](./common/README.md): Shared Slang push-constant and state structs (`ExposureHistPush`, `ExposureResolvePush`, `ExposureState`, `DisplayPush`, `BloomPush`, `DebugPresentPush`, `OverlayPush`, `NameTagPush`, `RainPush`) imported across pipeline packages and probed for Java layout generation.
- [layout](./layout/README.md): Build-time reflection probe (`layout_probe.slang`) exposing `WorldPush`, `MaterialHeader`, `ExposureState`, and all reflected push-constant structs to `generateShaderRecords`; not packaged as a runtime shader.
- [pipelines](./pipelines/README.md): Fifteen pipeline directories — the wavefront ray-tracing `world` pipeline (plus shared world modules for sky physics, water, weather, rain, lighting, guides), display-chain compute passes (`exposure_hist`, `exposure_resolve`, `bloom`, `display`, `debug_present`, `hdr_composite`, `sdr_present`, `sky_lut`, `rain`), and raster overlay pipelines (`block_outline`, `entity_glow`, `name_tag`, `overlay_composite`, `depth_copy`).

## Global Invariants
- All stage shaders are compiled with `slangc -target spirv -profile spirv_1_5 -matrix-layout-column-major -warnings-as-errors all -warnings-disable 41012 -g` and validated with `spirv-val`; every `.slang` directory is passed as an include path.
- Stage files must be named `<name>.<stage>.slang` where `<stage>` is one of `rgen`, `rchit`, `rahit`, `rmiss`, `rcall`, `comp`, `vert`, `frag`; non-stage files (e.g., `world_common.slang`, `sky.slang`, `layout_probe.slang`) are imported or probed and are not compiled as standalone SPIR-V stages.
- Output names (`<name>.<stage>.spv`) must be unique across `shaders/`; `build.gradle` fails compilation on duplicates.
- `pipelines/world/indirect.rgen.slang` is compiled into both `pipelines/world/indirect.rgen.spv` (capability-free fallback) and `pipelines/world/indirect_ser.rgen.spv` (with `-DCAUSTICA_ENABLE_EXT_SER -capability spvShaderInvocationReorderEXT`).
- Shared GPU struct layouts use explicit `Std430DataLayout` / Std430-compatible field orders and must remain synchronized with Java records/serializers generated from [layout_probe.slang](./layout/layout_probe.slang).
- Color-space contracts: world ray transport operates in scene-linear ACEScg (AP1/D60); sky, weather, and water tint math operate in linear BT.709 (D65) and convert once via `bt709ToAcesCg` at consumer seams; SDR/PQ presentation converts BT.709 to BT.2020/PQ.
- Raster overlay stages (`block_outline`, `entity_glow`, `name_tag`) share `OverlayPush`/`NameTagPush` from `common/overlay_common.slang` and operate in camera-relative coordinates (`position - camOffset`).

## Global Side Effects
- Build-time outputs: compiled SPIR-V under `build/generated/shaders/caustica/shaders/**/*.spv` (`compileShaders`), generated Java shader records under `build/generated/sources/shaderRecords` (`generateShaderRecords`), and generated descriptor bindings under `build/generated/sources/rtBindings` (`generateRtBindings`).
- Runtime GPU effects: writes to render/guide/HDR targets, exposure histogram/state buffers, path continuation queue (`pathQueueAddr`), and the depth attachment (`depth_copy`); reads TLAS, atlases, 3D/atmosphere LUTs, and device buffers referenced by push-constant addresses.

## System Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
- Reflection generation: `./gradlew generateShaderRecords`, `./gradlew generateRtBindings`
