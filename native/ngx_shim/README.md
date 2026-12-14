# NGX Shim

## Overview

`native/ngx_shim` is a native C++17 shared library (`ngxshim`) that wraps the NVIDIA NGX DLSS Vulkan SDK static library and C++/macro helper API behind a flat, undecorated `extern "C"` ABI suitable for Java Foreign Function & Memory (FFM) binding. It exposes primitives for Vulkan extension discovery, NGX initialization/shutdown, capability queries, and feature lifecycle/evaluation across DLSS Super Resolution (DLSS-SR), DLSS Ray Reconstruction (DLSS-RR / DLSSD), and DLSS Frame Generation (DLSSG).

Build configuration lives in [CMakeLists.txt](./CMakeLists.txt) and all exported C ABI entry points live in [ngx_shim.cpp](./ngx_shim.cpp).

## Interface

### Files and Build Targets

- [CMakeLists.txt](./CMakeLists.txt): Configures CMake `>= 3.20`, `project(ngxshim LANGUAGES CXX)`, C++17 (`CMAKE_CXX_STANDARD 17`, `CMAKE_CXX_EXTENSIONS OFF`), `SHARED` target `ngxshim` (`OUTPUT_NAME "ngxshim"`), helper `ngxshim_set_artifact_dirs(target)`, and cache variables `NGX_SHIM_OUTPUT_ROOT` (default `${repo}/build/native/ngx_shim`) and `NGX_SHIM_OUTPUT_DIR` (`${NGX_SHIM_OUTPUT_ROOT}/$<LOWER_CASE:$<CONFIG>>`).
- [ngx_shim.cpp](./ngx_shim.cpp): Implements the C ABI shim linking against `nvsdk_ngx_d.lib` (Windows) or `libnvsdk_ngx.a` (Linux) and Vulkan headers from `VULKAN_SDK`.

### Exported `extern "C"` ABI (`NGX_SHIM_EXPORT`)

