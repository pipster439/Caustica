# Ray Tracing Core (`rt`)

## Overview

This package contains Caustica's core Vulkan ray tracing runtime: the `RtComposite` frame orchestrator, `RtContext` VMA/device resource factory, `RtDeviceBringup` extension/feature/queue bringup, `RtGpuExecutor` async compute queue and timeline semaphore executor, `RtFramePresenter` DLSS-FG frame presentation, Vulkan diagnostics, HDR metadata, look package, OpenEXR writer, Reflex low-latency wrapper, scene units, UI overlay bridge, and debug labels. It also hosts the acceleration structures, entities, lighting, materials, overlays, pipelines, terrain, and weather subpackages.

## Interface

- `RtComposite`: Singleton `INSTANCE` orchestrating per-frame ray tracing, DLSS-RR/FG, exposure, rain, bloom, display/debug present, HDR/SDR-to-PQ presentation, EXR residual-exposure export, and resource reload/teardown (`enabled`, `frameCounter`, `currentTlasHandle`, `hasFailed`, `exposure`, `exportLatestResidualExposureExr`, `requiresVanillaWorldFallback`, `resetFailureLatch`, `captureFrame`, `resetExposureHistory`, `currentViewProjection`, `beginFrame`, `currentGraphicsUse`, `finishGraphicsUse`, `endFrame`, `composite`, `ensureResourcesReady`, `onResourceReloadStart`, `destroy`, `isHdrPresentActive`, `suppressHdrPresentForVanillaRain`, `hdrBackbufferView`, `hdrBackbufferImage`, `presentHdr`, `isPqSdrPresentActive`, `presentSdrToPq`, `captureFgHudless`, `copyGuideDepthTo`, `fgInterpolate`).
- `RtContext`: VMA allocator and Vulkan resource factory (`get()`, `currentOrNull()`, `check`, `device`, `vk`, `vma`, `gpuExecutor`, `shaderGroupHandleSize`, `shaderGroupBaseAlignment`, `shaderGroupHandleAlignment`, `maxShaderGroupStride`, `updateAfterBindCombinedImageSamplerLimit`, `accelerationStructureScratchAlignment`, `createBuffer`/`createAlignedBuffer`/`createAsyncAlignedBuffer`/`createAsyncBuffer`/`createUploadBuffer`/`createReadbackBuffer`, `createStorageImage` overloads, `createTransientMsaaColorImage`, `submitSync`, `waitIdle`, `destroy`).
- `RtDeviceBringup`: Device extension/feature/queue bringup and capability queries (`RT_EXTENSIONS`, `OPTIONAL_RT_EXTENSIONS`, `REFLEX_EXTENSIONS`, `enabledByProperty`, `rtRequested`, `worldRaygenShader`, `worldPrimaryRaygenShader`, `serExtEnabled`, `ommEnabled`, `reflexEnabled`, `presentIdEnabled`, `maxOpacity4StateSubdivisionLevel`, `wideLinesEnabled`, `maxLineWidth`, `overlayMsaaSamples`, `computeQueueReserved`, `computeQueueFamilyIndex`, `computeQueueIndex`, `reserveComputeQueue`, `addExtensions`, `addFeatures`, `probe`).
- `RtGpuExecutor`: Reserved-compute-queue executor and timeline synchronization (`submit`, `markPublished`, `beginGraphicsUse`, `endGraphicsUse`, `graphicsUseWaiter`, `latestGraphicsUse`, `throwIfFailed`, `retireAfterGraphics`, `retireUnpublished`, `hasPendingDestroys`, `flushDestroysAfterDeviceIdle`, `shutdown`; nested `Build`, `GraphicsUse`, `TrackedGraphicsUse`, `GraphicsUseWaiter`).
- `RtFramePresenter`: Singleton `INSTANCE` for DLSS-FG generated-frame presentation (`isActive`, `prepareExtraFrames`, `flushPendingPresents`, `destroy`).
- `VulkanDiagnostics`: Startup Vulkan logging and crash diagnostics (`logInstanceLayers`, `addDeviceFaultExtension`, `addDeviceFaultFeature`, `attachNvDiagnosticsConfig`, `logEnabledExtensions`, `probe`, `breadcrumb`, `setInFlight`, `noteQueueSubmission`, `registerBuffer`, `unregisterBuffer`, `reportDeviceLost`).
- `RtFrameStats`: Profiling utility (`enabled()`, `FRAME`, `Scope`, `Profile` with `begin`, `beginIfInactive`, `stage`, `startStage`, `endStage`, `count`, `end`).
- `RtHdr`: HDR mastering metadata and extension helpers (`addDeviceExtension`, `metadataExtensionEnabled`, `applyMasteringMetadata`, `masteringMetadata`, `logConfig`, `logSurfaceCapabilities`).
- `RtLookPackage`: Immutable look package record (`SCHEMA_VERSION=5`, `DEFAULT_ID`, `DEFAULT_JSON`, `current()`, nested `Exposure`, `Bloom`, `Lighting`, `Sky`).
- `RtOpenExrWriter`: Package-private uncompressed half-float OpenEXR writer (`write(Path, int width, int height, short[] rgba, Metadata)`).
- `RtReflex`: Singleton `INSTANCE` for NVIDIA Reflex markers and sleep (`MARKER_SIMULATION_START/END`, `MARKER_RENDERSUBMIT_START/END`, `MARKER_PRESENT_START/END`, `enabled`, `currentSimFrameId`, `advancePresentId`, `appliedSwapchain`, `applySleepMode`, `sleep`, `marker`, `destroy`).
- `RtSceneUnits`: Scene luminance constants (`NITS_PER_UNIT=1.0f`, `EV100_OFFSET`).
- `RtUiOverlay`: Shared UI overlay target and redirect/composite helpers (`enabled`, `populatedThisFrame`, `markConsumed`, `overlayWidth`, `overlayHeight`, `overlayColorView`, `overlayColorImage`, `beginAndRedirect`, `beginCompositeLayer`, `beginFrame`, `beginOutputRedirect`, `endOutputRedirect`, `compositeIfUsed`, `destroy`).
- `RtDebugLabels`: Debug object naming and scoped command labels (`name`, `nameBuffer`, `nameImage`, `nameImageView`, `nameAccelerationStructure`, `nameMicromap`, `scope`, `Scope.NOOP`).
- Subdirectories:
  - [accel](./accel/README.md): Vulkan buffer/image wrappers and BLAS/TLAS/opacity-micromap acceleration structure management.
  - [ambient](./ambient/README.md): Client ambient particle simulation (leaves, fireflies, waterfall mist, cave drips, ripples) and 4-slot ring GPU ambient effects buffer.
  - [entity](./entity/README.md): Entity, block-entity, particle, glow, and name-tag capture into terrain layout with BLAS/TLAS management.
  - [light](./light/README.md): Intermediate lighting grouping (dynamic lights in `light/dynamic`, ReSTIR reservoirs in `light/restir`).
  - [material](./material/README.md): LabPBR/normal/emission material pages, material registry, and override rules.
  - [overlay](./overlay/README.md): World overlay features (glow, name tags, block outline) and dynamic-rendering pipelines.
  - [pipeline](./pipeline/README.md): Ray tracing, exposure, bloom, depth copy, LUT, rain, display, HDR/SDR/debug present, and DLSS-RR/FG pipelines.
  - [terrain](./terrain/README.md): Chunk-synced terrain meshing, streaming, compaction, OMM, lighting hierarchy/grid, and LOD subpackage.
  - [weather](./weather/README.md): Weather state evaluation, GPU rain heightmap, and vanilla precipitation fallback.

