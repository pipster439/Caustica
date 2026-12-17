# Caustica Final Visual & Performance Acceptance Sweep Report

- **Branch**: `fix/acceptance-issues`
- **Verified Codebase HEAD**: `7eb9be8f` (baseline reference `bb32d130`)
- **Test Platform**: Windows 11, 1920×1080 display, DLSS-RR Balanced (`1114×626` internal), 4× DLSS Frame Generation (`multiFrameCount=3`)
- **Suites Executed**:
  - `.\gradlew.bat validateShaders test --console=plain` — **36/36 SPIR-V modules validated**, all Java unit tests **PASS**
  - `python -m unittest tools.test_visual_regression -v` — **12/12 PASS**
  - `python tools/visual_regression.py run` (`regression-suite` 41 vanilla shots + 6 in-game burst MP4 segments / 98 consecutive frames + temporary SPBR `labpbr-accept` 10 shots with automatic unmount & `options.txt` cleanup)
- **Automated Regression Gate (`--strict-warn`)**: **11 / 11 PASS**, **0 RT fallback**, **0 `interpFallbackDuplicate`**, **0 leftover resource packs**

---

## 1. Automated Gate Verdict (`11 / 11 PASS`)

| Check | Verdict | Final Round-2 Metrics |
|---|---|---|
| `entity_sharpness` | **PASS** | Laplacian var = `39.1` (zombie + third-person player skin crisp) |
| `rain_grid_discontinuity` | **PASS** | sky col/row = `5.85 / 1.26`, L/R asymmetry = `1.99` |
| `temporal_flicker` | **PASS** | `emissive-wall` mean `0.67` / p995 `9.7` (was `0.815 / 10.31`); `cabin-held-still` mean `0.28` / p995 `1.1` (was `0.643 / 2.068`) |
| `exposure_and_clipping` | **PASS** | `cabin_p01 = 30.01`, `uw_p01 = 8.96`, `lava_white = 0.0002`, `max_clipHigh = 0.00%` |
| `night_water_luminance` | **PASS** | water = `32.1`, shore = `51.3`, ratio = `0.63×` |
| `perf_and_fallback` | **PASS** | 51 shots, `fallback = 0`, `interpFallbackDuplicate = 0`, GPU `10.01..30.91 ms` (30.91 ms = DLSS-RR-off 1080p raw reference), 4× FG `119.9..322.9 FPS` |
| `labpbr_guides` | **PASS** | `normal_sharp = 138.9`, `metal_spec_mean = 143.7` (SPBR-23 dry + rain-wet + DV=1/4/6) |
| `overhang_rain` | **PASS** | 5 angles (`level-a/b`, `up-a/b`, `deep`), energy `0.39..0.80`, 2-quadrant dot-matrix lattice max = `2.6`, lip ratio = `0.58` |
| `wet_cutline` | **PASS** | `DEBUG_VIEW=6` ground footprint hard-edge frac = `0.0486` (BEFORE `0.2871`) |
| `skylight_godrays` | **PASS** | 2×2 checker ratio = `1.024`, oblique shaft slope `|dx/dy| = 0.76` (BEFORE `0.07`), coverage = `1.00` |
| `video_frame_analysis` | **PASS** | 6 in-game burst MP4 segments, 98 consecutive frames @ 20 FPS — all consecutive frames clean |

---

## 2. Live-GPU A/B Diagnostics & `DEBUG_VIEW` Audit

### Available `DEBUG_VIEW` Modes (`shaders/pipelines/debug_present/main.comp.slang`)

All modes run post-display on real DLSS-RR guide buffers / pre-bloom `sceneImage` while leaving DLSS-RR and jitter active:

