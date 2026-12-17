# Client Integration and UI

## Overview

This package initializes the client-side Fabric entrypoint, binds key mappings and settings screens to `CausticaConfig`, manages per-frame jitter and world-render scaling, arbitrates between RT and vanilla rendering, exports paired EXR/PNG screenshots, adds exposure debug HUD data, and provides an opt-in visual test driver.

## Interface

- `CausticaClient`: `ClientModInitializer` (`onInitializeClient()`) registering tick handlers, callbacks, key mappings, and RT lifecycle.
- `CausticaJitter`: Singleton `INSTANCE` with `prepare(int renderWidth, int renderHeight, int displayWidth)`, `jitterPixelsX()`, `jitterPixelsY()`.
- `CausticaKeyMappings`: Registers `OPEN_SETTINGS` key mapping (default `KEY_F6`, category `caustica:settings`, translation `key.caustica.open_settings`), `register()`, and `handleClientTick(Minecraft)`.
- `CausticaSettingsScreen`: Extends `OptionsSubScreen`; constructor `(Screen lastScreen, Options options)`; overrides `addOptions()` and `addFooter()`; package-private `percentLabel(int)`.
- `RtExposureDebugEntry`: Implements `DebugScreenEntry` registered under `caustica:rt_exposure`; exposes `ID`, `display(...)`, and `isAllowed(boolean)`.
- `RtScreenshotExporter`: Static `exportPaired(File workDir, Consumer<Component> callback)` for residual-exposure EXR + paired PNG export.
- `RtVideoOptions`: Static `runtimeOptions()` returning `OptionInstance<?>[]` for the Ray Tracing video settings section.
- `VanillaRenderController`: Singleton `INSTANCE` with `beginFrame(RenderTarget)`, `markProjectionCaptured()`, `shouldCancelLevelRenderer(boolean)`, `markRtPlayerSectionReady()`, `markWorldSkipped()`, `wasWorldSkippedThisFrame()`, `shouldCompositeRt()`, `markRtCompositeResult(boolean)`, `markMissedBeforeHandSeam()`, and static `rtRuntimeWorkRequested()`.
- `VisualTestDriver`: Opt-in scenario runner gated by system property `caustica.visualTest`, exposing `enabled()` and `register()`.
- `WorldRenderScaler`: Singleton `INSTANCE` with `begin(RenderTarget)`, `end(RenderTarget)`, `endSafetyNet(RenderTarget)`, `destroy()`.

## Invariants

