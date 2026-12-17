# Developer Tooling (tools)

## Overview

Python utilities for Caustica's ACES 2.0 display color management and EXR inspection. The package contains:

- `bake_display_lut.py`: Bakes the ray tracer's ACES display-transform 3D LUTs (`CLUT` binary format) into `src/main/resources/caustica/color/luts/` and imports normalized log-shaper `.cube` files as the default look package's scene-referred LMT (`src/main/resources/caustica/color/looks/default/lmt.bin`).
- `inspect_exr.py`: Reads the header of a Caustica F2 EXR file without decoding pixel data and prints its dimensions, channel names, and Caustica exposure/recovery metadata.
- `visual_regression.py`: Semi-automated live-GPU visual regression runner (`run` / `analyze`), telemetry parser, direct in-game burst MP4 encoder + frame-by-frame video analyzer, diagnostic contact-sheet / filmstrip / 10× frame-diff heatmap builder, and 11-check PASS/WARN/FAIL assertion suite with automatic temporary SPBR zip mount/cleanup.
- `__init__.py`: Package marker with no exported symbols.
- `test_bake_display_lut.py`: Unit tests covering the baked `lmt.bin` header/payload invariants and `.cube` shaper importer validation.
- `test_visual_regression.py`: Unit tests covering `visual_regression.py` log parsing, grid-discontinuity detection, and PASS/WARN/FAIL metric assertions.

## Interface

- **Constants (`bake_display_lut.py`)**:
  - `OCIO_BUILTIN_CONFIG` (`[bake_display_lut.py:OCIO_BUILTIN_CONFIG]`): Pinned builtin OCIO config name `"cg-config-v4.0.0_aces-v2.0_ocio-v2.5"`.
  - `SOURCE_SPACE` (`[bake_display_lut.py:SOURCE_SPACE]`): Scene-linear input color space `"ACEScg"` (AP1/D60).
  - `SHAPER_LO_STOPS` / `SHAPER_HI_STOPS` (`[bake_display_lut.py:SHAPER_LO_STOPS]`, `[bake_display_lut.py:SHAPER_HI_STOPS]`): Log2 shaper bounds `-12.0` to `+12.0` stops relative to linear `1.0`.
  - `LUT_SIZE` (`[bake_display_lut.py:LUT_SIZE]`): Grid resolution `65` samples per axis (`65^3` texels).
  - `OUT_DIR` (`[bake_display_lut.py:OUT_DIR]`): Output directory `src/main/resources/caustica/color/luts`.
  - `LOOK_PACKAGE_DIR` (`[bake_display_lut.py:LOOK_PACKAGE_DIR]`): Default look package directory `src/main/resources/caustica/color/looks/default`.
  - `HDR_REC2020_NITS` (`[bake_display_lut.py:HDR_REC2020_NITS]`): HDR mastering peak targets `[500, 1000, 2000, 4000]` nits.
  - `LUTS` (`[bake_display_lut.py:LUTS]`): Five transform specifications: `sdr_aces2_rec709` (OCIO display/view `("sRGB - Display", "ACES 2.0 - SDR 100 nits (Rec.709)")`) plus `hdr_aces2_rec2020_{nits}nit` for each value in `HDR_REC2020_NITS`.
- **Functions (`bake_display_lut.py`)**:
  - `shaper_axis(size)` (`[bake_display_lut.py:shaper_axis]`): Returns `size` `float64` linear values exponentially (`np.exp2`) spaced from `SHAPER_LO_STOPS` to `SHAPER_HI_STOPS`.
  - `make_processor(cfg, spec)` (`[bake_display_lut.py:make_processor]`): Returns an OCIO default CPU processor from either `spec["display_view"]` or a `GroupTransform` built from `spec["builtin_chain"]` (`"colorspace"` or `"builtin"` steps; raises `ValueError` for unknown step kinds).
  - `read_shaper_cube(path)` (`[bake_display_lut.py:read_shaper_cube]`): Parses a normalized 3D `.cube` file and returns `(size, rgb, title)` where `rgb` is `float32` shaped `(size, size, size, 3)` in R-fastest, G-next, B-slowest order.
  - `bake_one(cfg, spec, size)` (`[bake_display_lut.py:bake_one]`): Evaluates the processor across a `(size, size, size, 3)` shaper meshgrid and returns clipped `[0.0, 1.0]` `float32` RGB values.
  - `write_lut(path, size, rgb)` (`[bake_display_lut.py:write_lut]`): Appends alpha `1.0` and writes a self-describing little-endian `CLUT` v1 binary file (`b"CLUT"`, uint32 version, uint32 size, float32 `SHAPER_LO_STOPS`, float32 `SHAPER_HI_STOPS`, RGBA16F `float16` payload).
  - `main()` (`[bake_display_lut.py:main]`): CLI entry point; accepts optional `--import-lmt PATH` (`[bake_display_lut.py:--import-lmt]`) to import a normalized `.cube` into `LOOK_PACKAGE_DIR / "lmt.bin"`, or bakes all `LUTS` into `OUT_DIR / "<name>.bin"` when omitted.
