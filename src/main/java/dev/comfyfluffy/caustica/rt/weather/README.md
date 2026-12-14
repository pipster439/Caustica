# Weather and Precipitation System

## Overview

This package computes deterministic and smoothed weather parameters, maintains a ring-buffered GPU rain heightmap, and provides a vanilla precipitation fallback renderer over the RT composite target.

## Interface

- `WeatherState`: Immutable record containing cloud, fog, precipitation, thunder, storm, and anchor parameters plus nested `Rain` record `(realisticRainEnabled, wetnessEnabled, intensity, wetness, puddleCoverage, time, previousTime, density, speed, streakLength, splashStrength, splashRadius, maxDistance, wetnessStrength, wetnessRoughness, puddleRippleStrength)`. Accessors include `rainIntensity()`, `wetness()`, `puddleCoverage()`, `rainTime()`, `previousRainTime()`, `realisticRainEnabled()`, `rainWetnessEnabled()`, `rainActive()`, `wetnessActive()`, and individual rain tuning getters.
- `WeatherSystem`: Static weather evaluator with `sample(@Nullable ClientLevel, double camX, double camY, double camZ, float partialTick)`, `compute(String mode, float vanillaRain, float vanillaThunder, boolean snowBiome, long worldTicks, long dimensionSeed, double camX, double camY, double camZ, int seaLevel, Tuning)`, `stepWetness(...)`, and record `Tuning` (40 validated config parameters with `Tuning.fromConfig()` and `Tuning.defaults()`).
- `RtRainHeightmap`: Singleton (`INSTANCE`) host-visible storage buffer publisher (`SIZE=256`, `HALF=128`, `SNAP_BLOCKS=16`, `NO_HEIGHT=Integer.MAX_VALUE`, `RING=4`, `REFRESH_TICKS=20L`, `CHUNK_COLUMNS=18`) exposing `markDirty()`, `ensure(RtContext, ClientLevel, double cameraX, double cameraZ, int rebaseX, int rebaseZ, GraphicsUseWaiter, GraphicsUse)`, and `destroy()`.
- `VanillaRainFallback`: Vanilla precipitation render bridge with static `capture(CameraRenderState, Matrix4fc modelViewMatrix, GpuBufferSlice terrainFog, WeatherRenderState)`, `renderAfterComposite(RenderTarget main)`, and `discard()`.

## Invariants

