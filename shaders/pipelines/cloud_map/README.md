# Cloud Transmittance Map Pipeline
Per-frame top-down cloud transmittance map computed after the primary trace and before the half-res fog and indirect passes. `main.comp.slang` dispatches an 8x8 compute grid over a 128x128 (Low map quality) or 256x256 (Medium/High) RGBA16F storage image covering the 4096-block periodic cloud domain within `WEATHER_CLOUD_MAP_RADIUS` (512 blocks) of the camera.

## Interface
- **Push constants**: `WorldPushConstants` (`pc.worldPushAddr` points at the frame's `WorldPush`).
- **Bindings (set 0)**:
  - 0 `cloudMapOut` (`rgba16f`, storage): `r` = low-deck transmittance, `g` = high-deck transmittance, `b` = combined `r * g`, `a` = 1.
  - 1 `transmittanceLut` (sampler): sky transmittance LUT used by `dominantCelestialLight` to pick the frame's sun/moon direction.

## Behavior
- The map is centered on the camera's wrapped cloud domain XZ (`weatherCloudMapCenterDomain`) and samples the same periodic cloud density (`weatherCloudDensityPrepared`) used by the visible cloud march, so map shadows stay aligned with the rendered clouds. Prepared per-deck `WeatherCloudParams` are built once per texel and reused by both decks' midpoint marches.
- Reference height `weatherCloudMapReferenceY` sits 4 blocks below the lowest enabled cloud deck. Each texel marches the low and high decks toward the dominant light with `weatherCloudMapDeckTransmittancePrepared` (midpoint sampling, 4/8/12 steps by map quality tier, default Low 128x128/4 steps). The bake uses the two-octave density path so its cost stays bounded regardless of the fast-high toggle.
- Disabled map control, zero cloud light budget, non-Earth sky modes, and lights at or below the horizon fill the map with white transmittance so consumers fall back cleanly.
- The image is single-buffered: the dispatch and every consumer run in the same command buffer, with a compute-to-compute/ray-tracing shader barrier after the dispatch. The dispatch is recorded after the primary trace because only the half-resolution fog compute pass and the indirect raygen sample the map. `RtCloudMapPipeline.ensureResources` recreates the image when the map quality tier changes.

## Verification
- Run: `./gradlew test`
- Shader compilation: `./gradlew compileShaders`
- Visual A/B: `-Dcaustica.visualTest=perf-fog-clouds`
