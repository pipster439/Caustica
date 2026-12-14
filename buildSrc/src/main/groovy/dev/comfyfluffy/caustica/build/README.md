# caustica.build

## Overview

Custom Gradle task implementations compiled in `buildSrc` that generate Java source files for Caustica from Slang shader reflection: Vulkan descriptor binding constants (`GenerateRtBindings`) and typed Java shader data records with `ByteBuffer` serialization (`GenerateShaderRecords`).

## Interface

### `GenerateRtBindings` (`GenerateRtBindings.groovy`)
- `abstract class GenerateRtBindings extends DefaultTask` — reflects Slang shaders and emits `dev/comfyfluffy/caustica/rt/pipeline/RtBindings.java` containing `public static final int` descriptor location constants.
- Task properties:
  - `@InputDirectory @PathSensitive(PathSensitivity.RELATIVE) abstract DirectoryProperty getShaderRoot()` (`GenerateRtBindings.groovy:20-22`)
  - `@Input abstract Property<String> getSlangc()` (`GenerateRtBindings.groovy:24`)
  - `@OutputDirectory abstract DirectoryProperty getOutDir()` (`GenerateRtBindings.groovy:25`)
  - `@Inject abstract ExecOperations getExecOps()` (`GenerateRtBindings.groovy:27`)
- Pipeline specs (`PIPELINES`, `GenerateRtBindings.groovy:29-59`): `WORLD`, `DISPLAY`, `DEBUG_PRESENT`, `EXPOSURE_HIST`, `EXPOSURE_RESOLVE`, `BLOOM`, `SKY_LUT`, `PRESENT`, `OVERLAY_IMAGE`, `OVERLAY_SAMPLER`, `OVERLAY_TLAS`.
- Methods:
  - `Map reflect(File source, File scratchDir)` (`GenerateRtBindings.groovy:62-76`) — non-private for Groovy closure dispatch on Gradle's decorated task subclass; compiles a Slang source with `slangc` to SPIR-V 1.5 with reflection JSON output and parses it via `JsonSlurper`.
  - `@TaskAction void generate()` (`GenerateRtBindings.groovy:78-151`) — validates descriptor reflection and writes `RtBindings.java`.
- Generated constants include per-pipeline `<PREFIX>_SET`, `<PREFIX>_<SUFFIX>`, and `<PREFIX>_BINDING_COUNT`; for `WORLD`, also `WORLD_GUIDE_COUNT`, `WORLD_SET_BINDING_COUNT`, `WORLD_SET_STORAGE_IMAGE_COUNT`, `WORLD_SET_SAMPLER_COUNT`, `WORLD_BINDLESS_SET`, and `WORLD_BINDLESS_COUNT`; for `OVERLAY_*`, shared `OVERLAY_SET` alongside `OVERLAY_IMAGE`, `OVERLAY_SAMPLER`, and `OVERLAY_TLAS`.

### `GenerateShaderRecords` (`GenerateShaderRecords.groovy`)
- `abstract class GenerateShaderRecords extends DefaultTask` — reflects Slang layout probes and emits Java record classes under `dev/comfyfluffy/caustica/rt/gen`.
- Task properties:
  - `@InputDirectory @PathSensitive(PathSensitivity.RELATIVE) abstract DirectoryProperty getShaderRoot()` (`GenerateShaderRecords.groovy:21-23`)
  - `@InputFile @PathSensitive(PathSensitivity.RELATIVE) abstract RegularFileProperty getProbeSource()` (`GenerateShaderRecords.groovy:25-27`)
  - `@Input abstract Property<String> getSlangc()` (`GenerateShaderRecords.groovy:29`)
  - `@Input abstract Property<String> getSpirvVal()` (`GenerateShaderRecords.groovy:30`)
  - `@OutputDirectory abstract DirectoryProperty getOutDir()` (`GenerateShaderRecords.groovy:31`)
  - `@Inject abstract ExecOperations getExecOps()` (`GenerateShaderRecords.groovy:33`)
