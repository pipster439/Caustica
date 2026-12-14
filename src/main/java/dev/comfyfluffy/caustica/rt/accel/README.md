# Acceleration Structures and Vulkan Memory Wrappers

## Overview

This package wraps Vulkan buffer/image allocations and manages bottom-level (BLAS) and top-level (TLAS) ray tracing acceleration structures, including terrain bucket geometry splits, opacity micromaps, compaction, updatable refits, and ring-buffered TLAS rebuilds.

## Interface

- `RtBuffer`: VMA buffer wrapper with public final fields `handle`, `allocation`, `deviceAddress`, `mapped`, `size`, `usage`, `hostVisible`; methods `destroy()`, `flush()`, `flush(long offset, long length)`, `invalidate()`, `invalidate(long offset, long length)`.
- `RtImage`: VMA image wrapper with public final fields `image`, `allocation`, `view`, `width`, `height`; method `destroy()`.
- `RtAccel`: Acceleration structure handle wrapper (`handle`, `deviceAddress`, `destroy()`) and static builders/recorders:
  - Constants: `BUCKET_SOLID=0`, `BUCKET_CUTOUT=1`, `BUCKET_TRANSLUCENT=2`, `BUCKET_WATER=3`, `TERRAIN_BUCKETS=4`, `ENTITY_BUCKET_OPAQUE=0`, `ENTITY_BUCKET_ANY_HIT=1`, `ENTITY_BUCKETS=2`, `SBT_RAY_RADIANCE=0`, `SBT_RAY_SHADOW=1`, `SBT_TERRAIN_RADIANCE_OFFSET=0`, `SBT_TERRAIN_SHADOW_OFFSET=4`, `SBT_ENTITY_OFFSET=8`, `SBT_HIT_GROUP_COUNT=12`.
  - Types: `OpacityMicromapInput(byte[] data, byte[] triangles, int triangleCount, int subdivisionLevel, int bytesPerTriangle)`, `PreparedBlas`, `UpdatableBuild`, `PersistentBuild`, `PreparedTerrainCompaction`, `Instance(float[] transform3x4, long blasDeviceAddress, int customIndex, int mask, int sbtRecordOffset)` (with 3- and 4-arg constructors defaulting `mask=0xFF`, `sbtRecordOffset=0`), `PreparedTlas`, `TlasRing`.
  - BLAS preparation: `prepareTrianglesBlas(...)`, `prepareLodBlas(...)`, `prepareTerrainBlas(...)`, `prepareTerrainCompaction(...)`, `prepareEntityBlas(...)` (3 overloads), `preparePersistentBlasBuild(...)`, `preparePersistentEntityBlasBuild(...)`, `prepareUpdatableBlasBuild(...)` (2 overloads), `prepareUpdatableEntityBlasBuild(...)`, `refitUpdate(...)`, `refitEntityUpdate(...)`, `opacityMicromapTriangles(int, int, int)`.
  - TLAS preparation and recording: `prepareTlas(RtContext, List<Instance> baseInstances, List<Instance> dynamicInstances, TlasRing, GraphicsUse)`, `recordBlasBuilds(RtContext, VkCommandBuffer, List<PreparedBlas>)`, `recordTlasBuild(RtContext, VkCommandBuffer, PreparedTlas)`.
  - Lifecycle/cleanup: `freeBlasScratch(List<PreparedBlas>)`, `recordTerrainCompaction(...)`, `finishTerrainCompaction(...)`, `destroyTerrainCompaction(...)`, `releaseEntityBlas(PreparedBlas)`, `destroyEntityAccel(RtAccel, RtBuffer)`.

## Invariants