| Mode | Buffer / Output | Primary Diagnostic Use |
|---:|---|---|
| `0` | Final Lit + Bloom + ACES Display | Standard visual acceptance |
| `1` | Normals (`gNormal.xyz * 0.5 + 0.5`) | LabPBR `+V` normal orientation & 16×16 texel sharpness |
| `2` | Albedo (`acesCgToSrgb(gAlbedo.rgb)`) | Base color / cutout / entity albedo verification |
| `3` | Depth (`gDepth`) | Reversed-Z geometry & silhouette verification |
| `4` | Roughness (`gNormal.w`) | LabPBR `_s` roughness & rain wetness response |
| `5` | Motion (`gMotion`) | Reprojection / camera motion vectors |
| `6` | Specular (`acesCgToSrgb(gSpecAlbedo.rgb)`) | F0 reflectance, LabPBR metals, & floating-platform rain wetness footprint |
| `7` | Specular Motion (`gSpecMotion`) | Specular reflection reprojection |
| `8` | Exposure False Color | Pre-bloom `sceneImage * exposureImage` in 1-stop EV bands vs 18% grey |
| `9` | Metering Weight | Exposure histogram center + sky/emissive population weights |

### Key A/B Isolations

1. **Issue 3 (Glowstone / Lantern 1.3–1.5-block crisp outer ring + dark pedestal V-notch)**:
   - Live-GPU A/B toggled `fog.local-light-cones.enabled` ON vs OFF and compared pre-bloom `DEBUG_VIEW=8`: turning local light cones OFF eliminated the crisp arc and dark V-notch completely while leaving bloom unchanged, proving **100% that `weatherIntegrateLocalLights` (NOT bloom)** caused the artifact.
   - Root cause: `weatherGatherStaticLightsAt` selected per-face area lights (`maxStatic=2`, `max(segDistSq, 1.0)` plateau causing hard top-2 face swaps at ~1.3–1.5 blocks) with hard half-space `cosLight = saturate(dot(n, -wi))` cutoffs.
2. **Issue 2 (2×2 narrow skylight vertical fog column)**:
   - Live-GPU A/B with `fog.god-rays.enabled` OFF made the vertical column **brighter** (mean luma `123 → 166`), proving the straight-down column came from height-fog `fogSource` (`skyAmbient + sunFill`) gated by single-column integer `weatherColumnOpen`, not from `godrays.slang`.
3. **Round-1 Skylight Corner Haze Leak & Sky FFT Harmonic**:
   - Round-1's 9-tap `±2/±3` `weatherColumnOpen` leaked outdoor openness through 1-block walls into dark room corners; switching to a 1-tap center-roof early-out + 4-tap cardinal `±2` ring eliminated corner haze AND cut indoor `weatherColumnOpen` cost 9×.
   - Spectral analysis of smooth overcast skies identified a `(fy, fx) ≈ (0.3815, 0.1114)` FFT peak as the intentional `±1/255` static TPDF IGN SDR de-banding dither in `shaders/pipelines/display/main.comp.slang` (not rain or fog), informing the display-dither deadzone in `tools/visual_regression.py`.

---

## 3. Issue-by-Issue Fixes & Before / After Visual Comparisons

### Issue 1 & Issue 2: God-Ray 2×2 Checker Noise & 2×2 Narrow Skylight Oblique Shaft
- **Changes** (`fog_half_res/*`, `camera_media/main.comp.slang`, `weather.slang`, `godrays.slang`, `RtFogHalfResPipeline.java`, `RtComposite.java`):
  - Added half-res temporal accumulation (`fogHalfResHistory`, `fogHalfResHistoryDepth`, `fogHalfResHistoryNormal` with age `.w`, reusing `WorldPush.sunUv.w` for `prevFogPreExposure` with strict `isfinite && > 1e-7` guard, jitter-free reprojection, sky+depth bilinear rejection, radiometric exposure rescaling, and velocity/parallax throttling).
  - Replaced 1-column `weatherColumnOpen` with 1-tap roof check + 4-tap cardinal `±2` ring, gating surface fog source by `shelterScale` so narrow 2×2 skylights produce zero vertical fake fog column.
  - Added unbiased near-biased depth stratification, energy-normalized side-scatter `weatherShaftPhase`, and scattering-only indoor `dustBoost` in `godrays.slang` while keeping Medium strata at 3 rays (30 effective samples via temporal accumulation).
  - Fixed `camera_media` High-tier 3×3 bilateral upsample to Gaussian `sigma = 0.85` and marked rare full-res fallback helpers `[noinline]`.

