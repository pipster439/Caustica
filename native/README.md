# native

## Overview

`native/` groups the native shared-library components built with CMake and loaded by the JVM via Java Foreign Function & Memory (FFM). Currently it contains the NVIDIA NGX DLSS Vulkan C ABI shim used for DLSS Super Resolution, DLSS Ray Reconstruction, and DLSS Frame Generation.

## Subdirectories & Boundaries

- `ngx_shim`: [ngx_shim/README.md](./ngx_shim/README.md) - Flat C ABI shared library (`ngxshim`) wrapping the NVIDIA NGX DLSS Vulkan SDK (`ngx_shim.cpp`, `CMakeLists.txt`), emitting `ngxshim.dll`/`libngxshim.so` into `build/native/ngx_shim/<config>` for Gradle bundling.
