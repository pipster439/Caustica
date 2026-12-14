# Terrain Meshing, Streaming, Lighting, and OMM

## Overview

This package manages 16³ section terrain residency synchronized to vanilla chunk loading, CPU tessellation of blocks and fluids, opaque-micromap generation, chunk snapshot caching, copy-on-write section BDA table generations, GPU section BLAS builds/compaction, and RIS emitter/light hierarchy and spatial light grid construction. It also hosts the far-terrain LOD subpackage.

## Interface

- `RtTerrain`: Singleton `INSTANCE` (`currentOrNull`, `isSectionReady`, `update`, `frame`, `shutdown`, `markBlocksDirty`, `requestFullClear`, `staticInstances`, `tableAddress`, `lodTableAddress`, `lodStats`, light buffer/alias/grid accessors, rebase fields `blockX/Y/Z`; package-private `sameLightRecords`, `sectionKey`).
- `RtTerrainMesher` (package-private): CPU mesher exposing `WORKER_TESS`, `buildCpuSection(...)` returning `CpuSection(packed, opacityMicromap)`, `WorkerTessState`, `PackedSection`, `SectionMesh`, `Geom`, `SpriteList`, `QuadCapture`, `PendingQuad`, `FluidCapture`.
- `RtFluidMesher` (package-private): `tesselate(BlockAndTintGetter, BlockPos, FluidRenderer.Output, FluidStateModelSet, BlockState, FluidState)` emitting fluid faces with real-shape neighbor occlusion.
- `RtTerrainOmm` (package-private): 4-state opacity micromap builder (`buildInput`, `clearCache`, `opacityMicromapSubdivisionLevel`, `classifyTriangle`, `spriteRegionOmmState`, `spriteRegionCutoutState`, `barycentricsToOmmIndex`).
- `RtSectionBuilder` (package-private): GPU section preparation (`prepare(RtContext, PackedSection, OpacityMicromapInput, boolean, long, int, int, int)` returning `PreparedSection`, `recordUpload`, `destroy`; `PreparedSection` with `releaseUpload`, `releaseBuildInputs`, `withBlas`).
- `RtSectionSnapshots` (package-private): Render-thread 3×3×3 section snapshot cache (`createRegion`, `invalidate`, `clear`, nested `Region implements BlockAndTintGetter`).
- `RtSectionTable` (package-private): Copy-on-write 32-byte-entry section BDA table (`address`, `liveSlotCapacity`, `beginWriteGeneration`, `ensureEmpty`, `detachGeneration`, `recycleGeneration`, `destroyRecycledGenerations`, `allocateSlot`, `removePublished`, `write`, `flushWrites`, `instanceFor`, nested `Generation`, `SectionGeom`).
- `RtLightCollector` (package-private): Extracts emissive quad RIS records (`FLOATS_PER_LIGHT=20`, `PRIM_FLAG_IN_LIGHT_BUFFER=1`, `collectBucket`).
- `RtLightHierarchy` (package-private): Packs source lights to 8-float GPU records (`SOURCE_FLOATS_PER_LIGHT=20`, `GPU_FLOATS_PER_LIGHT=8`, `build`, `buildAliasInto`, `packR11G11B10`, `unpackUnsignedFloat`, `AliasScratch`, `SectionInput`, `AliasData`, `Data`).
- `RtLightGrid` (package-private): Builds dense neighbor-weighted spatial light grid and Vose alias spans (`build`, `SectionLights`, `Data`).
- `RtLightGridManager` (package-private): Asynchronous light hierarchy/grid build/upload/publish lifecycle (`published`, `hasCompletions`, `isIdle`, `request`, `publishReady`, `invalidate`, `cancelPending`, `awaitIdle`, `destroyAfterDeviceIdle`, `PublishedState`, `Layout`).
- `RtWorkerPool`: Singleton `INSTANCE` with `submit(Runnable)` and `shutdown()`.
- Subdirectory:
  - [lod](./lod/README.md): Distant far-terrain LOD tile layout, chunk summary extraction, greedy meshing, disk cache, GPU BLAS/table publication, and `LodTerrain`.

## Invariants