![Issue 2 Before vs After](images/final_sweep/compare_issue2_skylight.jpg)

### Issue 3: Placed Glowstone & Lantern Volumetric Halo Ring
- **Changes** (`shaders/pipelines/world/weather.slang`):
  - Aggregated same-voxel static emitter faces into a single power-weighted L1-directional volumetric emitter with bounding `sourceRadius`, packed `voxelAndFlags` (reducing `WeatherLocalLightSet` from ~178 to ~71 registers), smooth flux-conserving L1 lobe (`0.25 + 0.50*d + 0.25*max(d,0)`), `segDistSq + 0.25` distance weighting, and smooth `smoothstep(1e-6, 1.5e-5, exposedLum)` cutoff.

![Issue 3 Before vs After](images/final_sweep/compare_issue3_halo.jpg)

### Issue 4: Dark Wood Cabin Yellow/Orange Firefly Speckles
- **Changes** (`shaders/pipelines/world/restir_gi.slang`, `lighting.slang`, `indirect.rgen.slang`):
  - Replaced `HALF_MAX` clamps with exposure-adaptive `restirGiMaxEstimateLuminance(preExposure)` (`min(4096, 12/preExposure)`), full clamped surface shift Jacobian (`max 4.0`), valid zero-contribution reservoir persistence (`restirGiZeroRecord`), converged spatial reuse cap, and parity clamps in `lighting.slang` and `indirect.rgen.slang` (leaving primary, mirrors, and dielectrics untouched).
  - Eliminated duplicate normal unpacks/Jacobians in `restir_gi.slang`, split exact-owner fast path, and marked `computeWaterSkyRadiance` `[noinline]` in `indirect.rgen.slang`.
  - Result: `cabin-held-still` 2-frame mean diff dropped `0.643 → 0.28` (`p995: 2.068 → 1.1`), and 12 consecutive in-game video frames recorded `firefly_px_frac_max = 0.0`.

### Issue 5: Under-Overhang Rain Wipeout & Dot-Matrix Collapse
- **Changes** (`shaders/pipelines/rain/main.comp.slang`):
  - Replaced `min()` over 7 integer interior taps with 2-point bilinear `headOpen * (0.40 + 0.60 * tailOpen)`, tuned `pow(bandT, 1.25)` depth bands (`1.6m / 8.2m / 17.4m` at Medium) with view-angle-capped fade distance, raised resolution-scaled `minStreakPx` (`5.5..14.0 * resScale`), added golden-ratio row stagger + irrational cell ratios, vectorized hashes, and added a fast bounding-box cell early-out.

![Issue 5 Before vs After](images/final_sweep/compare_issue5_overhang_rain.jpg)

### Issue 6: Floating Platform Knife-Edge Wetness Cutline (`DEBUG_VIEW=6`)
- **Changes** (`shaders/pipelines/world/rain.slang`, `shaders/pipelines/world/trace.slang`):
  - Added C2-continuous dual-kernel `rainRoofHeightmapSoftOpen` blended smoothly by roof height over `2.5..9.0` blocks and faded over `4..14` blocks at the `±128` border, combined with the vertical RT probe in `rainSkyExposureFromPosition` (0 extra RT rays, 0 temporal shimmer).
  - Guarded `rainPuddleMask` terrain-depression neighbor taps with `abs(tapTop - topY) <= 3.5` so elevated floating platforms never carve a square puddle moat around their soft shadow.

![Issue 6 Before vs After](images/final_sweep/compare_issue6_wet_penumbra_dv6.jpg)

---

## 4. Frame-by-Frame In-Game Video Analysis (98 Consecutive Frames @ 20 FPS)

Direct in-game framebuffer bursts (`VisualTestDriver.startBurst` → `ffmpeg` `libx264` CRF 16 under gitignored `run/regression/final-sweep-r2/recordings/*.mp4`) were decoded frame-by-frame via OpenCV (`cv2`), verifying temporal stability with **0.00 ms** live capture contention:

