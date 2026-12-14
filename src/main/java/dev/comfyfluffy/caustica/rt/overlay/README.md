# World Overlay Features and Pipelines

## Overview

This package renders world-space overlay elements (glow outlines, entity name tags, and block selection outlines) into a shared mod-owned RGBA8 overlay buffer using Vulkan dynamic rendering, reusable pipelines, descriptor set pools, and a per-frame buffer pool before compositing into the UI overlay.

## Interface

- `RtOverlayFeature`: Public interface defining `prepare(RtContext, RtOverlayFramePool, GraphicsUse, int width, int height)`, `record(VkCommandBuffer, long targetView, int width, int height)`, and `destroy()`.
- `RtOverlayFramePool`: Per-frame host-visible scratch allocator with `acquireVertex`, `acquireIndex`, `endFrame(RtContext, GraphicsUse)`, and `destroy()`.
- `RtOverlayPipelines`: Pipeline and descriptor factory exposing enums `VertexFormat` (`NONE`, `POSITION`, `POSITION_COLOR`, `POSITION_TEX_COLOR`), `Blend` (`NONE`, `ALPHA`, `PREMULTIPLIED_ALPHA`), `Pipeline`, `Spec`, `ReadOnlyImageSet`, `SampledImageSet`, `SampledImageSetPool`, `AccelStructureSet`, factories (`readOnlyImageSet`, `sampledImageSet`, `sampledImageSetPool`, `accelStructureSet`, `createNearestClampSampler`), and package-private `loadModule`.
- `RtWorldOverlay`: Singleton `INSTANCE` (`TARGET_FORMAT`) with `compositeIntoUiOverlay(RenderTarget, GraphicsUse)`, `destroy()`, and package-private recording helpers `beginColorRendering`, `beginMsaaColorRendering`, `endRendering`.
- Feature implementations: package-private `RtBlockOutlineFeature`, `RtGlowOutlineFeature`, and `RtNameTagFeature`, each implementing `RtOverlayFeature`.

## Invariants

