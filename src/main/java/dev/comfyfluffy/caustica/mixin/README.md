# Minecraft and Vulkan Mixins

## Overview

This package contains Mixin classes and accessors targeting Minecraft client rendering, resource reload, screenshot, model/particle/atlas extraction, video settings UI, and Vulkan device/swapchain lifecycle to integrate Caustica's ray tracing, HDR, Reflex, and overlay pipelines.

## Interface

- **Render and UI lifecycle mixins**: `GameRendererMixin` (hooks `render`, `renderLevel`, `renderItemInHand`, `FeatureRenderDispatcher.renderAllFeatures`, `FogRenderer.endFrame`, `ProjectionMatrixBuffer.getBuffer`, `RenderSystem.setProjectionMatrix`, `GuiRenderer.render`), `GuiRendererMixin` (`@ModifyExpressionValue` on `GameRenderer.mainRenderTarget()`), `LevelRendererMixin` (cancels vanilla level render when RT active), `MinecraftMixin` (`close`, `runTick`, `renderFrame`), `MinecraftReloadMixin` (`reloadResourcePacks`), `VideoSettingsScreenMixin` (filters quality options and adds Caustica/Ray Tracing options), `ScreenshotMixin` (intercepts `grab` for paired EXR export), `GlxMixin` (`_initGlfw` Wayland platform selection on Linux).
- **Scene extraction mixins and accessors**: `BlockModelRenderStateMixin` (`caustica$containedBlock`, `caustica$setContainedBlock`, captures RT block-model submissions), `BlockModelResolverMixin` (records `BlockState` on `BlockModelRenderState`), `LevelExtractorMixin` (hooks `blockChanged`, `setBlocksDirty`), `ModelPartAccessor` (`cubes`, `children`), `ParticleEngineAccessor` (`particles` map), `ParticleGroupAccessor` (`particles` queue), `RenderSetupAccessor` (`textures`, `pipeline`), `RenderTypeAccessor` (`state`), `OptionsSubScreenAccessor` (`list`), `SpriteContentsAccessor` (`originalImage`), `TextureAtlasAccessor` (`sprites`).
- **Vulkan backend mixins and accessors**: `VulkanInstanceMixin` (adds `VK_EXT_swapchain_colorspace` when available), `VulkanBackendMixin` (device extensions/features, NVIDIA checkpoint preference, RT probe, compute queue reservation, NV diagnostics config), `VulkanGpuSurfaceMixin` (HDR PQ format selection, swapchain configure, Reflex latency/present chaining, HDR/SDR-to-PQ present, generated frame extra presents), `VulkanUtilsMixin` (device-lost reporting), `CommandEncoderAccessor` (`backend`), `GpuDeviceAccessor` (`backend`), `VulkanGpuTextureAccessor` (`vkImage`).

## Invariants