- `int ngxshim_last_result()` (`ngx_shim.cpp:91`): Returns the last observed `NVSDK_NGX_Result` cast to `int`.
- `int ngxshim_required_extensions(int wantDevice, char* outBuf, int bufLen)` (`ngx_shim.cpp:99`): Queries required Vulkan extensions via `NVSDK_NGX_VULKAN_RequiredExtensions`; writes newline-separated extension names into `outBuf` (null-terminated if `pos < bufLen`), selecting device extensions when `wantDevice != 0` and instance extensions otherwise. Returns the extension count or `-1` on failure.
- `int ngxshim_init(unsigned long long appId, const wchar_t* dataPath, VkInstance instance, VkPhysicalDevice physicalDevice, VkDevice device, void* getInstanceProcAddr, void* getDeviceProcAddr, const wchar_t* featureDllPath)` (`ngx_shim.cpp:135`): Initializes NGX against the live Vulkan device via `NVSDK_NGX_VULKAN_Init_with_ProjectID` (using `kProjectId`, `NVSDK_NGX_ENGINE_TYPE_CUSTOM`, version `"1.0"`, and optional `featureDllPath` in `PathListInfo`), then retrieves the capability parameter block via `NVSDK_NGX_VULKAN_GetCapabilityParameters(&g_capabilityParams)`. Returns `NVSDK_NGX_Result` as `int`.
- `int ngxshim_dlss_available()` (`ngx_shim.cpp:180`): Returns `1` if `NVSDK_NGX_Parameter_SuperSampling_Available` is true on `g_capabilityParams`, else `0`.
- `int ngxshim_query_optimal(unsigned int displayWidth, unsigned int displayHeight, int quality, unsigned int* outRenderWidth, unsigned int* outRenderHeight, float* outSharpness)` (`ngx_shim.cpp:193`): Queries optimal DLSS-SR render resolution and sharpness via `NGX_DLSS_GET_OPTIMAL_SETTINGS`. Returns `-1` if uninitialized, otherwise `NVSDK_NGX_Result`.
- `void* ngxshim_create_dlss(VkCommandBuffer cmd, unsigned int renderWidth, unsigned int renderHeight, unsigned int displayWidth, unsigned int displayHeight, int quality, int featureFlags, int renderPreset)` (`ngx_shim.cpp:214`): Allocates an owned `NVSDK_NGX_Parameter` block via `NVSDK_NGX_VULKAN_AllocateParameters`, applies `renderPreset` to all six `NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_*` keys when non-zero, creates the feature via `NGX_VULKAN_CREATE_DLSS_EXT`, and returns an opaque `DlssFeature*` (`ownsParams = true`) or `nullptr` on failure.
- `int ngxshim_evaluate(VkCommandBuffer cmd, void* feature, VkImageView colorView, VkImage colorImage, int colorFormat, VkImageView depthView, VkImage depthImage, int depthFormat, VkImageView mvView, VkImage mvImage, int mvFormat, VkImageView outputView, VkImage outputImage, int outputFormat, unsigned int renderWidth, unsigned int renderHeight, unsigned int displayWidth, unsigned int displayHeight, float jitterX, float jitterY, float mvScaleX, float mvScaleY, int reset, float frameTimeMs)` (`ngx_shim.cpp:268`): Records a DLSS-SR evaluation into `cmd` via `NGX_VULKAN_EVALUATE_DLSS_EXT`. Returns `-1` if `feature == nullptr`, otherwise `NVSDK_NGX_Result`.
- `int ngxshim_dlssd_available()` (`ngx_shim.cpp:316`): Returns `1` if `NVSDK_NGX_Parameter_SuperSamplingDenoising_Available` is true on `g_capabilityParams`, else `0`.
- `int ngxshim_query_optimal_dlssd(unsigned int displayWidth, unsigned int displayHeight, int quality, unsigned int* outRenderWidth, unsigned int* outRenderHeight, float* outSharpness)` (`ngx_shim.cpp:332`): Queries DLSS-RR optimal settings via `NGX_DLSSD_GET_OPTIMAL_SETTINGS`. Returns `-1` if uninitialized, otherwise `NVSDK_NGX_Result`.
- `void* ngxshim_create_dlssd(VkCommandBuffer cmd, unsigned int renderWidth, unsigned int renderHeight, unsigned int displayWidth, unsigned int displayHeight, int quality, int featureFlags, int renderPreset)` (`ngx_shim.cpp:353`): Creates a DLSS Ray Reconstruction feature via `NGX_VULKAN_CREATE_DLSSD_EXT1` using shared `g_capabilityParams` (`ownsParams = false`). Configures `NVSDK_NGX_DLSS_Denoise_Mode_DLUnified`, `NVSDK_NGX_DLSS_Roughness_Mode_Packed`, and `NVSDK_NGX_DLSS_Depth_Type_HW`; applies `renderPreset` to all six `NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_*` keys when non-zero. Returns opaque `DlssFeature*` or `nullptr` on failure.
- `int ngxshim_evaluate_dlssd(VkCommandBuffer cmd, void* feature, ...)` (`ngx_shim.cpp:419`): Records a DLSS-RR evaluation via `NGX_VULKAN_EVALUATE_DLSSD_EXT`. Accepts image triples for HDR color, linear depth (color-aspect image), motion vectors, diffuse albedo, specular albedo, world-space normals (roughness packed in `normals.w`), reflection motion vectors, specular hit distance, and output, plus `worldToViewMatrix` and `viewToClipMatrix`. Returns `-1` if `feature == nullptr`, otherwise `NVSDK_NGX_Result`.
- `int ngxshim_dlssg_available()` (`ngx_shim.cpp:490`): Returns `1` if `NVSDK_NGX_Parameter_FrameGeneration_Available` is true on `g_capabilityParams`, else `0`.
- `unsigned int ngxshim_dlssg_multi_frame_count_max()` (`ngx_shim.cpp:500`): Returns `NVSDK_NGX_DLSSG_Parameter_MultiFrameCountMax` from `g_capabilityParams`, or `0` if uninitialized/unknown.
- `void* ngxshim_create_dlssg(VkCommandBuffer cmd, unsigned int width, unsigned int height, unsigned int renderWidth, unsigned int renderHeight, int nativeBackbufferFormat)` (`ngx_shim.cpp:513`): Creates a DLSS Frame Generation feature via `NGX_VK_CREATE_DLSSG` using shared `g_capabilityParams` (`ownsParams = false`). Sets `DynamicResolutionScaling = false` and `NVSDK_NGX_DLSSG_Parameter_UserInterfaceRecompositionEnabled = 1`. Returns opaque `DlssFeature*` or `nullptr` on failure.
- `int ngxshim_evaluate_dlssg(VkCommandBuffer cmd, void* feature, ...)` (`ngx_shim.cpp:562`): Records one interpolated frame (`multiFrameIndex` of `multiFrameCount`) into `outputInterp` via `NGX_VK_EVALUATE_DLSSG`, using `NVSDK_NGX_DLSSG_Opt_Eval_Params opt{}` defaults plus overridden multi-frame, motion-vector scale, boolean flags, and optional 16-float row-major matrices (`cameraViewToClip`, `clipToCameraView`, `clipToPrevClip`, `prevClipToClip`). Returns `-1` if `feature == nullptr`, otherwise `NVSDK_NGX_Result`.
- `void ngxshim_release(void* feature)` (`ngx_shim.cpp:623`): Releases a `DlssFeature*`: calls `NVSDK_NGX_VULKAN_ReleaseFeature(f->handle)` when non-null, destroys `f->params` via `NVSDK_NGX_VULKAN_DestroyParameters` only if `f->ownsParams` is true, and frees the wrapper with `std::free`. No-op on `nullptr`.
- `void ngxshim_shutdown(VkDevice device)` (`ngx_shim.cpp:641`): Destroys `g_capabilityParams` (if non-null) via `NVSDK_NGX_VULKAN_DestroyParameters`, clears it to `nullptr`, calls `NVSDK_NGX_VULKAN_Shutdown1(device ? device : g_device)`, and resets `g_device = VK_NULL_HANDLE`.

