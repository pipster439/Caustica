---
name: caustica-visual-acceptance
description: >-
  Run Caustica's automated live-GPU visual acceptance and regression suites, collect
  RtGpuProfiler pass timings and 4x DLSS-FG FPS metrics, generate diagnostic packs and
  automated PASS/WARN/FAIL verdicts via tools/visual_regression.py, enforce cross-module
  regression rules, and export lightweight reports on Windows. Use when verifying shader/RT
  visual fixes, benchmarking DLSS-RR/FG performance, or adding scenarios to VisualTestDriver.
---

# Caustica Visual & Performance Acceptance Workflow

## 1. Fast Shader & Incremental Test Validation

Run incremental checks before launching the live client:

```powershell
# Incremental SPIR-V compile + validation (36 modules)
.\gradlew.bat validateShaders --console=plain

# Targeted unit tests (avoid full suite during iteration)
.\gradlew.bat test --tests "dev.comfyfluffy.caustica.rt.terrain.RtLight*" --console=plain

# Python visual-regression suite unit tests
python -m unittest tools.test_visual_regression -v
```

### Shader & Tooling Gotchas
- **Slang `inout` l-values**: Functions taking `inout uint` (e.g., `pcg(inout uint)`) reject r-value expressions (`E30047`). Bind to a local `uint` variable first.
- **Display LUT baking**: `tools/bake_display_lut.py` requires `PyOpenColorIO`, which is not installed in the default local Python environment. Prefer GPU-side filtering adjustments in `shaders/pipelines/display/main.comp.slang` unless OCIO is explicitly installed.

## 2. One-Click Semi-Automated Visual Regression Suite (`tools/visual_regression.py`)

Prefer the unified Python runner over ad-hoc manual runs — it runs `regression-suite` (22 vanilla shots) and optional `labpbr-accept` (10 SPBR shots with automatic temporary mount & cleanup), parses `run/logs/latest.log` into `telemetry.json`, builds diagnostic contact sheets + 10× frame-diff heatmaps, and evaluates 7 automated `PASS / WARN / FAIL` checks:

```powershell
# Full live-GPU regression (vanilla + optional temporary SPBR pack; auto-cleans SPBR zip in finally)
python tools/visual_regression.py run `
  --out-dir run/regression/latest `
  --spbr-zip "C:\Users\ROG\Downloads\Compressed\SPBR-23.zip" `
  --baseline docs/reports/baselines/visual_regression_baseline.json

# Vanilla-only regression (skips LabPBR cleanly if SPBR zip is unavailable)
python tools/visual_regression.py run `
  --out-dir run/regression/latest `
  --baseline docs/reports/baselines/visual_regression_baseline.json

# Fast offline re-analysis on an archived run directory
python tools/visual_regression.py analyze `
  --run-dir run/regression/latest `
  --baseline docs/reports/baselines/visual_regression_baseline.json