- `RtOverlayFeature`: Features run `prepare` before recording (`false` skips recording), draw into `RtWorldOverlay`'s shared mod-owned overlay buffer (`TARGET_FORMAT`, `GENERAL` layout, cleared once per frame to transparent black), composite with `LOAD_OP_LOAD` and `Blend.ALPHA`, and own inter-pass barriers while `RtWorldOverlay` barriers between features. `destroy` must tolerate repeated/never-prepared calls when device is idle.
- `RtOverlayFramePool`: Minimum allocation is 256 bytes (since Vulkan requires buffer size > 0); buffers are valid only for the current frame and are retired via `gpuExecutor().retireAfterGraphics(graphicsUse, ...)` in `endFrame`.
- `RtOverlayPipelines`: Pipelines are cached by GPU state (vertex format, blend, topology, etc.) and target `VK_KHR_dynamic_rendering` with one color attachment, no depth, and dynamic viewport/scissor. Strides are `NONE=0`, `POSITION=12`, `POSITION_COLOR=16`, `POSITION_TEX_COLOR=24`. `Spec.build` throws `IllegalStateException` if `attachmentFormat == 0`.
- `RtOverlayPipelines.Blend`: `ALPHA` uses straight-alpha over blending (`SRC_ALPHA`/`ONE_MINUS_SRC_ALPHA`, alpha `ONE`/`ONE_MINUS_SRC_ALPHA`); repeated layers onto transparent destinations yield premultiplied values, so `PREMULTIPLIED_ALPHA` (`ONE`/`ONE_MINUS_SRC_ALPHA`) is used when reading the shared buffer as a source.
- `RtOverlayPipelines.createGraphics` sets `POLYGON_MODE_FILL`, `CULL_MODE_NONE`, `FRONT_FACE_COUNTER_CLOCKWISE`, `lineWidth=1.0f`, and all color write masks; line topologies add `VK_DYNAMIC_STATE_LINE_WIDTH` (callers must clamp to device max).
- `ReadOnlyImageSet`/`SampledImageSet` bind image views in `VK_IMAGE_LAYOUT_GENERAL` and no-op when already bound to the same view; `SampledImageSetPool` allocates each distinct view once and never mutates it afterward. `AccelStructureSet` uses a 4-slot ring (`RING=4`), awaits `graphicsUseWaiter().await(slotUse)` before updating TLAS, and marks `slotUse`.
- `RtWorldOverlay`: `TARGET_FORMAT` is `VK_FORMAT_R8G8B8A8_UNORM`; `compositeIntoUiOverlay` skips if `graphicsUse == null`, failed, main/color texture null, `!RtUiOverlay.enabled()`, or no `RtContext`; runs features in order (`RtGlowOutlineFeature`, `RtNameTagFeature`, `RtBlockOutlineFeature`); skips recording if none are ready or UI overlay target view is 0; latches `failed=true` on any `Throwable` and always calls `framePool.endFrame` in `finally`. Uses `Blend.PREMULTIPLIED_ALPHA` for the final composite into `RtUiOverlay`. `beginMsaaColorRendering` clears MSAA view and resolves via `VK_RESOLVE_MODE_AVERAGE_BIT`.
- `RtBlockOutlineFeature`: 96-byte push constants (`viewProj` 0..63, `camOffset` 64..75 padded, `color` 80..95) with `rgba(0,0,0,102/255)` outline; skips when `BLOCK_OUTLINE_ENABLED` false, missing terrain/TLAS, HUD hidden, null outline state, game mode disallows (`shouldRenderForGameMode`), or zero vertices; scales line width by `height / REFERENCE_HEIGHT` clamped to `maxLineWidth()` when `wideLinesEnabled()`. Uses MSAA mask pass (line list) resolving to storage mask image, memory barrier, then full-screen composite.
- `RtGlowOutlineFeature`: 96-byte push constants and `VK_FORMAT_R8G8B8A8_UNORM` mask; skips when `RtEntities.glowEnabled()` is false or batches empty; merges all glow batch vertices/indices into one VBO/IBO, draws per-entity indexed with unpacked ARGB color into mask image, barriers, then composites.
- `RtNameTagFeature`: 80-byte vertex-only push constants (`viewProj` + `camOffset`); 24-byte `POSITION_TEX_COLOR` stride; caps font-atlas pages at `MAX_ATLAS_PAGES=16`; text color `0x80FFFFFF`, background `0x40000000`; each tag pose is `translate * rotate(cameraOrientation) * scale(NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE)` centered by `-font.width(text)/2`; emits two triangles per 4-vertex quad on `setUv2`; caches per-page descriptor sets in `pageSets`.

## Side Effects

- `RtOverlayFramePool` creates host-visible `RtBuffer`s via `RtContext.createBuffer`, retires them via `ctx.gpuExecutor().retireAfterGraphics`, and destroys unpublished buffers in `destroy`.
- `RtOverlayPipelines` creates/destroys Vulkan shader modules (loaded from `/caustica/shaders/pipelines/`), pipeline layouts, pipelines, descriptor set layouts/pools/sets, samplers, and debug labels; `AccelStructureSet.bind` blocks on `graphicsUseWaiter` and marks `slotUse`.
- `RtWorldOverlay` creates/resizes/destroys `overlayImage` storage image, records dynamic-rendering passes/barriers/composite draws into a transient command buffer, submits via `RenderSystem.getDevice().createCommandEncoder().execute(cmd)`, calls `RtUiOverlay.beginCompositeLayer(main)`, and logs warnings/errors.
- Feature implementations (`RtBlockOutlineFeature`, `RtGlowOutlineFeature`, `RtNameTagFeature`) allocate/flush vertex/index buffers from `RtOverlayFramePool`, lazily create/destroy Vulkan pipelines/descriptor sets/samplers/MSAA+mask images, read `RtEntities` batches and `RtComposite` view-projection/TLAS handles, and call Minecraft `Font.prepareText`/`TextRenderable.render` for name tags.

## Verification

- Run: `./gradlew test`