### Internal Symbols (`ngx_shim.cpp`)

- `struct DlssFeature` (`ngx_shim.cpp:63`): Opaque feature record holding `NVSDK_NGX_Handle* handle`, `NVSDK_NGX_Parameter* params`, and `bool ownsParams`.
- `makeImageResource(...)` (`ngx_shim.cpp:69`): Builds a single-mip, single-layer `VkImageSubresourceRange` with the specified aspect and wraps the image via `NVSDK_NGX_Create_ImageView_Resource_VK`.
- `ngxshim_log_callback(...)` (`ngx_shim.cpp:52`): `NVSDK_CONV` logging sink forwarding NGX core messages to `stderr`.
- `NGX_LOG(...)` / `g_verbose` (`ngx_shim.cpp:32-40`): Diagnostic logging macro enabled when environment variable `NGXSHIM_VERBOSE` is defined.
- Static state: `kProjectId` (`"b6f1e9c2-7a44-4d1e-9b3a-1f2c3d4e5a6b"`), `g_capabilityParams`, `g_device`, `g_lastResult`.

## Invariants

- `CMakeLists.txt` requires both `DLSS_SDK` and `VULKAN_SDK` environment variables at configure time, failing with `FATAL_ERROR` if either is unset (`CMakeLists.txt:25-31`).
- On Windows, `CMakeLists.txt` links `${DLSS_SDK}/lib/Windows_x86_64/x64/nvsdk_ngx_d.lib` and enforces `MSVC_RUNTIME_LIBRARY` = `MultiThreadedDLL`; on non-Windows it links `${DLSS_SDK}/lib/Linux_x86_64/libnvsdk_ngx.a` (`CMakeLists.txt:41-47`).
- All target artifacts (`RUNTIME`, `LIBRARY`, `ARCHIVE`) are emitted under `NGX_SHIM_OUTPUT_DIR` = `${NGX_SHIM_OUTPUT_ROOT}/$<LOWER_CASE:$<CONFIG>>` (`CMakeLists.txt:14-23`).
- `ngxshim_required_extensions` requires no Vulkan device or prior `ngxshim_init` call (`ngx_shim.cpp:95-99`); all capability, optimization, and DLSSD/DLSSG feature APIs depend on `g_capabilityParams` populated by `ngxshim_init`.
- Capability queries (`ngxshim_dlss_available`, `ngxshim_dlssd_available`, `ngxshim_dlssg_available`, `ngxshim_dlssg_multi_frame_count_max`) return `0` when `g_capabilityParams == nullptr`; `ngxshim_query_optimal` and `ngxshim_query_optimal_dlssd` return `-1` when `g_capabilityParams == nullptr` (`ngx_shim.cpp:182-184, 197-199, 318-320, 336-338, 491-493, 501-503`).
- `ngxshim_create_dlssd` and `ngxshim_create_dlssg` return `nullptr` and set `g_lastResult = NVSDK_NGX_Result_FAIL_NotInitialized` when `g_capabilityParams == nullptr`; they share `g_capabilityParams` (`ownsParams = false`) and must not destroy it on creation failure or release (`ngx_shim.cpp:359-367, 402, 408, 517-521, 546, 552`).
- `ngxshim_create_dlss` owns a dedicated parameter block (`ownsParams = true`) and destroys it on `NGX_VULKAN_CREATE_DLSS_EXT` failure or during `ngxshim_release` (`ngx_shim.cpp:220-226, 252-260, 633-636`).
- `ngxshim_create_dlssd` forces `InPerfQualityValue = NVSDK_NGX_PerfQuality_Value_DLAA` whenever `renderWidth == displayWidth && renderHeight == displayHeight`, regardless of the `quality` argument (`ngx_shim.cpp:389-393`).
- `ngxshim_create_dlssd` assumes a path-traced pipeline contract: `NVSDK_NGX_DLSS_Denoise_Mode_DLUnified`, `NVSDK_NGX_DLSS_Roughness_Mode_Packed` (roughness packed into `normals.w`), and `NVSDK_NGX_DLSS_Depth_Type_HW` (non-linear/reversed-Z depth linearized using `pInWorldToViewMatrix` / `pInViewToClipMatrix`) (`ngx_shim.cpp:349-351, 382-384, 469-472`).
- `ngxshim_evaluate` binds `depth` with `VK_IMAGE_ASPECT_DEPTH_BIT` and `color`/`mv`/`output` with `VK_IMAGE_ASPECT_COLOR_BIT`; inputs are read-only at `renderWidth x renderHeight`, and `output` is read-write (`readWrite = true`) at `displayWidth x displayHeight` (`ngx_shim.cpp:288-291`).
- `ngxshim_evaluate_dlssd` binds all non-output images (including linear depth) with `VK_IMAGE_ASPECT_COLOR_BIT` read-only at `renderWidth x renderHeight` and `output` read-write at `displayWidth x displayHeight`; `eval.pInSpecularHitDistance` is always `nullptr` (the `specularHitDistance*` ABI parameters are ignored), and `pInRoughness` is left `nullptr` (`ngx_shim.cpp:445-472`).
- `ngxshim_create_dlssg` always sets `NVSDK_NGX_DLSSG_Parameter_UserInterfaceRecompositionEnabled` to `1` on `g_capabilityParams` because UIR is a create-time-only switch required for HUDless/UI inputs in `ngxshim_evaluate_dlssg` (`ngx_shim.cpp:532-540`).
- `ngxshim_evaluate_dlssg` treats `hudless`, `ui`, and `outputReal` as optional (bound as `nullptr` when their `VkImageView` handle is `0`), leaves `pUIAlpha`, `pBidirectionalDistortionField`, and `pOutputDisableInterpolation` as `nullptr`, and copies each 16-float matrix only when its pointer is non-null (`ngx_shim.cpp:595-616`).
- Non-zero `renderPreset` applies the same preset value to all six quality-mode hint keys (`DLAA`, `Quality`, `Balanced`, `Performance`, `UltraPerformance`, `UltraQuality`) in `ngxshim_create_dlss` and `ngxshim_create_dlssd`; `renderPreset == 0` leaves defaults to the SDK (`ngx_shim.cpp:228-236, 370-378`).
- `ngxshim_init` ignores the `appId` argument and always passes `kProjectId` (`"b6f1e9c2-7a44-4d1e-9b3a-1f2c3d4e5a6b"`) with `NVSDK_NGX_ENGINE_TYPE_CUSTOM` and `"1.0"` to `NVSDK_NGX_VULKAN_Init_with_ProjectID` (`ngx_shim.cpp:42-43, 159-164`).
- `ngxshim_evaluate`, `ngxshim_evaluate_dlssd`, and `ngxshim_evaluate_dlssg` return `-1` when `feature == nullptr` without updating `g_lastResult` (`ngx_shim.cpp:281-284, 438-441, 578-580`).
- `ngxshim_release(nullptr)` is a no-op; `ngxshim_shutdown` safely accepts `VK_NULL_HANDLE` by falling back to `g_device` and resets `g_capabilityParams` and `g_device` (`ngx_shim.cpp:625-628, 643-648`).