```

### Mandatory Acceptance Scenario Matrix

| Scenario (`-Dcaustica.visualTest=`) | Quality Tier | Coverage (Historical Pitfalls) |
|---|---|---|
| `regression-suite` (22 shots, default via `visual_regression.py`) | `1` (`1114x626`, default) | Consolidated gate covering: large heterochromatic emitters (6×6 lava + glowstone + sea lantern) with 2-frame static diff, `DEBUG_VIEW=8` exposure false-color, DLSS-RR-off raw frame, and lava close-up (`01`–`05`); enclosed wood cabin held glowstone still (2-frame diff + false-color), rapid yaw spin disocclusion, held-light lookdown no-self-shadow, and placed-lantern real player torso shadow (`06`–`11`); night rain multi-angle (2-frame diff, angled, offhand glowstone sky) + daylight floating stone ledge vertical wetness (`12`–`16`); night water shore, night underwater (+ false-color), drift-free spectator half-waterline, and daylight underwater caustics (`17`–`21`); zombie + third-person player skin sharpness (`22`). |
| `labpbr-accept` (10 shots, via `--spbr-zip`) | `1` (`1114x626`, default) | Dry vs. rain-wet oblique grazing & close-up LabPBR panels (`stone_bricks`, `cobblestone`, `oak_planks`, `iron_block`, `gold_block`, `copper_block`, `bricks`, `glass`, `light_blue_stained_glass`): normal Y-axis orientation, 16×16 `_n`/`_s` crispness with zero UV seams, wet normal preservation, plus `DEBUG_VIEW=1` (Normals), `4` (Roughness), and `6` (Specular reflectance) in both dry and wet states. |
| `visual-polish-accept` (6 shots) | `0` (`960x540`) | Same-baseline GPU/4x-FG performance comparison against `REPORT_VISUAL_POLISH.md`, storm clouds (`02`), night rain puddles (`03`), underwater caustics (`04`), indoor held lights (`05`–`06`). |
| `round3-accept` (14 shots) | `1` (`1114x626`, default) | Targeted Round 3 acceptance set including `snow-night-sky` (`snowy_plains`). |

### DLSS-RR Quality Index Mapping
`run/config/caustica.toml` defaults to **Balanced (1114×626)** unless overridden via `--dlss-quality` or `-Dcaustica.rt.dlssRr.quality`:

| `-Dcaustica.rt.dlssRr.quality` | Tier | Internal Render (at 1080p display) |
|---|---|---|
| `0` | Performance | `960x540` |
| `1` | Balanced (default) | `1114x626` |
| `2` | Quality | `1280x720` |

## 3. Cross-Module Mandatory Regression Matrix（跨模块连带必测规则）

Whenever touching shared infrastructure, run all linked checks below — never verify only the single feature you edited:

| Modified Shared Subsystem | Mandatory Linked Regression Targets | Key Automated Checks / Diagnostic Packs |
|---|---|---|
| **Shared sampler / UV sharpening** (`atlasSampler`, `VK_FILTER_LINEAR`, `sharpTexelUv`, `sharpBlockAtlasUv`, `sharpMaterialPageUv`, `RtBlockMaterials`) | 1. Opaque/cutout block albedos<br>2. Emissive heuristic masks (`sea_lantern`, `glowstone`)<br>3. Entity/player skins (`zombie-player-closeup`)<br>4. LabPBR `_n`/`_s` pages (`labpbr-accept` + `DEBUG_VIEW=1/4/6`) | `entity_sharpness`, `labpbr_guides`, `diag_emissive_pack.jpg`, `diag_core_checks_pack.jpg`, `diag_labpbr_pack.jpg` |
| **Exposure / Volumetric Fog / Water Scattering** (`exposure_*`, `RtComposite` EV bias, `weather.slang`, `fog_half_res`, `camera_media`, `water.slang`, `waterSkyRadiance`) | 1. Enclosed wood cabin black level (`cabin-held-still`)<br>2. Night water shore, night underwater (+ false-color), and half-waterline seam (`17`–`20`)<br>3. Daylight underwater caustics (`21`)<br>4. Offhand glowstone rain sky (`15`) | `exposure_and_clipping`, `night_water_luminance`, `diag_cabin_pack.jpg`, `diag_water_pack.jpg` |
| **Light Collection / RIS / ReSTIR / Dynamic Lights** (`RtLightCollector`, `RtLightGrid`, `ris_pool`, `lighting.slang`, `restir_gi.slang`, `dynamic_lights.slang`, `indirect.rgen.slang` NEE/RIS gating) | 1. Large heterochromatic emitters wall (`emissive-wall` t0/t1, `DEBUG_VIEW=8`, DLSS-RR-off raw) + `lava-closeup`<br>2. Rapid yaw spin disocclusion (`cabin-held-spin`)<br>3. Held glowstone lookdown (no self-shadow) vs. placed lantern real player shadow (`10`–`11`)<br>4. Polished metal sun NEE vs. puddle emitter reflection (`labpbr-accept`, `rain-night-level`) | `temporal_flicker`, `exposure_and_clipping`, `perf_and_fallback`, `diag_emissive_pack.jpg`, `diag_cabin_pack.jpg` |
| **Precipitation / Surface Wetness / Weather** (`rain/main.comp.slang`, `world/rain.slang`, `world/weather.slang`, `godrays.slang`) | 1. Night rain multi-angle (`level` t0/t1, `angled`, `sky`)<br>2. Floating stone ledge vertical side & underside wetness + puddle reflections (`16`)<br>3. Dry vs. wet LabPBR normal relief (`labpbr-accept` `01/04/09/10`)<br>4. `visual-polish-accept` storm clouds & night puddles (`02`–`03`) | `rain_grid_discontinuity`, `perf_and_fallback`, `diag_rain_pack.jpg`, `diag_labpbr_pack.jpg` |

## 4. Mandatory Sanity Checks & Pre-Merge Hygiene

1. **Zero silent RT fallback**: `perf_and_fallback` fails immediately if any shot lacks `RT GPU timings` or any RT exception/fallback appears in `latest.log`.
2. **4x DLSS-FG health**: Confirm `interpFallbackDuplicate=0` across every shot.
3. **Inspect diagnostic packs**: Always inspect generated `diag_*_pack.jpg` contact sheets and `diff_*.jpg` 10× heatmaps alongside automated `PASS/WARN/FAIL` verdicts, plus `DEBUG_VIEW=1/4/6/8` when testing LabPBR, wetness, or exposure.
4. **Temporary SPBR/LabPBR zip hygiene (CRITICAL before merge or vanilla runs)**:
   - Confirm **zero** `.zip` resource packs exist in tracked or staged paths (`git status --ignored -s`).
   - Verify `run/resourcepacks/` has no leftover temporary `SPBR-*.zip` and `run/options.txt` is restored to `resourcePacks:[]` (using case-sensitive `^resourcePacks:` matching so `incompatibleResourcePacks:[]` is untouched). `tools/visual_regression.py run` enforces this automatically in a `finally:` block unless `--keep-spbr` is passed.

## 5. Authoring `VisualTestDriver` Scenarios Safely

- **Minecraft `/fill` 32,768-block limit**: A single `/fill` command silently fails if `(dx * dy * dz) > 32768`, leaving stale structures blocking subsequent shots. Split large clears into chunks of `<= 32,768` blocks.
- **Drift-free waterline camera**: Use `gamemode spectator` strictly around half-waterline shots (`night-water-halfline`) so creative water buoyancy/sinking momentum cannot pull the camera underwater, then restore `gamemode creative` immediately after.
- **Keep report images lightweight**: Export report images and diagnostic contact sheets under `docs/reports/images/` as 1280px-wide JPEGs (quality 86–88) rather than committing multi-MB 1080p PNGs.
