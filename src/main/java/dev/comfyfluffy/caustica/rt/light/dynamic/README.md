# Dynamic Light Sources

## Overview

This package collects, filters, accumulates, packs, and uploads per-frame dynamic point light sources (held items, dropped items, burning entities, mobs, and projectiles) into a ring of persistently mapped GPU storage buffers for the ray tracing pipeline.

## Interface

- `DynamicLightProfile`: Immutable record `(intensityCd, radiusBlocks, r, g, b, waterSensitive)` describing a source's candela intensity, radius in blocks, ACEScg chromaticity, and water-extinguishing behavior.
- `DynamicLightSourceId`: Stable non-zero 64-bit mixed-hash identifier factory (`held(UUID, int)`, `dropped(UUID)`, `burning(UUID)`, `entity(int, UUID)`) with source-kind constants `KIND_HELD=1`, `KIND_DROPPED=2`, `KIND_BURNING=3`, `KIND_MOB=4`, `KIND_PROJECTILE=5`.
- `DynamicLightFlags`: Bitfield constants (`ACTIVE`, `WATER_SENSITIVE`, `FADING`, `SOURCE_HELD`, `SOURCE_DROPPED`, `SOURCE_BURNING`, `SOURCE_MOB`, `SOURCE_PROJECTILE`, `SOURCE_RADIUS_SHIFT=8`, `SOURCE_RADIUS_MASK`, `SOURCE_RADIUS_QUANTIZATION=0.01f`, `MAX_SOURCE_RADIUS`, `STATE_FADE_ACTIVE`) and `packSourceRadius(int, float)` / `unpackSourceRadius(int)`.
- `DynamicLightPacker`: 32-byte std430 record packer (`BYTES=32`, `POSITION_OFFSET=0`, `RADIUS_OFFSET=12`, `INTENSITY_OFFSET=16`, `FLAGS_OFFSET=28`) with `write(ByteBuffer, ...)`.
- `DynamicLightRules`: Source profile lookup and attenuation helpers (`UNDERWATER_FADE_DEPTH=0.75f`, `BURNING_ENTITY`, `EntityLightProfile`, `itemProfile`, `entityProfile`, `underwaterFade`, `isWaterSensitiveBlock`).
- `DynamicLightAccumulator`: Allocation-free bounded accumulator (`MAX_CAPACITY=256`, `MAX_INTENSITY_CD=100000.0f`, `MIN_RADIUS=0.25f`, `MAX_RADIUS=64.0f`, `MIN_BRIGHTNESS=0.0f`, `MAX_BRIGHTNESS=4.0f`, `MIN_RANGE_MULTIPLIER=0.25f`, `MAX_RANGE_MULTIPLIER=4.0f`) with `begin(...)`, `offer(...)`, `count()`, `limit()`, `fadeActive()`, and `writeTo(ByteBuffer)`.
- `DynamicLightCollector`: Render-thread scene scanner (`collect(ClientLevel, ...)`) returning a populated `DynamicLightAccumulator` for the camera view.
- `RtDynamicLightBuffer`: GPU ring buffer manager (`RING_SIZE=4`, `CAPACITY=DynamicLightAccumulator.MAX_CAPACITY`, `BYTES=CAPACITY * DynamicLightPacker.BYTES`) exposing `update(...)`, `bufferAddress()`, `count()`, `capacity()`, `active()`, `fadeActive()`, `stateFlags()`, `generation()`, and `destroy()`.

## Invariants