## Side Effects

- CMake writes compiled shared libraries (`ngxshim.dll` on Windows, `libngxshim.so` on Linux) into `${NGX_SHIM_OUTPUT_ROOT}/$<LOWER_CASE:$<CONFIG>>` (default `build/native/ngx_shim/<lowercase-config>`) (`CMakeLists.txt:14-23, 49-51`).
- Mutable process-wide global state: `g_capabilityParams`, `g_device`, and `g_lastResult` (`ngx_shim.cpp:45-47`).
- Dynamic loading and interaction with the linked NGX static library (`nvsdk_ngx_d.lib` / `libnvsdk_ngx.a`) and NVIDIA driver/DLSS feature DLLs located via `featureDllPath` and `dataPath` (`ngx_shim.cpp:133-164`).
- Heap allocations: `std::malloc(sizeof(DlssFeature))` per created feature (freed by `ngxshim_release`), `NVSDK_NGX_VULKAN_AllocateParameters` per DLSS-SR feature (destroyed on failure or `ngxshim_release`), and `NVSDK_NGX_VULKAN_GetCapabilityParameters` at `ngxshim_init` (destroyed in `ngxshim_shutdown`) (`ngx_shim.cpp:173, 221, 257, 405, 549, 635, 637, 644`).
- Vulkan command buffer recording: `ngxshim_create_dlss`, `ngxshim_evaluate`, `ngxshim_create_dlssd`, `ngxshim_evaluate_dlssd`, `ngxshim_create_dlssg`, and `ngxshim_evaluate_dlssg` pass the caller's `VkCommandBuffer` and `VkImageView`/`VkImage` handles into NGX Vulkan entry points, recording GPU commands and binding read-write output images (`readWrite = true`).
- Diagnostic output to `stderr`: `ngxshim_log_callback` writes flushed `[ngx_core ...]` lines to `stderr` when wired into `NVSDK_NGX_FeatureCommonInfo::LoggingInfo` (`NGXSHIM_VERBOSE` set during `ngxshim_init`); `NGX_LOG` writes flushed `[ngx_shim] ...` lines to `stderr` whenever `NGXSHIM_VERBOSE` is present in the process environment (`ngx_shim.cpp:32-40, 52-61, 152-156`).

## Verification

- Run JVM test suite: `./gradlew test`
- Native CMake build (requires `DLSS_SDK` and `VULKAN_SDK` environment variables):
  - Configure: `cmake -S native/ngx_shim -B build/cmake/ngx_shim/release -DCMAKE_BUILD_TYPE=Release`
  - Build: `cmake --build build/cmake/ngx_shim/release --config Release`
  - `CMakeLists.txt` defines no standalone native test target.