## Invariants

- `RtComposite`: `WORLD_PUSH_SIZE` and `WorldPushConstantsData.BYTE_SIZE` are generated from Slang reflection; push data uses a host-visible BDA ring of `PUSH_RING=6` slots guarded by `TrackedGraphicsUse`. `beginFrame()` throws `IllegalStateException` if the prior frame's `pendingGraphicsUse` was not finished; `finishGraphicsUse()` throws if `RtContext.currentOrNull()` is null. `composite()` resets per-frame HDR flags, increments `frameCounter`, and latches `failed=true` on any `Throwable`. `recordFrame` records entity BLAS builds → barriers → TLAS → push constants → sky LUT → primary trace → indirect trace → DLSS-RR/fallback upscale → exposure + readback → optional rain → display → optional debug present → copy to native color, executing the command buffer before marking graphics uses. `presentHdr` and `presentSdrToPq` clamp copy extents and use acquire/present semaphores with Y-flipped blits to the swapchain.
- `RtContext.get` returns `null` and latches `unavailable=true` if backend is not `VulkanDevice` or compute queue is not reserved; `createBuffer` ORs `SHADER_DEVICE_ADDRESS_BIT`, validates power-of-two alignment and non-zero aligned device address, and uses `CONCURRENT` sharing for async buffers when graphics/compute queue families differ; storage/MSAA images are transitioned synchronously to `GENERAL` before return; `waitIdle` holds `deviceQueueHostLock`.
- `RtDeviceBringup`: All 5 required RT extensions and 10 required features must be supported to enable RT; absence of optional OMM/SER/presentId never disables RT. `reserveComputeQueue` selects a compute-capable queue with remaining capacity (preferring non-graphics families) and expands queue create infos/priorities. RT enablement is fixed at device creation.
- `RtGpuExecutor`: Batches at most 32 jobs per submission; signals `buildTimeline` at `ALL_COMMANDS`; `beginGraphicsUse` awaits build submission so present dependencies are submitted before exposure; graphics waits `TERRAIN_READ_STAGES`; destroys run only when `lastUseValue <= completed graphicsTimeline`; `shutdown` joins the executor thread before `ctx.waitIdle()`.
- `VulkanDiagnostics`: Fault/breadcrumb/buffer registries are bounded (`MAX_FAULT_RECORDS=64`, `MAX_BREADCRUMBS=96`, vendor binary `<= 64 MiB`); device-lost reporting runs at most once via `FAULT_REPORTED` CAS; buffer lookup uses unsigned range containment in `ConcurrentSkipListMap`.
- `RtHdr`: Mastering metadata uses Rec.2020/D65 primaries, `minLuminance=0.0001f`, `maxLuminance=MaxCLL=masteringPeakNits`, `MaxFALL=0.0f`; `applyMasteringMetadata` requires `hdrMetadataExtensionEnabled` and non-zero swapchain.
- `RtLookPackage`: Static default package loads `DEFAULT_JSON` at class initialization; `parse` validates `schemaVersion == 5`, 4 strictly increasing exposure curve points, local LMT filename, bloom/lighting/sky bounds.
- `RtOpenExrWriter.write`: Reverses Vulkan bottom-up rows to top-down scanlines, writes lexicographic `A,B,G,R` half-float channels with no compression, embeds ACEScg/AP1 D60 chromaticities and Caustica exposure metadata.
- `RtReflex`: Requires `ENABLED` and `RtDeviceBringup.reflexEnabled()`; simulation and present counters are separate monotonic sequences; `sleep` blocks on `vkWaitSemaphores` (200ms timeout); marker failures warn without disabling, while exceptions latch `failed=true`.
- `RtSceneUnits`: `1.0` scene unit equals `1.0 cd/m²` (`NITS_PER_UNIT`); `EV100 = log2(sceneValue) + EV100_OFFSET`.
- `RtUiOverlay`: Disabled while `compositeFailed` or before `Minecraft.isGameLoadFinished()`; uses premultiplied-over blending; cleared once per frame; in HDR mode leaves `usedThisFrame=true` for `presentHdr` to consume, in SDR mode composites onto `mainRenderTarget`; any `Throwable` latches `compositeFailed=true`.
- `RtFramePresenter`: Resets `pendingCount` at entry; blits with Y-flip onto extra swapchain images acquired with 5s timeout; `flushPendingPresents` presents acquired images and clears `pendingCount` in `finally`; any `Throwable` latches `failed=true`.
- `RtDebugLabels`: No-ops on null/blank/zero handles; prefixes names with `"RT "` and appends breadcrumbs.