| Segment | Frames | Verdict | Key Consecutive-Frame Metrics |
|---|---:|---|---|
| `cabin-static-firefly` | 12 | **PASS** | `mean_diff = 0.015 / 0.029`, `p995 = 1.0`, `firefly_px_frac_max = 0.0` |
| `emissive-static-flicker` | 12 | **PASS** | `mean_diff = 0.193 / 0.232`, `p995 = 5.0`, `firefly_px_frac_max = 0.0028%` |
| `skylight-godrays-pan` | 16 | **PASS** | `checker_median = 0.288`, `checker_max = 0.306` (smooth oblique beam pan) |
| `mouse-whip-recovery` | 18 | **PASS** | `whip_peak_diff = 51.29` → `recovery_tail_median = 0.43` (max `0.56`, zero smear) |
| `overhang-rain-sweep` | 20 | **PASS** | `streak_energy = 0.371..0.515`, `wipe_frames = 0`, `lattice_peak_max = 0.3` |
| `sunrise-exposure-sweep` | 20 | **PASS** | `luma 0.14 → 247.84 → 109.8`, `oscillation_ratio = 0.0` (100% monotonic) |

![Overhang Rain Continuous Sweep Filmstrip](images/final_sweep/filmstrip_overhang-rain-sweep.jpg)
![Skylight Godrays Yaw Pan Filmstrip](images/final_sweep/filmstrip_skylight-godrays-pan.jpg)
![Mouse-Whip Disocclusion Recovery Filmstrip](images/final_sweep/filmstrip_mouse-whip-recovery.jpg)
![Dark-to-Sunrise Exposure Sweep Filmstrip](images/final_sweep/filmstrip_sunrise-exposure-sweep.jpg)
![Cabin Static Firefly Filmstrip](images/final_sweep/filmstrip_cabin-static-firefly.jpg)

---

## 5. Full Subsystem Deep-Audit Checklist

| Subsystem | Audited & Fixed Items | Status |
|---|---|---|
| **Volumetric Fog / Clouds / Godrays** (`weather.slang`, `godrays.slang`, `fog_half_res`, `camera_media`) | Fixed `weatherMarchDeckCloudOnlyAt` double low-deck self-shadowing (`cloudParams` passed twice), `weatherAnalyticFogSegment` `WORLD_FLAG_FOG_TAIL`-off truncation past `cloudEntry`, High-tier 3×3 bilateral tent dropping 5/9 taps, and `fogHalf`/`camMedia` VGPR pressure | **PASS** |
| **Rain / Snow / Wetness / Heightmap** (`rain/main.comp.slang`, `world/rain.slang`, `world/trace.slang`, `RtRainHeightmap.java`) | Fixed snow look-up velocity blowup, ±128 heightmap puddle depression seam, `RtRainHeightmap` camera rebase rounding & backward `gameTime` guard, and floating-platform puddle moat | **PASS** |
| **ReSTIR GI/DI & Indirect Path Tracer** (`restir_gi.slang`, `lighting.slang`, `indirect.rgen.slang`, `closest_hit.rchit.slang`) | Fixed unclamped `HALF_MAX` GI/DI luminance, survivorship bias on dark walls, missing `dist > 1e-6` / zero half-vector / `safeNormalize` guards, lazy `waterSkyRadiance` (`[noinline]`), and redundant `blockAlbedoAtlas` fetch on water/opaque | **PASS** |
| **Light Collector & Light Grid** (`RtLightCollector.java`, `RtLightGrid.java`, `RtBlockMaterials.java`) | Fixed `500 → 512` `planeKey` rounding ties, small-rect area validation, exact power conservation in `mergeCoplanarRects`, 64-bit `RtLightGrid` overflow / `MAX_PACKED_GRID_DIM = 1024` graceful `null` fallback; verified `RtBlockMaterials` LabPBR `+V` parity | **PASS** |
| **Config & Localization** (`CausticaConfig.java`, `en_us.json`, `zh_cn.json`) | Verified 204 config settings (0 duplicate keys/paths), removed duplicate `caustica.options.materials.header` in `en_us.json`, synced all 246 missing keys into `zh_cn.json` (**383/383 keys**, 0 duplicates, 100% `%s` format parity; other locales untouched) | **PASS** |

---

## 6. GPU Pass Timings & 4× DLSS-FG FPS Comparison