- `BlockModelRenderStateMixin`: resets `caustica$containedState` to `null` on `clear`; captures only when `caustica$containedState != null` and `SubmitNodeCollector` is `RtEntityCollector`, selecting `transformation` or `specialRendererTransformation` and cancelling vanilla submit.
- `GameRendererMixin`: `RtUiOverlay.beginFrame` and `RtComposite.INSTANCE.beginFrame` run at `render` HEAD; Reflex `RENDERSUBMIT_START` runs only when `RtReflex.enabled()`, `appliedSwapchain() != 0`, and device backend is `VulkanDevice`; UI output redirects apply only when `RtUiOverlay.enabled()` and are always cleared in `finally`; projection capture runs only when `VanillaRenderController.rtRuntimeWorkRequested()` is true; `RtComposite.INSTANCE.finishGraphicsUse()` always runs in `finally` after world scale ends and `RtWorldOverlay.compositeIntoUiOverlay`; `captureFgHudless` runs before `RtUiOverlay.compositeIfUsed`.
- `GlxMixin`: selects Wayland only on Linux when GLFW supports Wayland and `WAYLAND_DISPLAY` or `XDG_SESSION_TYPE=wayland` indicates a Wayland session.
- `GuiRendererMixin`: redirects GUI draw to `RtUiOverlay.beginAndRedirect` only when original `RenderTarget` is non-null and `RtUiOverlay.enabled()`.
- `LevelExtractorMixin`: hooks `blockChanged` and `setBlocksDirty` only (deliberately omits `setSectionDirty` so lighting-only invalidations do not mark RT blocks dirty).
- `LevelRendererMixin`: invokes player compiled-section callback only when `rtRuntimeWorkRequested()`, callback non-null, and `RtTerrain.isSectionReady(cameraState.blockPos)`; cancels vanilla level render only if `shouldCancelLevelRenderer` returns true, and calls `VanillaRainFallback.capture` and `markWorldSkipped` when cancelling.
- `MinecraftMixin`: Reflex sleep and simulation markers are no-ops unless `caustica$reflexDevice()` is non-null (requires `RtReflex.enabled()` and `VulkanDevice` backend) and `appliedSwapchain() != 0`.
- `ScreenshotMixin`: intercepts only auto-named captures (`forceName == null`), `downscaleFactor == 1`, and `EXR_ENABLED`; nested re-entry with non-null `pairedPngName` bypasses the hook.
- `VideoSettingsScreenMixin`: hides vanilla ambient occlusion/entity shadow options only when `CausticaConfig.Rt.ENABLED.value()` is true; always adds Caustica section/settings button, and adds Ray Tracing header/`RtVideoOptions` only when RT is enabled; skips config save when `CausticaConfig.hasLoadFailure()`.
- `VulkanBackendMixin`: prefers `VK_NV_device_diagnostic_checkpoints` over `VK_AMD_buffer_marker` on NVIDIA when supported; adds only supported device extensions and SDK shader features; enables bringup/fault/HDR extensions before mutating create args.
- `VulkanGpuSurfaceMixin`: selects PQ only when `HDR.ENABLED` and an `HDR10_ST2084` format exists, always updating `swapchainPqAvailable`/`swapchainPqActive`; chains `VkSwapchainLatencyCreateInfoNV` only when `RtDeviceBringup.reflexEnabled()`; Reflex markers/present IDs and `VkPresentIdKHR` apply only when `RtReflex.enabled()` and swapchain matches `appliedSwapchain()`; HDR present cancels vanilla `blitFromTexture`; generated-frame presents run at `blitFromTexture` TAIL only on SDR path when `RtFramePresenter` is active.

## Side Effects

- Hooks route rendering through `RtComposite`, `RtUiOverlay`, `RtWorldOverlay`, `WorldRenderScaler`, `RtTerrain`, `VanillaRenderController`, `VanillaRainFallback`, `RtReflex`, `RtFramePresenter`, `RtHdr`, `RtDeviceBringup`, and `VulkanDiagnostics`.
- `GameRendererMixin` calls `RtComposite.INSTANCE.captureFrame`, `captureFgHudless`, `beginFrame`, `endFrame`, `finishGraphicsUse`, and `RtUiOverlay` redirect/composite calls.
- `MinecraftMixin` calls `RtUiOverlay.destroy` on `close` and `RtReflex.INSTANCE.sleep`/`marker` on `runTick`/`renderFrame`; `MinecraftReloadMixin` calls `RtComposite.INSTANCE.onResourceReloadStart`.
- `LevelExtractorMixin` calls `RtTerrain.markBlocksDirty`; `LevelRendererMixin` runs compiled-section callbacks and marks player section ready.
- `ScreenshotMixin` calls `RtScreenshotExporter.exportPaired` and re-enters `Screenshot.grab` before cancelling.
- `VideoSettingsScreenMixin` mutates `OptionsList` and calls `CausticaConfig.save()`; `VulkanGpuSurfaceMixin` mutates swapchain format/color-space state, config PQ flags, swapchain/present `pNext` structs, applies HDR mastering metadata, and calls `vkCreateSwapchainKHR`/`vkQueuePresentKHR`.
- `VulkanInstanceMixin`/`VulkanBackendMixin` mutate Vulkan extension/feature collections, call `VulkanDiagnostics.probe`, `RtDeviceBringup.probe`/`reserveComputeQueue`, and log diagnostics.

## Verification

- Run: `./gradlew test`