- `DynamicLightAccumulator` stores positions relative to the terrain origin (`world - origin`) while measuring camera distance in world space; `begin` clamps `limit` to `[0, 256]`, zeroes `limit` on any non-finite camera/origin coordinate, clamps brightness to `[0, 4]` and `rangeMultiplier` to `[0.25, 4]` (defaulting brightness `0` and multiplier `1.0` on non-finite input).
- `DynamicLightAccumulator.offer` rejects null profiles, `limit <= 0`, non-finite world coordinates, non-finite/non-positive intensity scale, fade, or intensity, negative/non-finite exclusion radius, and duplicate source IDs; clamps intensity to `MAX_INTENSITY_CD` and radius to `[MIN_RADIUS, MAX_RADIUS]`.
- When capacity is full, `DynamicLightAccumulator` evicts the farthest source by squared distance (ties broken by smaller source ID); a new candidate replaces the farthest slot only if closer or equal distance with smaller ID.
- `DynamicLightAccumulator` normalizes RGB by ACEScg luminance weights (`0.27222872`, `0.67408177`, `0.05368952`) when luminance `> 1e-6`, sets `ACTIVE` plus `WATER_SENSITIVE`/`FADING` (`fade < 0.999f`), and packs exclusion radius into the high byte.
- `DynamicLightAccumulator.writeTo` requires `dst.capacity() >= count * 32` (else `IllegalArgumentException`) and sorts retained sources by distance then ID ascending before writing.
- `DynamicLightPacker` enforces the 32-byte std430 layout (`float3` position at 0, `radius` at 12, `float3` intensity at 16, `uint` flags at 28) and bounds-checks `offset` in `[0, capacity - 32]`.
- `DynamicLightFlags.packSourceRadius` rejects non-finite/negative radii and clamps quantized radius to `0..255` while preserving low-byte flags.
- `DynamicLightProfile` requires finite `intensityCd >= 0`, finite `radiusBlocks > 0`, and finite chromaticity components.
- `DynamicLightCollector.collect` must run on the render thread, skips removed/spectator/dead players and removed/dead entities, culls sources beyond 128 blocks from the camera, and clamps `partialTick` to `[0, 1]`.
- Held lights are placed at `eye + forward * 0.65 ± right * 0.35` with `-0.18` Y offset and `0.22` exclusion radius; entity lights at `y + bbHeight + 0.05` with bounding-radius-plus-`0.08` exclusion radius; stacked item count scales intensity by `1.0 + min(0.2 * (count - 1), 1.0)`.
- Water fade applies only when `profile.waterSensitive()`, `underwaterExtinguish` is enabled, and the source position is underwater; `underwaterFade` returns `1.0` unless active, `0.0` at depth `>= 0.75`, and smoothsteps between.
- `DynamicLightRules.itemProfile` applies explicit lookups only to emitting block items (or explicit non-block entries); fallback block items use `intensity = 1.25 * light^2` and `radius = 3.5 + 0.75 * light` with light clamped to `<= 15`. IDs without a namespace normalize to `minecraft:`.
- `DynamicLightSourceId.of` guarantees a non-zero 64-bit hash (zero maps to `1`).
- `RtDynamicLightBuffer.update` must run on the render thread after `GraphicsUse` reservation and before world push constants are written; it throws `IllegalStateException` if destroyed and `NullPointerException` on null arguments.
- When dynamic lights are disabled, `maxCount <= 0`, or `level == null`, `RtDynamicLightBuffer` clears published state without rotating the ring; `bufferAddress()` and `count()` return `0` when inactive.
- Ring slots rotate across `RING_SIZE=4` buffers and are reused only after `graphicsUseWaiter.await(slot.graphicsUse)` confirms the prior consuming frame completed; `generation` increments modulo 31 bits on active updates.
- `RtDynamicLightBuffer.destroy` is idempotent and assumes the Vulkan device is already idle.

## Side Effects

- `DynamicLightCollector` reads client delta tracker state, iterates level players and `entitiesForRendering` on the render thread, mutates the internal accumulator, identity-keyed rule caches, and a shared `MutableBlockPos` during fluid checks.
- `DynamicLightAccumulator.writeTo` sorts internal arrays in place and writes packed records into the caller's `ByteBuffer`.
- `DynamicLightPacker.write` writes directly to absolute offsets in the caller's `ByteBuffer` without modifying buffer position.
- `RtDynamicLightBuffer` allocates Vulkan host-visible storage buffers via `RtContext.createBuffer`, maps them with `MemoryUtil.memByteBuffer`, flushes written mapped ranges via `slot.buffer.flush`, marks graphics timeline tokens, and blocks on `graphicsUseWaiter.await`.
- `RtDynamicLightBuffer.destroy` calls `slot.buffer.destroy` on all ring slots and clears internal ring/published state.
- `DynamicLightRules` static initialization builds unmodifiable item and entity profile maps.

## Verification

- Run: `./gradlew test`