- Static helper methods (non-private for Groovy closure dispatch on Gradle's decorated task subclass):
  - `static String generateJava(Map rootType, int byteSize, String className, boolean emitReader = false)` (`GenerateShaderRecords.groovy:150-226`)
  - `static Map extractPushConstantType(Object reflection, String probeName, String structName)` (`GenerateShaderRecords.groovy:245-251`)
  - `static int extractPushConstantByteSize(Object reflection, String probeName)` (`GenerateShaderRecords.groovy:253-256`)
- `@TaskAction void generate()` (`GenerateShaderRecords.groovy:258-320`) — compiles `probeSource` with `slangc`, validates the resulting SPIR-V with `spirv-val`, extracts reflected structs, and emits:
  - `WorldPushData.java`, `MaterialHeaderData.java`, `ExposureStateData.java` (the last with a `read(ByteBuffer)` factory)
  - Eight push-constant record classes from `PUSH_CONSTANT_PROBES` (`GenerateShaderRecords.groovy:231-240`): `WorldPushConstantsData`, `ExposureHistPushData`, `ExposureResolvePushData`, `DisplayPushData`, `DebugPresentPushData`, `BloomPushData`, `PushAddrData`, and `RainPushData`.

## Invariants

- `GenerateRtBindings.groovy`:
  - Reflected `descriptorTableSlot` parameters for each pipeline must match the `PIPELINES` resource list exactly; missing or unexpected entries throw `GradleException` (`GenerateRtBindings.groovy:86-92`).
  - Non-`WORLD` pipelines must bind all resources in a single descriptor set (`GenerateRtBindings.groovy:97-99`).
  - Binding indices within every descriptor set must be contiguous from `0` to `count - 1` (`GenerateRtBindings.groovy:100-105`).
  - All `OVERLAY_*` shaders must use the same descriptor set for `VALUE` (`OVERLAY_SET`) (`GenerateRtBindings.groovy:107-112`).
  - `WORLD` resources must place ordinary resources (not prefixed `ENTITY_` or `MATERIAL_`) in one descriptor set and bindless resources (`ENTITY_*`, `MATERIAL_*`) in a distinct second set (`GenerateRtBindings.groovy:113-119`).
  - `reflect(File, File)` must stay non-private for Groovy dispatch through Gradle's task subclass (`GenerateRtBindings.groovy:61`).
- `GenerateShaderRecords.groovy`:
  - Slang compilation uses `-target spirv -profile spirv_1_5 -matrix-layout-column-major -warnings-as-errors all -warnings-disable 41012`, and the output `.spv` is validated with `spirv-val --target-env vulkan1.2` (`GenerateShaderRecords.groovy:265-274`).
  - Supported reflected field types are `float32`/`int32`/`uint32`/`int64`/`uint64` scalars, 2-4 lane `Float*`/`Int*` vectors, 4x4 `float32` matrices (`org.joml.Matrix4fc`), nested structs, and arrays; unsupported types throw `GradleException` (`GenerateShaderRecords.groovy:39-69`, `93-135`).
  - Generated record constructors require non-null matrices/structs/arrays, enforce `length <= <FIELD>_CAPACITY` (`IllegalArgumentException`), defensively clone arrays, and reject null array entries (`GenerateShaderRecords.groovy:174-188`).
  - Generated `write(ByteBuffer)` rejects null buffers and capacity `< BYTE_SIZE`, zero-fills `BYTE_SIZE` bytes, and writes fields at reflected offsets (`GenerateShaderRecords.groovy:190-197`).
  - Generated `read(ByteBuffer)` (emitted only for `ExposureStateData`) supports scalar fields only; non-scalar fields throw `GradleException` at generation time (`GenerateShaderRecords.groovy:137-147`, `199-210`).
  - Probe reflection shapes for `worldPushLayoutProbe` (`WorldPush`), `materialHeaderLayoutProbe` (`MaterialHeader`), and `exposureStateLayoutProbe` (`ExposureState`) must match array `values` fields (`GenerateShaderRecords.groovy:277-299`).
  - `generateJava`, `extractPushConstantType`, and `extractPushConstantByteSize` must stay non-private for Groovy closure dispatch through Gradle's decorated subclass (`GenerateShaderRecords.groovy:149`, `242-244`).
- Generated Java files are marked do-not-edit (`GenerateRtBindings.groovy:141`, `GenerateShaderRecords.groovy:159`).

## Side Effects

- `GenerateRtBindings.generate()` runs external `slangc` processes via `ExecOperations`, writes `.json`/`.spv` scratch files under `temporaryDir/reflection`, creates output directories, and overwrites `outDir/dev/comfyfluffy/caustica/rt/pipeline/RtBindings.java` as UTF-8 (`GenerateRtBindings.groovy:69-82`, `139-150`).
- `GenerateShaderRecords.generate()` runs external `slangc` and `spirv-val` processes via `ExecOperations`, writes `shader-records-reflection.json` and `shader-layout-probe.spv` under `temporaryDir`, deletes any existing `outDir` tree before recreating it, and writes generated Java files under `outDir/dev/comfyfluffy/caustica/rt/gen` as UTF-8 (`GenerateShaderRecords.groovy:265-274`, `301-319`).

## Verification

- Run: `./gradlew test`