- **Constants & functions (`inspect_exr.py`)**:
  - `CAUSTICA_KEYS` (`[inspect_exr.py:CAUSTICA_KEYS]`): Tuple of 12 EXR header keys (`causticaColorSpace`, `causticaEncoding`, `causticaRecovery`, `causticaPreExposure`, `causticaResidualExposure`, `causticaAbsoluteExposure`, `causticaExposureMode`, `causticaEvScene`, `causticaEvTarget`, `causticaEvApplied`, `causticaLookIntent`, `causticaFrame`).
  - `main()` (`[inspect_exr.py:main]`): CLI entry point accepting positional `image` (`Path`); prints `width x height` computed from `dataWindow`, channel names, and present `CAUSTICA_KEYS` values.

## Invariants

- **Shaper range parity**: `SHAPER_LO_STOPS` (`-12.0`) and `SHAPER_HI_STOPS` (`12.0`) match `LOG_MIN`/`LOG_MAX` in `shaders/pipelines/exposure_hist/main.comp.slang` and `shaders/pipelines/exposure_resolve/main.comp.slang`; input is exposed scene-linear radiance that may exceed `1.0` (`[bake_display_lut.py:SHAPER_LO_STOPS]`, `[bake_display_lut.py:SHAPER_HI_STOPS]`). Regenerate baked LUTs whenever these bounds, `LUT_SIZE`, or `LUTS` change (`[bake_display_lut.py:LUT_SIZE]`, `[bake_display_lut.py:LUTS]`).
- **Source color space**: `SOURCE_SPACE` is `"ACEScg"` (AP1/D60), matching the renderer's exposed scene-linear working space (`[bake_display_lut.py:SOURCE_SPACE]`).
- **HDR builtin chain**: `hdr_aces2_rec2020_{nits}nit` LUTs compose `ACEScg -> ACES2065-1`, `ACES-OUTPUT - ACES2065-1_to_CIE-XYZ-D65 - HDR-{nits}nit-REC2020_2.0`, and `DISPLAY - CIE-XYZ-D65_to_REC.2100-PQ` directly so output matches `VK_COLOR_SPACE_HDR10_ST2084_EXT` (BT.2020 + ST.2084/PQ) without a separate gamut or PQ encode step (`[bake_display_lut.py:LUTS]`, `[bake_display_lut.py:make_processor]`).
- **Normalized cube domain**: `read_shaper_cube` requires `LUT_3D_SIZE >= 2`, rejects `LUT_1D_SIZE`, requires exactly `size^3` RGB rows, requires `DOMAIN_MIN` ~ `0 0 0` and `DOMAIN_MAX` ~ `1 1 1`, and requires finite outputs within `[0.0, 1.0]` (`[bake_display_lut.py:read_shaper_cube]`).
- **Texel ordering**: Both `read_shaper_cube` and `bake_one` use R-fastest, G-next, B-slowest layout in shape `(size, size, size, 3)` so axis 0 is the contiguous R run matching `VkBufferImageCopy` row-major 3D extent `(N,N,N)` and `lutTexCoord()` texCoord order in `shaders/pipelines/display/main.comp.slang` (`[bake_display_lut.py:bake_one]`, `[bake_display_lut.py:read_shaper_cube]`).
- **Binary format & payload**: `write_lut` writes a 20-byte little-endian header (`b"CLUT"`, version `1`, `size`, `SHAPER_LO_STOPS`, `SHAPER_HI_STOPS`) followed by `size^3 * 4` `float16` RGBA values with alpha fixed to `1.0`; baked RGB outputs are clipped to `[0.0, 1.0]` (`[bake_display_lut.py:write_lut]`, `[bake_display_lut.py:bake_one]`).
- **Header-only EXR inspection**: `inspect_exr.py` reads only EXR headers (`header_only=True`, `separate_channels=True`), derives dimensions from `dataWindow`, and prints only keys present in `CAUSTICA_KEYS` (`[inspect_exr.py:main]`, `[inspect_exr.py:CAUSTICA_KEYS]`).