- `RtBuffer.destroy` is idempotent: only unregisters from diagnostics and calls `vmaDestroyBuffer` once when `!destroyed && handle != 0L`, then marks `destroyed = true`.
- `RtBuffer.flush`/`invalidate` require `hostVisible == true` (`IllegalStateException` otherwise) and enforce `0 <= offset`, `0 <= length`, `offset <= size`, `length <= size - offset` (`IndexOutOfBoundsException`).
- `RtBuffer.mapped` is the host pointer when `hostVisible` is true, otherwise `0`; `usage` preserves creation flags before `SHADER_DEVICE_ADDRESS` is added.
- `RtImage.destroy` is idempotent and destroys the image view before the VMA image allocation.
- `RtAccel.destroy` is idempotent: destroys the AS handle, attached `OpacityMicromap`, and `compactionQueryPool`, and destroys the backing buffer only when `ownsBacking` is true.
- Opacity micromap data and triangle array device addresses require 256-byte alignment (`MICROMAP_INPUT_ADDRESS_ALIGNMENT`); TLAS instance buffer addresses require 16-byte alignment (`TLAS_INSTANCE_ADDRESS_ALIGNMENT`).
- Scratch buffers must be aligned to `ctx.accelerationStructureScratchAlignment()`; `createScratchBuffer` allocates at least `max(requiredSize, alignment)` and `scratchAddress` validates alignment at record time.
- All BLAS builds and UPDATE refits share `buildFlags(allowUpdate)` = `PREFER_FAST_TRACE | ALLOW_DATA_ACCESS | (allowUpdate ? ALLOW_UPDATE : 0)` for flag compatibility.
- In-place UPDATE refits set `srcAccelerationStructure == dstAccelerationStructure` (`accel.handle`) and require matching flags and topology (`primitiveCount`/`maxVertex`).
- Terrain BLAS splits keep all 4 geometries in fixed `TERRAIN_BUCKETS` order (including zero-triangle buckets) so `gl_GeometryIndexEXT` stably maps to SBT material records; entity splits keep both fixed `ENTITY_BUCKETS` geometries and validate `bucketTris` is non-null, length 2, and non-negative.
- SBT layout allocates 4 terrain records per ray type (radiance offset 0, shadow offset 4) plus 4 entity records at `SBT_ENTITY_OFFSET=8` (2 geometries × 2 ray types), totaling `SBT_HIT_GROUP_COUNT=12`; terrain instances use `sbtRecordOffset=0` and entities use `SBT_ENTITY_OFFSET`.
- Terrain BLAS is always built with `MODE_BUILD` (never refit) on an async-shared backing buffer; terrain compaction requires `source.terrainSplit` and a non-zero `compactionQueryPool`, reads compacted size, transfers opacity micromap ownership, and reuses source scratch.
- `opacityMicromapTriangles` packs little-endian `VkMicromapTriangleEXT` entries (`dataOffset = t * bytesPerTriangle`, `subdivisionLevel`, `VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT`).
- Triangle geometry uses `VK_FORMAT_R32G32B32_SFLOAT` (12-byte stride), `VK_INDEX_TYPE_UINT32` indices, `maxVertex = vertexCount - 1`, and opaque vs no-duplicate-any-hit-invocation geometry flags.
- `TlasRing` maintains 4 slots (`MIN_CAPACITY=1024`, `GROWTH=1.25f`); slot buffers/TLAS/scratch scale monotonically with instance count; `PreparedTlas` is a ring-owned view whose resources must not be destroyed directly.
- `prepareTlas` awaits `slot.graphicsUse` before rewriting/rebuilding/resizing a slot, recreates slots when null or `count > capacity`, writes base instances at 0 and dynamic instances at `baseCount`, flushes only when `count > 0`, and advances the ring cursor modulo 4.
- Every TLAS instance sets `VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR` and packs transform, custom index, mask, SBT offset, and BLAS device address.
- Transient/persistent/updatable entity BLAS instances use `ownsBacking = false`; callers reclaim the AS handle and external backing separately via `releaseEntityBlas` or `destroyEntityAccel`.

## Side Effects

- `RtBuffer` registers/unregisters device addresses with `VulkanDiagnostics.registerBuffer`/`unregisterBuffer`, frees VMA buffers via `Vma.vmaDestroyBuffer`, and flushes/invalidates host allocations via `Vma.vmaFlushAllocation`/`Vma.vmaInvalidateAllocation`.
- `RtImage.destroy` calls `vkDestroyImageView` and `Vma.vmaDestroyImage`.
- `RtAccel` allocates/frees VMA backing/scratch/instance buffers, creates/destroys BLAS/TLAS/micromap/query-pool handles, maps and flushes opacity micromap and TLAS instance host buffers, and registers debug labels.
- `prepareTlas` blocks on `graphicsUseWaiter().await`, may destroy and recreate a ring slot, and marks `graphicsUse`.
- `recordBlasBuilds`, `recordTerrainCompaction`, and `recordTlasBuild` record debug scopes, micromap builds/barriers, `vkCmdBuildAccelerationStructuresKHR` (BUILD/UPDATE), `vkCmdResetQueryPool`, AS barriers, `vkCmdWriteAccelerationStructuresPropertiesKHR`, and `vkCmdCopyAccelerationStructureKHR` (COMPACT) into the caller's command buffer.
- `freeBlasScratch`, `finishTerrainCompaction`, `destroyTerrainCompaction`, and `TlasRing.destroy` free scratch buffers, opacity micromap inputs, source/compacted acceleration structures, and ring slots.

## Verification

- Run: `./gradlew test`