- `CausticaClient.onInitializeClient`: RT initialization is one-shot and gated on `VanillaRenderController.rtRuntimeWorkRequested()` and `RtDeviceBringup.rtRequested()`; `rtInitDone` flips true only when `RtContext.get()` returns non-null; when RT work is no longer requested and `rtInitDone` is true, `shutdownRt()` runs on tick. Once initialized, each tick calls `RtFrameStats.FRAME.beginIfInactive()`, `RtComposite.INSTANCE.ensureResourcesReady(ctx)`, and `RtTerrain.update(ctx)` (plus `RtDlssFg.probeAvailabilityOnce` when enabled). Resource invalidation requests full `RtTerrain` clear, exposure history reset, and failure latch reset; `CLIENT_STOPPING` invokes `shutdownRt()`.
- `CausticaClient.shutdownRt`: Destroys `WorldRenderScaler` and `RtUiOverlay` unconditionally; when `rtInitDone`, shuts down `RtTerrain`, `RtWorkerPool`, `RtEntities`, `RtComposite`, `RtEntityTextures`, `RtBlockMaterials`, `RtDlssFg`, `RtFramePresenter`, `RtReflex`, `NgxRuntime`, and `ctx.destroy()`, then resets `rtInitDone`.
- `CausticaJitter.prepare`: Advances `frameIndex` each frame and uses `(frameIndex++ % phaseCount) + 1` so Halton(0) is never used; `phaseCount = max(32, ceil(8 * (displayWidth / max(1, renderWidth))^2))`; offsets are Halton(2,3) values centered by `-0.5f` in render-pixel space and must be prepared once per frame before level projection.
- `CausticaSettingsScreen`: Widgets write directly to live `CausticaConfig` settings; Save persists `caustica.toml`; Reload replaces live values from disk and rebuilds the screen (keeping live values and setting status on failure). Footer reserves height 60 for status and Save/Reload/Done buttons. Weather mode restricts to `off`/`vanilla`/`dynamic`/`manual` (unknown falls back to `vanilla`). Float options map to integer slider steps via `unitsPerStep` or `/100.0f`.
- `RtExposureDebugEntry.display`: Emits nothing when `composite.hasFailed()`, exposure is not `ready()`, or `debugSummaryLine()` is null; `isAllowed` returns false when reduced debug info is active.
- `RtScreenshotExporter.exportPaired`: Writes under `workDir/screenshots`; derives paired PNG name by replacing `.exr` with `.png`; reserves timestamped base name with optional `_N` suffix only when neither `.exr` nor `.png` exists; on exception logs warning, invokes callback with red error, and returns null.
- `RtVideoOptions.runtimeOptions`: Binds options directly to `CausticaConfig` settings; HDR options (`hdrEnabled`, `hdrUiBrightness`, `hdrPeak`) are omitted unless `CausticaConfig.Rt.Hdr.swapchainPqAvailable()` is true; `debugView` is appended last; `hdrEnabled` invalidates surface configuration only on actual value change. Ranges: `manualEv` `[-150,150]` tenths, `gamma` `[50,150]` hundredths, `spp` `[1,8]`, `maxBounces` `[2,8]`, `dynamicLightBrightness` `[0,400]` hundredths, `hdrUiBrightness` `[80,500]` nits, `debugView` `0..9`.
- `VanillaRenderController`: `beginFrame` resets per-frame flags and sets `rtActive = RtComposite.enabled()`. `baseReady` is false if failure is latched, `RtComposite.hasFailed()`, `!RtComposite.enabled()`, missing `RtContext`/`RtTerrain`, vanilla fallback required, or null main color/depth textures. `shouldCancelLevelRenderer` requires `rtActive && frameStarted && baseReady && projectionCaptured`. Failure latches on missed composite after `worldSkipped` or missed before-hand seam.
- `VisualTestDriver`: Dormant unless `caustica.visualTest` system property is non-blank; waits 80 ticks after level load, runs one step per tick, supports acceptance scenarios including `regression-suite` (41 shots + 6 consecutive in-game burst sequences `burst-<scenario>-<seg>-f%03d.png` covering core emitter/cabin/rain/water/entity scenes plus extreme boundaries: 2×2 narrow skylight oblique godrays, indoor placed glowstone/lantern close halo, outdoor gap godrays, rapid mouse-whip disocclusion, 5-angle overhang rain + continuous micro-tilt/pan sweep, 45° corner grazing, floating-platform overlook lit + `DEBUG_VIEW=6`, ±128 rain heightmap edge panorama, spectator half-waterline look-down/look-up, and dark-to-sunrise exposure sweep), `visual-polish-accept`, `round2-accept`, `round3-accept`, `labpbr-accept` (10 shots covering dry/wet SPBR LabPBR panels plus `DEBUG_VIEW = 1/4/6` normal/roughness/specular guides), `dynamic-shadow`, `dynamic-close`, `underwater-exposure`, `terrain-lod`, `rain`, and `rain-ab`, captures `%02d-%s-%s.png`, and calls `client.stop()` when finished or failed.
- `WorldRenderScaler`: `begin` opens `rtWindowOpen` only if `shouldCompositeRt()`; `end` composites at most once (clearing `rtWindowOpen` first), skips compositing if world was skipped (`markMissedBeforeHandSeam`), renders `VanillaRainFallback.renderAfterComposite` on success or `discard()` on failure, and always marks result via `markRtCompositeResult`.

## Side Effects

- `CausticaClient` registers Fabric tick callbacks, invalidation/stop callbacks, key mappings, and conditionally `VisualTestDriver`; allocates and tears down RT/Vulkan subsystems and `NgxRuntime`.
- `CausticaKeyMappings` registers key mappings and `TitleScreen`/tick screen-open handlers (F6 opens `CausticaSettingsScreen`).
- `CausticaSettingsScreen` mutates live `CausticaConfig` values and writes/reloads `caustica.toml` via `CausticaConfig.save()`/load.
- `RtExposureDebugEntry` registers itself with `DebugScreenEntries` at class init and appends lines to `DebugScreenDisplayer`.
- `RtScreenshotExporter` creates `screenshots/` directories, triggers residual-exposure EXR export via `RtComposite`, logs, and invokes the caller callback.
- `RtVideoOptions` listeners mutate `CausticaConfig` values and call `Minecraft.getInstance().invalidateSurfaceConfiguration()` for HDR toggle changes.
- `VisualTestDriver` mutates `CausticaConfig`, sends slash commands, toggles HUD, captures screenshots, logs, and stops the client.
- `WorldRenderScaler` invokes `RtComposite.INSTANCE.composite`, `VanillaRainFallback`, and updates `VanillaRenderController` state.

## Verification

- Run: `./gradlew test`