## Side Effects

- `bake_display_lut.py:main()` default mode loads the compiled OCIO builtin config (no external config file or network fetch) and writes/overwrites five `.bin` LUT files in `OUT_DIR` (`sdr_aces2_rec709.bin`, `hdr_aces2_rec2020_500nit.bin`, `hdr_aces2_rec2020_1000nit.bin`, `hdr_aces2_rec2020_2000nit.bin`, `hdr_aces2_rec2020_4000nit.bin`), creating parent directories and printing progress/size lines to stdout (`[bake_display_lut.py:main]`, `[bake_display_lut.py:OUT_DIR]`, `[bake_display_lut.py:write_lut]`).
- `bake_display_lut.py:main()` with `--import-lmt PATH` reads the source `.cube` file, computes its SHA-256 digest, writes/overwrites `LOOK_PACKAGE_DIR / "lmt.bin"`, prints import details and digest to stdout, and returns without baking output LUTs (`[bake_display_lut.py:--import-lmt]`, `[bake_display_lut.py:LOOK_PACKAGE_DIR]`).
- `bake_display_lut.py:read_shaper_cube()` reads a `.cube` text file from disk and raises `ValueError` on malformed directives, 1D LUTs, row-count mismatch, non-normalized domains, non-finite values, or out-of-range values (`[bake_display_lut.py:read_shaper_cube]`).
- `bake_display_lut.py:write_lut()` creates parent directories (`path.parent.mkdir(parents=True, exist_ok=True)`), overwrites the target `.bin` file, and prints `wrote <path> (<bytes> bytes, <size>^3 texels)` to stdout (`[bake_display_lut.py:write_lut]`).
- `inspect_exr.py:main()` reads an EXR file header from disk and prints file dimensions, channel names, and present `CAUSTICA_KEYS` metadata to stdout (`[inspect_exr.py:main]`).

## Verification

- **Constants & functions (`visual_regression.py`)**:
  - `DEFAULT_THRESHOLDS` (`[visual_regression.py:DEFAULT_THRESHOLDS]`): Calibrated PASS/WARN/FAIL thresholds for entity Laplacian sharpness, rain grid column/row gradient discontinuity & sky L/R asymmetry, static 2-frame temporal flicker, indoor/underwater 1% black-level washout, `clipHigh` & pure-white fraction, night water/shore luminance ratio, LabPBR normal/specular guides (with relative-to-baseline WARN), overhang rain presence & two-quadrant display-dither-safe FFT dot-matrix lattice, `DEBUG_VIEW=6` floating-platform wetness penumbra smoothness, narrow skylight 2×2 checker ratio & oblique shaft slope, consecutive in-game video frame stability, and GPU/4x-FG baseline perf deltas.
  - `CheckResult` (`[visual_regression.py:CheckResult]`): Dataclass `(check_id, status, summary, metrics)` for structured verdicts.
  - `parse_log_telemetry(log_text)` (`[visual_regression.py:parse_log_telemetry]`): Extracts per-shot `RT GPU timings`, `[FG present-rate]`, `RT exposure diag`, burst segment markers, and RT fallback exceptions from `run/logs/latest.log`.
  - `evaluate_run(run_dir, baseline=None, thresholds=None, export_diag_dir=None)` (`[visual_regression.py:evaluate_run]`): Runs all 11 assertions (including frame-by-frame analysis of burst-recorded MP4 segments via OpenCV), generates `diagnostics/diff_*.jpg`, `diag_*_pack.jpg`, and `filmstrip_*.jpg`, and writes `verdict.json`, `video_metrics.json`, and `summary.md`.
  - `main(argv=None)` (`[visual_regression.py:main]`): CLI entry point supporting `run` (live-GPU execution of `regression-suite` at Balanced `1114x626` default with burst MP4 assembly under `recordings/` and optional temporary `--spbr-zip` `labpbr-accept` with `finally:` unmount) and `analyze` (offline evaluation).
- **Verification**:
  - Run: `python -m unittest tools.test_bake_display_lut tools.test_visual_regression`
- Repo-wide: `./gradlew test`
