# caustica

## Overview

Intermediate Groovy package directory grouping the `build` subpackage under `dev.comfyfluffy.caustica` in `buildSrc`.

## Subdirectories & Boundaries

- [build](./build/README.md): Custom Gradle tasks (`GenerateRtBindings`, `GenerateShaderRecords`) that generate Java descriptor binding constants and typed shader data records from Slang reflection.

## Invariants

- Contains no direct source files; all build-logic code lives under `build/`.
- Package hierarchy must remain rooted at `dev.comfyfluffy.caustica` to match imports in the root Gradle build script.

## Side Effects

- None directly; task execution side effects are isolated to the `build` subpackage (`slangc`, `spirv-val`, generated Java sources under task output directories).