- `RtTerrain`: Section table entries are fixed 32 bytes (`{u64 primAddr, u64 uvsAddr, u32 triBase[4]}`); sections are desired only for loaded chunk columns within player radius and Y band; a section dispatches only after all 8 horizontal neighbor chunks are loaded; `markBlocksDirty` expands bounds by 1 block on every side; dirty resident sections rebuild in place via reextract; completions require matching `buildToken`, `terrainEpoch`, and `RtMaterialRegistry.INSTANCE.epoch()`; `activeTasks` spans worker + GPU lifetime and throws `IllegalStateException` on underflow; rebase updates `blockX/Y/Z` and recomputes instance translations; zero resident sections keeps `ready=true` with a zero-instance table; light hierarchy flush requires `lightGrid.isIdle()` and `LIGHT_HIERARCHY_UPDATE_INTERVAL_NANOS` (50ms); streaming fallback runs from `tick()` after `STREAM_FALLBACK_AFTER_NANOS` (200ms); evicted GPU resources retire after graphics completion via `retireAfterGraphics`/`retireUnpublished`.
- `RtTerrainMesher`: `buildCpuSection` is pure CPU + snapshot reads, writes material IDs from one immutable `RtMaterialRegistry.Snapshot`, and returns `CpuSection(null, null)` when empty. Section buckets are ordered solid, cutout, translucent, water; quads emit 4 vertices and 2 triangles with 6 corner UVs per triangle and 12-float prim records (`normal.xyz + normal.w`, `tint.rgb + 0`, `floatBits(materialId)`, `flags`, `aux0`, `aux1`), enforcing `RtMaterialAbi.requireTriangleParity`. Coplanar quads within `COINCIDENT_EPS=1e-4` are offset by `OFFSET=2e-4 * rank`; translucent quads inset by `-TRANSLUCENT_INSET=2e-4`. FluidCapture emits water to the water bucket (`materials.waterId()`) and lava to opaque (`materials.lavaId()`), with null OMM sprites. RIS collection and OMM input building run only when `RIS_CANDIDATES > 0`.
- `RtFluidMesher`: Emits each fluid face at most once using section-local `pos & 15`; neighbor occlusion uses neighbor's real `BlockState.getShape` via `neighborOccludesFace`; height calculation returns 1.0 above occluding blocks and applies weighted corner averaging (`10` for `>= 0.8`, `1` for `>= 0.0`); UVs use still/flowing materials with flow-angle rotation.
- `RtTerrainOmm`: 4-state encoding (`OMM_FULLY_TRANSPARENT=0`, `OMM_FULLY_OPAQUE=1`, `OMM_UNKNOWN_OPAQUE=3`, `OMM_ALPHA_CUTOFF=128`); `buildInput` requires `ommSpriteCount == triCount > 0` and returns `null` if disabled, mismatched/empty, or no opaque/transparent micros classified; opaque sprites skip pixel sampling; classifications are cached by `(sprite, level, u0..v2)` in `ConcurrentHashMap`; animated sprites check all unique frames; unsafe bounds return `OMM_CLASS_UNSAFE`; stats logged every 5s when enabled.
- `RtSectionBuilder`: Enforces `RtMaterialAbi.requireTriangleParity(material.length, indices.length)`; allocates async device buffers (`ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | TRANSFER_DST` for positions/indices, `STORAGE_BUFFER_BIT | TRANSFER_DST` for uvs/material) and one combined host staging upload buffer; `recordUpload` copies regions and records a `TRANSFER_WRITE → ACCELERATION_STRUCTURE_BUILD|SHADER_READ` barrier; partial resources are destroyed on failure.
- `RtSectionSnapshots`: Render-thread-only LRU cache bounded to `MAX_ENTRIES=4096`; stores immutable `PalettedContainer` copies safe for worker reads; empty chunks/out-of-range/air sections map to singleton `AIR`; debug worlds bypass snapshots; `getBlockEntity` always returns `null`.
- `RtSectionTable`: 32-byte entries (`material` at +0, `uvs` at +8, `triBase[0..3]` at +16..+28); copy-on-write generations double capacity from `SECTION_TABLE_INITIAL_CAPACITY` until `>= minCapacity`, copy old bytes into new buffer, and flush dirty range once; `removePublished` swap-removes instances and updates moved geometry's `instanceIndex`; `instanceFor` uses translation `(sx-rbx, sy-rby, sz-rbz)`, identity rotation, and `customIndex = geom.slot`.
- `RtLightCollector`: Each light record is 20 floats (80B: pos+rectArea, normal+materialId, halfU+uvHu, halfV+uvHv, Le2020+uvCenter); stamps `PRIM_FLAG_IN_LIGHT_BUFFER` (bit 0) on both triangles of NEE quads; computes 16×16 footprint rectangle via `RtEmissionGrid.SIZE`, scales radiance by rectangle area/factor, and rejects tiny/zero-luminance/low-fill quads.
- `RtLightHierarchy`: GPU light record is 8 floats (32B); orders sections by 3D Morton key; packs R11G11B10 radiance, half2 axes, `NORMAL_FLIP_BIT` (bit 30), and grid-local section coordinates in lane 7; builds Vose alias tables and optional `RtLightGrid` (discarded if dims `> 1024`); section light count `> 0xffff` throws `IllegalStateException`.
- `RtLightGrid`: Builds dense 5×5×5 neighbor-weighted grid if powered sections exist and dense volume `<= MAX_DENSE_GRID_CELLS=4_000_000`; returns `null` otherwise; throws on span count overflow; cancels via `CancellationException`.
- `RtLightGridManager`: Handles one generation at a time (`request` requires `isIdle()`); publishes via `ctx.gpuExecutor().markPublished` before volatile swap and retires old arena after latest graphics use; `invalidate` cancels pending, clears published state, and retires old arena; uploads via async device buffer + upload buffer copy on `RtGpuExecutor`; 16-byte aligned `Layout` regions.
- `RtWorkerPool`: Lazy synchronized fixed-size `ThreadPoolExecutor` sized by `CausticaConfig.Rt.WORKER_THREADS` with unbounded queue, 30s core timeout, daemon `rt-worker-N` threads (`NORM_PRIORITY-1`); `shutdown` calls `shutdownNow()` and resets executor.

