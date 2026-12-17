# Caustica Core Package

## Overview

This package defines the Fabric mod entrypoint (`CausticaMod`) and the layered TOML/Java configuration system (`CausticaConfig`) governing ray tracing, HDR, DLSS/NGX, weather, exposure, overlays, diagnostics, and NGX paths. It also hosts the top-level client, mixin, NGX, and ray tracing subsystems.

## Interface

- `CausticaMod`: `ModInitializer` exposing `MOD_ID = "caustica"`, `LOGGER`, and `onInitialize()`.
- `CausticaConfig`: Static configuration facade exposing `settings()`, `configPath()`, `hasLoadFailure()`, `reloadFromSystemProperties()`, `ensureRegistered()`, `saveIfMissing()`, `save()`, `reload()`, and package-private `reload(Path)`, `loadFile(Path)`, `hasTypeError(CommentedConfig)`, `resetLoadFailureForTests()`.
- `CausticaConfig` setting types: `RuntimeSetting<T>`, `BooleanSetting`, `IntSetting`, `FloatSetting`, `StringSetting`, `OptionalStringSetting`.
- `CausticaConfig` namespaces: nested `Rt` (`ENABLED`, `WORKER_THREADS`, `Composite`, `Terrain`, `Weather`, `Lights`, `Omm`, `Entities` with `maxEntities()`/`entityListCapacity()`/`entityMapCapacity()`, `EntityTextures`, `Overlay`, `DlssRr` with `QUALITY_STEPS`, `Fg`, `Reflex`, `Exposure` with `minEv()`/`maxEv()`/`curve()`/`clampScale(float)`, `Tonemap`, `FrameStats`, `Screenshots`, `Diagnostics`, `Hdr` with `setSwapchainPqAvailable`/`setSwapchainPqActive`/`swapchainPqAvailable`/`swapchainPqActive`/`enabled`/`uiNits`/`PEAK_NITS_STEPS`) and `Ngx` (`PATH`).
- Subdirectories:
  - [client](./client/README.md): Fabric client initializer, settings/video UI, jitter, render controller, screenshot exporter, visual test driver, world render scaler.
  - [mixin](./mixin/README.md): Minecraft rendering/UI/extraction mixins and Vulkan backend/surface/instance mixins and accessors.
  - [ngx](./ngx/README.md): FFM bindings and runtime manager for NVIDIA NGX (DLSS/DLSSD/DLSSG).
  - [rt](./rt/README.md): Ray tracing engine, Vulkan context/device bringup, acceleration structures, materials, entities, terrain, weather, lighting, pipelines, overlays, and diagnostics.

## Invariants

- Each setting resolves in precedence order: `-Dcaustica.*` system property > TOML value in `config/caustica.toml` > hardcoded default, using flat dotted system property keys.
- `hasLoadFailure()` returns true if `CONFIG_LOAD_FAILED` is set or the active file has a marked type error; `saveIfMissing()` writes defaults only when no load failure and file did not exist at startup.
- `save()` is synchronized on `CausticaConfig.class`, persists comments and all registered settings via `FILE.save()`, clears type errors, and resets `CONFIG_LOAD_FAILED`.
- `reload()` is synchronized, stages all settings into `PendingSetting` before committing, and rejects the entire file on load exception or type error without mutating live values.
- File value lookup enforces strict Java types (`Boolean`, `Number`, `String`) and table structure along dotted paths, tracking bad configs by identity in `TYPE_ERRORS` (`WeakReference<CommentedConfig>`).
- `FloatSetting.outputTransform` is the inverse of `inputTransform`, `writeToFile` uses shortest `Float.toString()`, and `valueClamp` is idempotent.
- `Weather.sanitizeMode` accepts `off`, `dynamic`, `manual`, else `vanilla`; `Exposure.sanitizeMode` accepts `auto`, `manual`, else `auto`.
- `DlssRr.QUALITY_STEPS` is `List.of(3, 0, 1, 2, 5)` (excluding 4); `Hdr.PEAK_NITS_STEPS` is `List.of(500, 1000, 2000, 4000)`; `Hdr.enabled()` requires both `SWAPCHAIN_PQ_ACTIVE` and `ENABLED`.
- `Entities.maxEntities()` sums ordinary entities, block entities, and particles via `Math.addExact`; list/map capacities clamp to at least 16; `Exposure.clampScale` clamps to `[1.0e-8f, 1.0e8f]`; `Lights.RIS_CANDIDATES` defaults to `16` (clamped `[0, 32]`); `Exposure.UNDERWATER_NIGHT_EV_BIAS` defaults to `0.5f` (paired with `UNDERWATER_EV_BIAS = -1.0f`, `NIGHT_EV_BIAS = 0.5f`, all clamped `[-4.0f, 4.0f]`); default worker threads is `clamp(availableProcessors() / 2, 1, 4)`.
- `OptionalStringSetting.writeToFile` removes the TOML key when value is null.
- `CausticaMod.onInitialize` registers all settings and writes default config only when missing.

## Side Effects

- `CausticaConfig` resolves `config/caustica.toml` via `FabricLoader` (fallback `config/caustica.toml`) at static initialization and loads it into `STARTUP_FILE`/`FILE` using NightConfig TOML (`FileNotFoundAction.CREATE_EMPTY`, preserving insertion order).
- `save()`, `saveIfMissing()`, and `reload()` read/write `config/caustica.toml` on disk, close prior config instances, and log via SLF4J logger `"Caustica"`.
- Setting construction appends to global `SETTINGS`; `reloadFromSystemProperties()` mutates live values from JVM system properties.
- `CausticaMod.onInitialize` triggers config registration and first-run persistence and logs initialization.

## Verification

- Run: `./gradlew test`
