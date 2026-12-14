# Caustica

Caustica is an experimental ray-traced renderer for Minecraft 26.2's Vulkan backend.
It replaces the vanilla world view with hardware ray tracing and NVIDIA DLSS
features while keeping Minecraft's familiar UI and gameplay intact.

Caustica is early software. Expect bugs, missing visual cases, and frequent
changes while the renderer is being built.

![Caustica ray-traced Minecraft scene](docs/gallery/2026-07-09_21.25.14.jpg)

## Links

- [Discord](https://discord.gg/SeWCjyKu2)
- [Modrinth](https://modrinth.com/mod/caustica)
- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/caustica/preview)
- [Gallery](docs/gallery.md)

## Features

- Vulkan hardware path-traced world rendering
- DLSS Ray Reconstruction support
- DLSS Frame Generation support (experimental)
- HDR output
- Dynamic entity rendering in the ray-traced scene
- LabPBR-style material support
- OMM (Opacity Micro-Map) + SER (Shader Execution Reordering) optimizations

## Requirements

- **Vulkan graphics backend enabled**
- A GPU and driver with Vulkan ray tracing support
- NVIDIA RTX GPU and supported driver for DLSS features
- HDR-capable display and OS HDR mode for HDR output
- On Linux, an HDR-capable Wayland compositor and a native Wayland session for HDR output
- Install LabPBR resource pack like [SPBR](https://modrinth.com/resourcepack/spbr) for better visuals

## Installation

1. Install Fabric Loader for Minecraft `26.2`.
2. Install Fabric API.
3. Put the Caustica jar in your Minecraft `mods` folder.
4. Launch the game with the Vulkan graphics backend.
5. Open Video Settings to adjust Caustica's renderer options.

## Usage Notes

- Caustica is client-side only.
- DLSS Ray Reconstruction and Frame Generation require supported NVIDIA
  hardware and drivers.
- On Linux if Minecraft crashes on startup with stack overflow errors, try adding `-Xss2M` to the Java args to increase the stack size.
- Use Java args to improve performance. Minecraft Launcher default:
  `-XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC`
- Frame Generation (DLSS-FG, including 2x/3x/4x Multi Frame Generation on supported RTX 50-series hardware) is experimental; enable it and choose its multiplier from Caustica Settings or the Video Settings screen (or the configuration file).
- HDR output requires an HDR swapchain and a correctly configured HDR display.
- When HDR is enabled on Linux, Caustica selects GLFW's native Wayland backend automatically. X11/XWayland surfaces generally do not expose the required HDR10/PQ format.
- If Minecraft falls back to OpenGL after a crash, re-enable the Vulkan backend
  before using Caustica again.

## Compatibility

Caustica takes over the world renderer, so other mods that heavily modify world
rendering, shader pipelines, post-processing, or the Vulkan backend may conflict.
UI-only mods are more likely to work.

## Status

Caustica is not a finished renderer yet. Current work focuses on visual
correctness, world coverage, stability, and making the SDR/HDR presentation
paths behave consistently.

## License

Caustica's project-owned source code and documentation are licensed under the
GNU Lesser General Public License v3.0 or later. See [LICENSE.md](LICENSE.md),
[COPYING](COPYING), and [COPYING.LESSER](COPYING.LESSER).

Release artifacts may bundle NVIDIA DLSS/NGX SDK components under NVIDIA's own
license terms. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## TODO List

- [ ] Nether/End sky, weather, volumetric fog/clouds
- [ ] NRD + FSR for non-NVIDIA GPUs
- [ ] LOD
- [ ] ReSTIR

## System Overview

Caustica is a client-side Fabric mod for Minecraft `26.2` built on Gradle (Java 25) and Slang shaders compiled to SPIR-V 1.5 at build time. At runtime, Mixins hook Minecraft's render loop and Vulkan backend lifecycle (`VulkanInstanceMixin`, `VulkanBackendMixin`, `VulkanGpuSurfaceMixin`, `GameRendererMixin`, `LevelRendererMixin`, `GuiRendererMixin`) and route rendering through the ray-tracing runtime (`RtComposite`, `RtTerrain`, `RtEntities`, `RtBlockMaterials`, `RtWorldOverlay`, `RtUiOverlay`, `WorldRenderScaler`, `VanillaRainFallback`). The `rt` subsystem drives Vulkan ray tracing, compute post-processing, exposure adaptation, bloom, rain composite, DLSS Ray Reconstruction / Frame Generation, and SDR/HDR presentation, with NVIDIA DLSS calls bridged via Java FFM (`ngx`) to a CMake-built C++ shim (`native/ngx_shim`). Build-time Gradle tasks in `buildSrc` invoke `slangc` reflection over `shaders/` to generate descriptor binding constants (`RtBindings.java`) and Std430 Java data records (`dev.comfyfluffy.caustica.rt.gen`). Developer Python tools under `tools/` bake the ACES 2.0 display LUTs and default look-package LMT (`lmt.bin`) consumed by `RtToneLut` and `RtLookPackage`.

```mermaid
flowchart TD
    Gradle["Gradle Build (buildSrc)"] -->|"generateRtBindings / generateShaderRecords"| Shaders["shaders/ (Slang -> SPIR-V)"]
    Shaders -->|"SPIR-V + reflected Java records"| RT["src/.../rt (RtComposite, pipelines, terrain, entities, weather, overlay)"]
    Tools["tools/ (bake_display_lut.py, inspect_exr.py)"] -->|"CLUT LUTs + lmt.bin"| RT
    Client["src/.../client + mixin"] -->|"frame lifecycle, render arbitration, UI/HDR/Reflex hooks"| RT
    RT -->|"DLSS-SR / DLSS-RR / DLSS-FG FFM calls"| Ngx["src/.../ngx (NgxRuntime, NgxLibrary)"]
    Ngx -->|"C ABI"| Native["native/ngx_shim (ngxshim shared library)"]
    Native -->|"NVIDIA NGX SDK"| DLSS["NVIDIA NGX DLSS / Vulkan Driver"]
    RT -->|"Vulkan RT / Compute / Raster / Present"| GPU["Vulkan Device + Swapchain (SDR / HDR PQ)"]
```

## Local Interface & Invariants

- **`runClient.ps1`**:
  - Invariants: Sets `$ErrorActionPreference = "Stop"`, changes location to `$PSScriptRoot` inside `Push-Location`/`Pop-Location` (always restored in `finally`), stops any running Gradle daemon via `.\gradlew.bat --stop`, sets `$env:JAVA_TOOL_OPTIONS='-Xmx8G -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC'`, and launches `.\gradlew.bat runClient --args="--renderDebugLabels --graphicsBackend VULKAN"`.
  - Side Effects: Stops Gradle daemons, mutates `JAVA_TOOL_OPTIONS` in the invoking process environment, and launches the Fabric client with the Vulkan backend.
- **`profileMinecraft.ps1`**:
  - Parameters: `[int]$TargetPid = 0`, `[string]$RecordingName = "mc"`, `[string]$Settings = "profile"`.
  - Helpers: `Invoke-Jcmd` (wraps `jcmd` and throws on non-zero exit) and `Get-JcmdProcessList` (parses `<pid> <command>` lines from `jcmd`).
  - Invariants: Sets `$ErrorActionPreference = "Stop"`; resolves `jcmd` from `PATH` or `$env:JAVA_HOME\bin\jcmd.exe` and throws if absent; selects JVM by `-TargetPid` or auto-detects a single Minecraft/Fabric JVM (matching `net.fabricmc.devlaunchinjector.Main`, `net.minecraft.client.main.Main`, or `Minecraft` while excluding `Gradle`, `GradleDaemon`, `GradleWrapperMain`, `jdk.jcmd`, `JCmd`, and `JMC`), prompting interactively when multiple candidates exist; starts JFR recording (`JFR.start name=<RecordingName> settings=<Settings> filename=run/jfr/<RecordingName>-<yyyyMMdd-HHmmss>.jfr`), waits for user Enter, and executes `JFR.stop` in `finally` whenever start succeeded (warning instead of throwing if the JVM exited early).
  - Side Effects: Invokes external `jcmd` commands against the target JVM, creates `run/jfr`, writes JFR recording files under `run/jfr/`, and blocks on interactive user input.

## Subdirectories & System Boundaries

- **buildSrc**: [buildSrc/README.md](./buildSrc/README.md) - Custom Gradle `buildSrc` tasks (`GenerateRtBindings`, `GenerateShaderRecords`) reflecting Slang shaders to emit `RtBindings.java` and typed Java shader data records under `dev.comfyfluffy.caustica.rt.gen`.
- **native**: [native/README.md](./native/README.md) - CMake-built native shared-library components loaded via Java FFM; contains `native/ngx_shim` (`ngxshim.cpp`, `CMakeLists.txt`) exposing the flat `extern "C"` NVIDIA NGX DLSS Vulkan ABI for DLSS-SR, DLSS-RR (DLSSD), and DLSS-FG (DLSSG).
- **shaders**: [shaders/README.md](./shaders/README.md) - Slang shader sources (`common/`, `layout/`, and 15 `pipelines/` packages: wavefront ray-tracing `world`, exposure/bloom/display/rain/sky_lut/HDR/SDR/debug/depth-copy compute passes, and raster overlays) compiled to SPIR-V 1.5 and reflected by `buildSrc`.
- **src**: [src/README.md](./src/README.md) - Production Java sources (`src/main/java/dev/comfyfluffy/caustica`) containing the Fabric entrypoint and layered TOML/Java configuration (`CausticaMod`, `CausticaConfig`), client/UI integration (`client/`), Minecraft and Vulkan mixins (`mixin/`), NGX FFM bindings (`ngx/`), and the core Vulkan ray tracing runtime (`rt/`, including `accel/`, `entity/`, `light/dynamic/`, `material/`, `overlay/`, `pipeline/`, `terrain/`, `terrain/lod/`, and `weather/`).
- **tools**: [tools/README.md](./tools/README.md) - Python developer utilities (`bake_display_lut.py`, `inspect_exr.py`, `test_bake_display_lut.py`) that bake ACES 2.0 SDR/HDR display `CLUT` LUTs and the default look-package `lmt.bin`, and inspect header-only Caustica F2 OpenEXR metadata.

## Global Invariants

- **Shader ABI & reflection parity**: GPU structs shared between Slang and Java (`WorldPush`, `WorldPushConstants`, `MaterialHeader`, `ExposureState`, `ExposureHistPush`, `ExposureResolvePush`, `DisplayPush`, `DebugPresentPush`, `BloomPush`, `PushAddr`, `RainPush`) are reflected from `shaders/layout/layout_probe.slang` into generated `dev.comfyfluffy.caustica.rt.gen.*` records and `RtBindings.java`; hand-editing generated sources or changing `Std430DataLayout` field order without updating the probes breaks descriptor/offset contracts.
- **Shader compilation constraints**: All stage files follow `<name>.<stage>.slang` (`rgen`, `rchit`, `rahit`, `rmiss`, `rcall`, `comp`, `vert`, `frag`), compile with `slangc -target spirv -profile spirv_1_5 -matrix-layout-column-major -warnings-as-errors all -warnings-disable 41012 -g`, and validate via `spirv-val --target-env vulkan1.2`; `shaders/pipelines/world/indirect.rgen.slang` is compiled twice (`indirect.rgen.spv` fallback and `indirect_ser.rgen.spv` with `CAUSTICA_ENABLE_EXT_SER`).
- **Color-space pipeline**: World ray transport operates in scene-linear ACEScg (AP1/D60) with scene luminance `1.0 = 1.0 cd/m²` (`RtSceneUnits.NITS_PER_UNIT`); sky, weather, and water tint math run in linear BT.709 and convert once via `bt709ToAcesCg`; display LUTs baked by `tools/bake_display_lut.py` use the `-12..+12` log2 shaper bounds matching `LOG_MIN`/`LOG_MAX` in `exposure_hist` and `exposure_resolve`; HDR presentation converts BT.709 to BT.2020 and PQ (`VK_COLOR_SPACE_HDR10_ST2084_EXT`).
- **Vulkan RT & synchronization**: `RtDeviceBringup` requires all 5 RT extensions and 10 RT features to enable ray tracing; asynchronous compute work and GPU resource retirement are ordered through `RtGpuExecutor` timeline semaphores and `GraphicsUse` tokens (`RtComposite` 6-slot push ring, `RtPipeline` 6-slot descriptor ring, `TlasRing` 4 slots, `RtDynamicLightBuffer` / `RtRainHeightmap` 4-slot rings, `LodTerrain` copy-on-write tables).
- **Thread confinement**: Client level reading, section snapshot creation (`RtSectionSnapshots`), terrain/dynamic-light/rain-heightmap publication, and `RtComposite` frame recording are confined to the render thread; CPU section/entity/LOD tessellation and light-grid builds run on `RtWorkerPool`/ForkJoin workers and publish only on the render thread after generation/epoch validation.
- **Configuration & failure handling**: `CausticaConfig` resolves `-Dcaustica.*` system properties > `config/caustica.toml` > defaults, rejects invalid configs atomically on reload, and never overwrites a config that failed to load (`hasLoadFailure()`); critical GPU/NGX subsystems (`RtComposite`, `RtUiOverlay`, `RtFramePresenter`, `RtDlssRr`, `RtDlssFg`, `NgxRuntime`) latch failure state on `Throwable`/NGX errors rather than crashing the client.
- **VCS & native platform support**: Native NGX binaries are bundled for x64 Windows and x64 Linux (`ngxshim.dll`/`libngxshim.so` plus `nvngx_dlssd`/`nvngx_dlssg`), built by CMake requiring `DLSS_SDK` and `VULKAN_SDK`; HDR output on Linux selects GLFW's native Wayland backend (`GlxMixin`).

## Global Side Effects

- **Filesystem writes**:
  - `config/caustica.toml` (loaded/saved by `CausticaConfig`).
  - `<gameDir>/caustica-ngx` and `<gameDir>/natives/<platform>` (extracted NGX shim and feature binaries by `NgxRuntime`).
  - `<gameDir>/caustica/lod/<dimension>/<chunk>.lod` (far-terrain LOD disk cache written atomically by `LodDiskCodec`/`LodDiskCache`).
  - `<gameDir>/rt-frame-stats/<name>.csv` (`RtFrameStats`), `screenshots/*.exr` and paired `.png` (`RtScreenshotExporter`/`RtOpenExrWriter`), `caustica-device-fault-<timestamp>.bin` (`VulkanDiagnostics`), and `run/jfr/*.jfr` (`profileMinecraft.ps1`).
  - Baked color resources `src/main/resources/caustica/color/luts/*.bin` and `src/main/resources/caustica/color/looks/default/lmt.bin` when running `tools/bake_display_lut.py`.
- **Vulkan / GPU state**: Creates/destroys VMA buffers, images, acceleration structures, opacity micromaps, pipelines, descriptor sets/pools, samplers, timeline semaphores, and swapchain present/HDR metadata state; submits ray tracing, compute, and raster command buffers to the graphics and reserved compute queues; integrates NVIDIA Reflex sleep/markers, DLSS-SR/DLSSD/DLSSG native NGX calls, and swapchain presentation.
- **Minecraft global state**: Mixins mutate Vulkan extension/feature/queue creation parameters, swapchain create/present `pNext` chains, `RenderSystem` output/projection/fog state, `OptionsList`, debug screen entries, and client stop/reload lifecycle hooks.
- **Build outputs**: Gradle generates `build/generated/shaders/caustica/shaders/**/*.spv`, `build/generated/sources/shaderRecords`, `build/generated/sources/rtBindings`, `build/generated/ngx-natives`, and CMake artifacts under `build/native/ngx_shim/<config>`.

## System Verification

- Run JVM test suite: `./gradlew test`
- Compile and validate Slang shaders: `./gradlew compileShaders`
- Regenerate reflected Java bindings and records: `./gradlew generateShaderRecords`, `./gradlew generateRtBindings`
- Run Python tooling tests: `python -m unittest tools.test_bake_display_lut`
- Build native NGX shim (requires `DLSS_SDK` and `VULKAN_SDK`):
  - Configure: `cmake -S native/ngx_shim -B build/cmake/ngx_shim/release -DCMAKE_BUILD_TYPE=Release`
  - Build: `cmake --build build/cmake/ngx_shim/release --config Release`