- `WeatherState` compact constructor sanitizes all floats: coverage/density/precipitation/thunder/sunTransmittance/highCloud*/storm* clamped to `[0,1]`; `cloudThickness` `[16,256]`; `cloudDetailScale`/`highCloudDetailScale` `[0.25,4]`; `cloudSteps` `[8,64]`; `cloudLightSteps` `[0,16]`; `fogDensity`/`fogFalloff` `[0,0.1]`; `fogMaxDistance` `[32,2048]`; `highCloudThickness` `[8,128]`; `animationSeconds >= 0`; non-finite floats fall back to `0` or min; `rain` must be non-null.
- `WeatherState` wraps `anchorX`/`anchorZ` into `[0, ANCHOR_PERIOD=4096)` (non-finite → 0, 4096 → 0), and keeps high cloud base `>= cloudBaseRelative + cloudThickness + MIN_CLOUD_DECK_GAP (2.0f)` when both decks are active.
- Cloud/fog layer heights are camera-relative; wind is in blocks/second; fog density/falloff are per block.
- `WeatherState.Rain` forces `intensity=0` if `!realisticRainEnabled`, `wetness=0`/`puddleCoverage=0` if `!wetnessEnabled`, enforces `puddleCoverage <= wetness`, `time >= 0`, finite `0 <= previousTime <= time`, and clamps density `[0,2]`, speed `[4,64]`, streakLength `[0.1,8]`, splashStrength `[0,1]`, splashRadius `[0.05,1]`, maxDistance `[8,128]`, wetnessStrength `[0,1]`, wetnessRoughness `[0.05,1]`, puddleRippleStrength `[0,1]`.
- `WeatherSystem` modes are `off`, `vanilla`, `dynamic`, `manual`; null or unrecognized modes normalize to `vanilla`. Dynamic mode combines a deterministic cycle (`DYNAMIC_PERIOD_TICKS=96_000L` and dimension seed) with `max(cycle, vanilla)` for rain/thunder and enforces `rain >= thunder`.
- `WeatherSystem.sample` is synchronized; resets smoothing state on null level, first sample, dimension change, or negative `dtSeconds` (snapping rain/thunder and zeroing `smoothedWetness`). On render stalls `> 1.0s`, rain/thunder snap to targets while `dtSeconds` is clamped to `MAX_SAMPLE_DELTA_SECONDS (0.25f)` for wetness; snowing zeroes `smoothedWetness`.
- `WeatherSystem` advances `previousRainTime` only when `rainTimeValid && rainTime >= lastRainTime && rainTime - lastRainTime <= 0.25f`.
- `WeatherSystem.stepWetness` advances linearly by at most `dtSeconds / duration` toward target (`buildSeconds` rising, `drySeconds` falling), clamped to `[0,1]`; instant when duration `<= 1e-4`.
- High clouds require `cloudsEnabled && highCloudsEnabled`; snow zeroes effective rain-streak intensity and wetness while `WeatherState.precipitation()` and `WeatherState.snow()` stay non-zero so the post-DLSS composite can render snow particles and surface accumulation; wind uses compass convention (0° = -Z north, 90° = +X east, clockwise).
- `RtRainHeightmap` grid is 256×256 centered on camera block coordinates snapped to 16-block cells; cells store `MOTION_BLOCKING` first open Y or `NO_HEIGHT` for unloaded chunks (failing open).
- `RtRainHeightmap` cycles 4 host-visible slots so camera-cell changes or edits never drain the device or mutate in-flight references; republishes when dirty, camera snap cell changes, or every `REFRESH_TICKS` (20 game ticks). `ensure` returns `null` when `level == null`, awaits `slot.use` before reuse, and marks `slot.use` with `graphicsUse`.
- `VanillaRainFallback.capture` only captures when `CausticaConfig.Rt.Weather.REALISTIC_RAIN` is false and inputs are non-null. `renderAfterComposite` clears `captured` at entry so it renders at most once, restores RenderSystem projection/fog/model-view state in `finally`, copies RT guide depth via `RtComposite.INSTANCE.copyGuideDepthTo(main)` (or clears depth to 0.0 if unavailable), and suppresses HDR presentation only when vanilla weather columns are submitted.

## Side Effects

- `RtRainHeightmap` lazily allocates host-visible storage buffers (`SIZE * SIZE * Integer.BYTES`) via `ctx.createBuffer`, reads `ClientLevel.hasChunk`/`getHeight(Heightmap.Types.MOTION_BLOCKING, ...)`, writes mapped ints via `MemoryUtil.memIntBuffer`, flushes the buffer, blocks on `waiter.await`, marks `graphicsUse`, and destroys slot buffers in `destroy()`.
- `WeatherSystem.sample` reads `CausticaConfig.Rt.Weather.*` via `Tuning.fromConfig()`, client level state, and `System.nanoTime()`, mutating static smoothing state.
- `VanillaRainFallback.capture` mutates static capture fields; `renderAfterComposite` mutates and restores RenderSystem state, calls `RtComposite.INSTANCE.copyGuideDepthTo`, optionally clears main depth via command encoder, invokes `levelRenderer.weatherEffectRenderer().render(...)`, and calls `RtComposite.INSTANCE.suppressHdrPresentForVanillaRain()`.
- `VanillaRainFallback.discard` clears the static `captured` flag.

## Verification

- Run: `./gradlew test`