All measurements at 1920×1080 display, DLSS-RR Balanced (`1114×626` internal), 4× DLSS-FG active, `interpFallbackDuplicate = 0`:

| Scene | Baseline `bb32d130` (Total / 4× FG) | Round 1 `0cebb109` (Total / 4× FG) | Final Round 2 `7eb9be8f` (Total / 4× FG) | Key Pass Delta (Baseline → Final) |
|---|---|---|---|---|
| `emissive-wall-t0` | `11.81 ms` / `282.5 FPS` | `13.85 ms` / `240.5 FPS` | `12.62 ms` / `265.5 FPS` | `fogHalf 0.71→0.96`, `restirGi 0.39→0.50` |
| `cabin-held-still-t0` | `12.93 ms` / `260.3 FPS` | `14.22 ms` / `240.2 FPS` | **`12.69 ms` / `264.9 FPS`** | `indirect 9.55→9.40`, `restirGi 0.33→0.33` (**faster**) |
| `rain-night-level-t0` | `12.85 ms` / `264.6 FPS` | `15.60 ms` / `221.6 FPS` | **`12.80 ms` / `264.1 FPS`** | `indirect 7.02→6.58`, `rain 1.50→1.62` (**faster**) |
| `night-water-shore` | `11.99 ms` / `279.8 FPS` | `15.06 ms` / `227.8 FPS` | `12.19 ms` / `274.6 FPS` | `camMedia 1.30→1.33`, `indirect 6.75→6.76` |
| `zombie-player-closeup` | `10.35 ms` / `315.7 FPS` | `12.52 ms` / `268.3 FPS` | `10.53 ms` / `310.5 FPS` | `fogHalf 1.33→1.40`, `indirect 5.95→6.07` |
| `labpbr-oblique-dry` | `10.20 ms` / `318.5 FPS` | `10.95 ms` / `300.3 FPS` | `10.33 ms` / `314.6 FPS` | `fogHalf 0.93→0.76` (**faster**), `indirect 6.20→6.48` |
| `labpbr-oblique-rain-wet` | `12.14 ms` / `277.0 FPS` | `13.80 ms` / `247.4 FPS` | `12.34 ms` / `272.0 FPS` | `rain 1.42→1.44`, `fogHalf 0.89→0.71` (**faster**) |

---

## 7. Diagnostic Contact Sheets & Pre-Merge Hygiene

- Full suite diagnostic packs exported as lightweight 1280px JPEGs under `docs/reports/images/final_sweep/`:
  - `diag_godrays_halo_pack.jpg`, `diag_overhang_rain_pack.jpg`, `diag_overlook_extremes_pack.jpg`
  - `diag_emissive_pack.jpg`, `diag_cabin_pack.jpg`, `diag_rain_pack.jpg`, `diag_water_pack.jpg`, `diag_core_checks_pack.jpg`, `diag_labpbr_pack.jpg`
  - `diff_emissive-wall.jpg`, `diff_cabin-held-still.jpg`, `diff_rain-night-level.jpg`
- **SPBR & Workspace Hygiene Verified**:
  - `run/resourcepacks/` contains **0** `.zip` files; `run/options.txt` is restored to `resourcePacks:[]`.
  - Raw MP4 recordings remain strictly under gitignored `run/regression/final-sweep-r2/recordings/`.
  - `docs/reports/baselines/visual_regression_baseline.json` refreshed and verified **11/11 PASS** under `--strict-warn`.

---

## 8. Post-Review Skylight GI & God-Ray Polish

Visual review of `compare_issue2_skylight.jpg` flagged two post-Round-2 regressions in the narrow 2×2 skylight room, both fixed and verified via a full re-run of `regression-suite` (41 shots + 6 in-game burst MP4s / 98 frames, `--strict-warn` **PASS**, **0 fallback**, **0 `interpFallbackDuplicate`**):

