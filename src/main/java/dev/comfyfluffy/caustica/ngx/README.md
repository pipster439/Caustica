# NVIDIA NGX (DLSS) Native Bindings

## Overview

This package provides Java Foreign Function & Memory (FFM) bindings to the native NGX shim (`ngxshim.dll` / `libngxshim.so`) and a singleton runtime that locates/extracts bundled native libraries, initializes NGX against the active Vulkan device, and coordinates DLSS/DLSSD/DLSSG feature queries and evaluation.

## Interface

- `NgxLibrary`: FFM binding class (`load(Path dll)`) exposing `requiredExtensions`, `init`, `dlssAvailable`, `queryOptimal`, `createDlss`, `evaluate`, `dlssdAvailable`, `hasQueryOptimalDlssd`, `queryOptimalDlssd`, `createDlssd`, `evaluateDlssd`, `hasDlssg`, `dlssgAvailable`, `dlssgMultiFrameCountMax`, `createDlssg`, `evaluateDlssg`, `release`, `shutdown`, and `lastResult`.
- `NgxRuntime`: Singleton `INSTANCE` exposing `acquire(VulkanDevice)`, `isInitialized()`, `library()`, `shutdown()`, and static `ngxFailed(int result)`.

## Invariants

- `NgxLibrary.load` looks up the shim in `Arena.global()` (loaded for JVM lifetime). Core exports (`ngxshim_required_extensions`, `ngxshim_init`, `ngxshim_dlss_available`, `ngxshim_query_optimal`, `ngxshim_create_dlss`, `ngxshim_evaluate`, `ngxshim_dlssd_available`, `ngxshim_create_dlssd`, `ngxshim_evaluate_dlssd`, `ngxshim_release`, `ngxshim_shutdown`, `ngxshim_last_result`) are mandatory and missing exports throw `IllegalStateException`.
- Optional exports (`ngxshim_query_optimal_dlssd`, `ngxshim_dlssg_available`, `ngxshim_dlssg_multi_frame_count_max`, `ngxshim_create_dlssg`, `ngxshim_evaluate_dlssg`) resolve to `null` when absent; callers must check `hasDlssg()` before calling `createDlssg`/`evaluateDlssg`, while optional queries degrade (`-1`, `false`, `0`).
- All FFM calls use `invokeExact` matching exact descriptors; any `Throwable` is wrapped in `RuntimeException("<symbol> failed")`.
- `NgxRuntime.acquire` is synchronized and idempotent while initialized; any `Throwable` latches `failed=true` and `lib=null` until `shutdown()` resets them.
- `NgxRuntime.shutdown` is synchronized, calls `lib.shutdown(device.vkDevice().address())` only when initialized and `RenderSystem.getDevice()` backend is `VulkanDevice`, and resets state; it must run only at device teardown after all features are released.
- `NgxRuntime.ngxFailed` returns true iff `(result & 0xFFF00000) == 0xBAD00000`.
- `NgxRuntime` supports only x64 Windows (`windows-x64`, `ngxshim.dll`, exact `nvngx_dlssd.dll`/`nvngx_dlssg.dll`) and x64 Linux (`linux-x64`, `libngxshim.so`, prefix `libnvidia-ngx-dlssd.so`/`libnvidia-ngx-dlssg.so`); other platforms fail init.
- `CausticaConfig.Ngx.PATH` override takes precedence when non-blank (appending shim name if directory) and must be a regular file; otherwise bundled natives are extracted only when missing or byte-different (`sameBytes`).
- `NgxRuntime.init` passes `appId=0L`, `gipa=0L`, `gdpa` from `vkGetInstanceProcAddr(instance, "vkGetDeviceProcAddr")`, `dataPath=<gameDir>/caustica-ngx`, and `dllPath` as shim parent (or `""` if null); wide strings are NUL-terminated UTF-16LE on Windows and UTF-32LE elsewhere in a confined `Arena`; missing feature libraries only warn.

## Side Effects

- `NgxLibrary` loads native shared library into the JVM process via `SymbolLookup.libraryLookup(dll, Arena.global())`, invokes native NGX downcalls, mutates caller-provided native output buffers, and creates/evaluates/releases/shuts down native feature handles.
- `NgxRuntime` creates `<gameDir>/caustica-ngx` and `natives/<platformDir>`, writes bundled shim and feature binaries to disk when absent or changed, enumerates classpath container resources and filesystem directory contents, calls native `ngxshim_init`/`ngxshim_shutdown`, mutates singleton state, and logs via `CausticaMod.LOGGER`.

## Verification

- Run: `./gradlew test`
