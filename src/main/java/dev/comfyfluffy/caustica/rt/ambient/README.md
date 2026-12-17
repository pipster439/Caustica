# Ambient Particles and Effects (`rt.ambient`)

## Overview

This package simulates client-side ambient environmental particles (falling leaves, nighttime fireflies, waterfall mist, cave ceiling drips, and water ripples), classifies host blocks, emits dynamic light offers for fireflies, and publishes a 4-slot ring GPU storage buffer of active ripples and volumetric mist sources consumed by `shaders/pipelines/world/ambient_effects.slang`.

## Interface

- `AmbientParticles`: Pure classification, color, and motion helper facade (`KIND_LEAF=0`, `KIND_FIREFLY=1`, `KIND_MIST=2`, `KIND_DRIP=3`, `KIND_COUNT=4`, `MAX_LEAVES_LOW=48`, `MAX_LEAVES_HIGH=160`, `MAX_FIREFLIES=36`, `MAX_MIST_PUFFS=96`, `MAX_DRIP_DROPS=48`, `MAX_RIPPLES=32`, `MAX_MIST_SOURCES=24`, `RIPPLE_LIFETIME_SECONDS=2.4f`, `FIREFLY_LIGHT_INTENSITY_CD=1.4f`, `FIREFLY_LIGHT_RADIUS_BLOCKS=3.4f`, `isLeafPath`, `isFireflyHostPath`, `leafTintRgb`, `leafArgb`, `fireflyPulse`, `leafFlutter`, `dripFallDistance`, `isWaterfallColumnPath`, `wrapWaterCoordinate`).
- `AmbientParticleSystem`: Singleton `INSTANCE` render-thread simulator exposing `TASK_LEAVES=1`, `TASK_HOSTS=2`, `TASK_WATER=4`, `TASK_CEILING=8`, nested `Sprite`, `blockPath`, `isLeafState`, `isFireflyHostState`, `isWaterState`, `isOpaqueCeilingState`, `update`, `reset`, `spriteCount`, `sprite`, `lightOffers`, `rippleOutputs`, `mistOutputs`, `hasMist`, `hasRipples`, `leafCount`, `fireflyCount`, `mistPuffCount`, `dripCount`, `rippleCount`, `mistSourceCount`, `anchorCount`, `scanTaskCount`, `scanBudgetUsedLastFrame`, and `debugSummary`.
- `RtAmbientEffectsBuffer`: 4-slot ring-published Vulkan storage buffer (`RING_SIZE=4`, `MAX_RIPPLES=32`, `MAX_MIST=24`, `HEADER_BYTES=16`, `RIPPLE_STRIDE_BYTES=32`, `MIST_STRIDE_BYTES=32`, `RIPPLE_BASE=16`, `MIST_BASE=1040`, `BYTES=1808`, nested records `Ripple` and `Mist`, `update`, `bufferAddress`, `active`, `hasMist`, `hasRipples`, `rippleCount`, `mistCount`, `clearPublishedState`, `destroy`).

## Invariants

- `AmbientParticles`: `isLeafPath` matches only `"leaves"` or `*_leaves` (rejecting `potted_*`); `isFireflyHostPath` excludes `potted_*`, `*_leaves`, and `"lily_pad"`; `fireflyPulse` clamps to `[0.08f, 1.0f]`; `dripFallDistance` uses closed-form gravity with linear drag (`g = 9.8`, `k = 1.7`) and returns `0.0f` for `!(age > 0.0f)`; `wrapWaterCoordinate` maps coordinates into periodic `[0.0, 4096.0)`.
- `AmbientParticleSystem`: Single-threaded render-thread simulator; clears all pools/anchors/outputs when disabled, `level == null`, or level changes; caps `dt <= 0.1f` and wraps `simTime` at `3600.0f`. Enforces per-frame block scan budget (`2048`/`4096`/`6144` blocks by quality) over at most `MAX_SCAN_TASKS = 384` nearest sections, bounded anchor pools (`64` leaves, `48` fireflies, `8` waterfalls, `16` drips), and bounded particle pools (`MAX_LEAVES_HIGH = 160`, `MAX_FIREFLIES = 36`, `MAX_MIST_PUFFS = 96`, `MAX_DRIP_DROPS = 48`, `MAX_RIPPLES = 32`, `MAX_MIST_SOURCES = 24`).
- `AmbientParticleSystem` fireflies emit self-illumination at `FIREFLY_EMISSION_CD_M2 = 4.5f` (`emission = 4.5f * pulse * night`) and publish dynamic light offers using `FIREFLY_PROFILE` (`FIREFLY_LIGHT_INTENSITY_CD = 1.4f`, `FIREFLY_LIGHT_RADIUS_BLOCKS = 3.4f`) with stable slots in `[0, 36)` only while within radius.
- `RtAmbientEffectsBuffer`: `update` asserts render thread and `!destroyed`, clamps published counts to `MAX_RIPPLES` / `MAX_MIST`, clears `publishedAddress = 0L` when both are empty, awaits prior `slot.graphicsUse` via `graphicsUseWaiter` before writing 1808 bytes in std430 layout (ripples wrapped via `wrapWaterCoordinate`, mist rebased by `terrainOrigin`), flushes mapped memory, and cleans up partial buffers on allocation failure. `destroy` is idempotent.

## Side Effects

- `AmbientParticleSystem` reads `CausticaConfig.Rt.World.AmbientParticles.*` and `ClientLevel` chunk/block/fluid/sky state, caches block registry paths in `PATH_CACHE`, and mutates singleton anchor/particle/sprite/output pools.
- `RtAmbientEffectsBuffer` lazily allocates and destroys 4 persistently mapped Vulkan storage buffers via `RtContext.createBuffer`, waits on GPU timeline uses, writes and flushes host-mapped memory, and updates published BDA state.

## Verification

- Run: `./gradlew test`