1. **Indoor Stone-Wall GI Maze / Worm Blotches (P0)**:
   - **Root cause** (confirmed by 4-way live-GPU A/B comparing default Half-Res Q1 vs DLSS-RR OFF vs ReSTIR GI OFF vs Full-Res Q1/Q2):
     - `restirGiZeroRecord` (`W = 0` with `RESTIR_GI_RECORD_VALID`) locked empty dark-room pixels to pure black and blocked bounce-1 fallback, while geometrically rejected neighbors still incremented `mTotal` and `RESTIR_GI_MAX_PDF_RATIO = 4.0` starved cross-wall reuse.
     - Half-resolution `shadeRestirGiPrecomputed` normalized over valid neighbors even when the 2×2 block's own `baseRec` was empty (dilating isolated sparse hits into 3×3/9×9 squares) and fed correlated 2×2 clusters into DLSS-RR, which sharpened sparse single-patch GI into Turing maze patterns and ceiling speckles.
   - **Fix** (`shaders/pipelines/world/restir_gi.slang`, `RtGiReservoirBuffer.java`, `RtReservoirBufferTest.java`, `en_us.json`, `zh_cn.json`):
     - Removed `restirGiZeroRecord` (storing `restirGiEmptyRecord`), stopped geometrically rejected neighbors from inflating `mTotal` (retaining `mTotal` increments only for visibility-occluded valid neighbors), restored `RESTIR_GI_MAX_PDF_RATIO = 12.0`, guarded half-res non-owners against empty `baseRec` dilation, and upgraded Medium (`quality = 1`) to full render resolution (`1` steady-state candidate / `2` while converging, `4` spatial taps at radius `4`, `reuseStrength = 0.85`).
   - **Verified result**: `skylight_godrays` wall blotchiness dropped **11×** (`wall_blotch_grad: 14.43 → 1.32`, `wall_blotch_std: 29.99 → 4.34`, `dark_hole_frac = 0.0`), `cabin-held-still` stayed spotless (`mean_diff = 0.25`, `p995 = 1.2`, `0` firefly pixels across all 12 consecutive frames), and `skylight-oblique-godrays` runs at `12.50 ms` (`restirGi = 1.26 ms`, `fogHalf = 0.49 ms`, `camMedia = 0.27 ms`, `268.1 FPS` 4× DLSS-FG).

2. **Diagonal God-Ray "Caterpillar / Bamboo-Joint" Edge Banding (P1)**:
   - **Root cause**: Balanced `godrays.slang` used only 3 uniform strata on `< 20`-block indoor spans paired with a single shared IGN `weatherBlueNoiseJitter` whose diagonal spatial period aliased into periodic rings under 10-frame EMA, amplified by `dustBoost = 1.85×` and 2×2 bilinear upsampling at Medium `halfQuality = 1`.
   - **Fix** (`shaders/pipelines/world/godrays.slang`, `shaders/pipelines/camera_media/main.comp.slang`):
     - Increased indoor sheltered short-span (`< 36` blocks) god-ray strata (`4 / 6 / 10` Low/Med/High; long outdoor spans unchanged at `2 / 3 / 6`), replaced the shared IGN jitter with a per-stratum hash-seeded golden-ratio temporal sequence, converged `dustBoost` to `1.0 + 0.30 * (caveSigma / sigma)`, and enabled the 3×3 Gaussian bilateral upsample (`sigma = 1.05`) at Medium and High (`halfQuality >= 1`).
   - **Verified result**: Diagonal shaft edges are smooth and translucent across both static (`checker_ratio = 0.979`, `slope = 0.83`, `coverage = 0.99`) and 16-frame yaw-pan captures (`filmstrip_skylight-godrays-pan.jpg`).

3. **Automated GI Blotchiness Regression Gate (`tools/visual_regression.py`, `tools/test_visual_regression.py`)**:
   - Added scale-invariant plane-detrended `wall_blotchiness()` checking `resid_grad` (`warn = 4.5 / fail = 7.5`), `resid_std` (`warn = 9.0 / fail = 15.0`), and relative-to-baseline ratio (`warn = 1.8× / fail = 2.5×`) inside `_check_skylight_godrays`. Verified **FAIL** on archived Round-2 (`14.43 / 29.99`), **PASS** on final Round-4 (`1.32 / 4.34`), and **13/13 PASS** in `tools/test_visual_regression.py`.