## Side Effects

- `RtComposite` allocates, recreates, and destroys Vulkan pipelines, storage/guide/output/bloom/display/HDR/rain/UI images, push-ring buffers, LUTs, samplers, and TLAS ring; submits command buffers; writes residual-exposure EXR files; triggers material/entity/terrain rebuilds on resource reload; logs via `CausticaMod.LOGGER`.
- `RtContext` creates/destroys VMA buffers, images, views, allocator, command pool, and `RtGpuExecutor`; submits synchronous one-shot command buffers with fence waits; invokes `VulkanDiagnostics.reportDeviceLost` on device loss.
- `RtDeviceBringup` mutates Vulkan device queue create infos, extension lists, and feature sets, and mutates static capability flags.
- `RtGpuExecutor` creates/joins its daemon executor thread, creates/destroys timeline semaphores and transient command pool, submits compute command buffers under `deviceQueueHostLock`, and runs deferred destroy jobs.
- `VulkanDiagnostics` mutates static breadcrumb/in-flight/buffer registries, queries driver fault info and VMA heap budgets, and may write `caustica-device-fault-<timestamp>.bin` files.
- `RtFramePresenter` acquires/presents swapchain images, creates/destroys acquire semaphores, and records blits on the Minecraft encoder.
- `RtReflex` creates/destroys a timeline semaphore and calls NV low-latency sleep/mode/marker entry points.
- `RtUiOverlay` creates/resizes/destroys a `TextureTarget`, overrides RenderSystem output color/depth textures, clears targets, and draws a fullscreen composite triangle.
- `RtFrameStats` writes CSV rows under `<gameDir>/rt-frame-stats/<name>.csv`, reads GC MXBeans, and logs hitch summaries.
- `RtHdr` calls `vkGetPhysicalDeviceSurfaceFormatsKHR` and `vkSetHdrMetadataEXT`.
- `RtOpenExrWriter` creates parent directories and writes/truncates uncompressed EXR files.

## Verification

- Run: `./gradlew test`
