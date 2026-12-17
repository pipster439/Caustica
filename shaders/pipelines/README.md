# Pipelines Blueprint

## Overview
GPU pipeline shader packages under `shaders/pipelines/`. Each subdirectory contains a `bindings.slang` descriptor/push-constant module (except `depth_copy`, which declares its binding inline) and one or more Slang stage entry points named `<name>.<stage>.slang`. Shared push-constant/state structs live in [common](../common/README.md); build-time reflection probing lives in [layout](../layout/README.md); world ray-tracing shared modules live under [world](./world/README.md) and are imported by `rain` and `sky_lut`.

## Subdirectories & Boundaries
- [block_outline](./block_outline/README.md): Raster vertex/fragment pipeline for the block-breaking outline; projects camera-relative edges and discards endpoints occluded in `tlas` via inline `RayQuery` (`CULL_PRIMARY = 0x02u`).
- [bloom](./bloom/README.md): Compute bloom pyramid pass (`MODE_PREFILTER`, `MODE_DOWNSAMPLE`, `MODE_UPSAMPLE`) with exposure-scaled Karis prefilter, 13-tap downsample, rolloff, and in-place tent upsample.
- [camera_media](./camera_media/README.md): Render-resolution compute pass combining half-resolution fog bilateral upsampling (or full-resolution fog/god-rays/local light cones with short-air-prefix bypass and pixel-space blue-noise jitter) with camera-segment volumetric cloud marching into `cameraMedia` for `world/indirect.rgen.slang`.
- [cloud_map](./cloud_map/README.md): Per-frame top-down cloud transmittance map compute pass (128x128 Low, 256x256 Medium/High) covering the camera-centered 512-block radius of the periodic cloud domain; writes low/high/combined deck transmittance for terrain/fog shadows and cloud lighting.
- [debug_present](./debug_present/README.md): Post-display compute pass rendering `DebugPresentPush.debugView` modes `1..9` (normal, albedo, depth, roughness, specular albedo, specular motion, exposure false color, metering weight, motion).
- [depth_copy](./depth_copy/README.md): Fullscreen fragment pass copying reversed-Z guide depth from render resolution into the main target's `SV_Depth` attachment via `DepthCopyPush.sourceScale`.
- [display](./display/README.md): Display-transform compute pass applying exposure, additive bloom, optional ACES look LUT, and SDR/HDR ACES 2.0 output-transform LUTs to produce `outputImage` (`rgba8`) and optional `hdrImage` (PQ/BT.2020).
- [entity_glow](./entity_glow/README.md): Minimal camera-relative vertex/fragment overlay pipeline projecting geometry through `OverlayPush` and outputting `pc.color`.
- [exposure_hist](./exposure_hist/README.md): Strided log2-luminance histogram compute pass building three 256-bin populations (surface, sky, emissive) in `histBins` via `groupshared` accumulation.
- [exposure_resolve](./exposure_resolve/README.md): Single-invocation auto-exposure controller computing population-capped, percentile-trimmed mean luminance, curve compensation, EV-space smoothing, persistent `ExposureState`, and residual exposure multiplier.
- [fog_half_res](./fog_half_res/README.md): Half-resolution camera-segment fog/god-ray compute pass using inline RayQuery shadows and writing pre-exposed media plus linear scene distance for depth-aware bilateral upsampling in `world/indirect.rgen.slang`.
- [hdr_composite](./hdr_composite/README.md): Compute pass compositing premultiplied sRGB UI over PQ/BT.2020 world pixels in linear nits (`PresentPush.uiNits`) and re-encoding PQ in place.
- [name_tag](./name_tag/README.md): Camera-relative vertex/fragment pipeline transforming text geometry with `NameTagPush` and modulating color alpha with `fontAtlas` alpha.
- [overlay_composite](./overlay_composite/README.md): Fullscreen-triangle vertex plus passthrough and Sobel-edge `glow` fragment shaders compositing `sourceImage`.
- [rain](./rain/README.md): Post-DLSS display-resolution rain composite compute pass rendering procedural streaks and splash rings with heightmap occlusion, static light grid, dynamic lights, and optional `skyViewLut` ambient.
- [sdr_present](./sdr_present/README.md): Compute pass converting a complete sRGB/BT.709 SDR frame to PQ/BT.2020 `rgba16f` at `PresentPush.uiNits`.
- [sky_lut](./sky_lut/README.md): Three compute passes baking static transmittance (256x64), static multiscatter (32x32), and per-frame two-body sky-view (192x216) atmosphere LUTs.
- [world](./world/README.md): Wavefront ray-tracing pipeline (`primary.rgen`, `indirect.rgen` / `indirect_ser.rgen`, `closest_hit.rchit`, `any_hit.rahit`, `sky.rmiss`, `guide.rmiss`) plus shared modules for world ABI, lighting/RIS, DLSS-RR guides, sky physics, water waves/caustics, weather, and rain wetness.

## Invariants
- Every pipeline directory defines its descriptor/push bindings in `bindings.slang` except `depth_copy`, whose `main.frag.slang` declares `DepthCopyPush` and `sourceTexture` inline; `hdr_composite` and `sdr_present` declare local `PresentPush` structs in `main.comp.slang`.
- Stage files follow the `build.gradle` glob `**/*.{rgen,rchit,rahit,rmiss,rcall,comp,vert,frag}.slang` and must produce unique output names (`<name>.<stage>.spv`).
- `indirect.rgen.slang` is the only stage compiled twice: a capability-free fallback (`pipelines/world/indirect.rgen.spv`) and an EXT SER variant (`pipelines/world/indirect_ser.rgen.spv`) defined by `CAUSTICA_ENABLE_EXT_SER` and `spvShaderInvocationReorderEXT`.
- Push-constant and state structs shared with Java generated records (`ExposureHistPush`, `ExposureResolvePush`, `DisplayPush`, `BloomPush`, `DebugPresentPush`, `ExposureState`, `RainPush`, `WorldPush`, `WorldPushConstants`, `MaterialHeader`, `PushAddr`) come from [common/display_common.slang](../common/display_common.slang), [common/rain_common.slang](../common/rain_common.slang), or [world/world_common.slang](./world/world_common.slang) and are probed by [layout/layout_probe.slang](../layout/layout_probe.slang).
- Raster overlay pipelines (`block_outline`, `entity_glow`, `name_tag`) share `OverlayPush`/`NameTagPush` from [common/overlay_common.slang](../common/overlay_common.slang) and apply camera-relative translation (`position - camOffset`) before `curViewProj`.

## Side Effects
- Compute and fragment stages write bound output textures (`outputImage`, `dstImage`, `rainOutput`, `fogHalfRes`, `fogHalfResDepth`, `cloudMapOut`, `gNormal`, `gAlbedo`, `gDepth`, `gMotion`, `gSpecAlbedo`, `gSpecMotion`, `transmittanceImage`, `multiScatterImage`, `skyViewImage`, `hdrImage`) and structured buffers (`histBins`, `stateBuf`, `pathQueueAddr`); `depth_copy` writes `SV_Depth`.
- Read-only inputs include render targets, guide buffers, 3D LUTs, atmosphere LUTs, texture atlases, TLAS, and device pointers pushed via push constants.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
- Reflection generation: `./gradlew generateShaderRecords`, `./gradlew generateRtBindings`