## Side Effects

- `RtTerrain` mutates residency maps/queues/tokens, allocates/uploads/destroys section table generations, section buffers, BLAS/compacted BLAS, submits async worker builds and GPU uploads, forwards dirty/clear/rebase/frame/shutdown to `LodTerrain`, marks `RtRainHeightmap` dirty, clears `RtTerrainOmm` cache on full clear, manages `RtLightGridManager` state, and records `RtFrameStats` stages/counters.
- `RtTerrainMesher` retains per-thread `WorkerTessState` in `WORKER_TESS`, creates Fabric `QuadEmitter` and `RandomSource`, mutates caller `PackedSection`/`MutableBlockPos`, reads `CausticaConfig.Rt.Lights`, and appends to `SectionMesh` fastutil lists.
- `RtFluidMesher` reads level blocks/fluids/tints and emits vertices through `FluidRenderer.Output.getBuilder`.
- `RtTerrainOmm` mutates static `CACHE` and stats counters, logs via `CausticaMod.LOGGER`.
- `RtSectionBuilder` allocates async/upload GPU buffers, writes/flushes mapped staging memory, calls `RtAccel.prepareTerrainBlas`, records Vulkan copies/barriers, and frees scratch/accel/buffers on destroy/release.
- `RtSectionSnapshots` copies non-air `PalettedContainer` states and increments `RtFrameStats.FRAME` `sectionCopies`.
- `RtSectionTable` allocates/copies/flushes/retires mapped storage buffers and destroys `SectionGeom` (`blas`, `material`, `uvs`).
- `RtLightGridManager` submits worker tasks to `RtWorkerPool.INSTANCE`, allocates async device and upload buffers, enqueues GPU copies via `RtGpuExecutor`, marks published builds, and retires/destroys arenas.
- `RtWorkerPool` spawns daemon worker threads and interrupts/drops queued jobs on shutdown.

## Verification

- Run: `./gradlew test`
