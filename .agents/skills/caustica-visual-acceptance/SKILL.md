---
name: caustica-visual-acceptance
description: >-
  Run Caustica's automated live-GPU visual acceptance scenarios, collect RtGpuProfiler
  pass timings and 4x DLSS-FG FPS metrics, author VisualTestDriver scenes safely, and
  export before/after comparison reports on Windows. Use when verifying shader/RT visual
  fixes, benchmarking DLSS-RR/FG performance, or adding scenarios to VisualTestDriver.
---

# Caustica Visual & Performance Acceptance Workflow

## 1. Fast Shader & Incremental Test Validation

Run incremental checks before launching the live client:

```powershell
# Incremental SPIR-V compile + validation (36 modules)
.\gradlew.bat validateShaders --console=plain

# Targeted unit tests (avoid full suite during iteration)
.\gradlew.bat test --tests "dev.comfyfluffy.caustica.rt.terrain.RtLight*" --console=plain
```

### Shader & Tooling Gotchas
- **Slang `inout` l-values**: Functions taking `inout uint` (e.g., `pcg(inout uint)`) reject r-value expressions (`E30047`). Bind to a local `uint` variable first.
- **Display LUT baking**: `tools/bake_display_lut.py` requires `PyOpenColorIO`, which is not installed in the default local Python environment. Prefer GPU-side filtering adjustments in `shaders/pipelines/display/main.comp.slang` unless OCIO is explicitly installed.

## 2. Launching Automated Visual Acceptance (`VisualTestDriver`)

`VisualTestDriver` launches the saved world `caustica-visual-test`, runs each scene, saves PNGs to `run/screenshots/`, and exits automatically.

### DLSS-RR Quality Index Mapping
`run/config/caustica.toml` defaults to **Balanced (1114×626)** unless overridden via JVM property. Always match the baseline resolution when comparing against prior reports (e.g., `REPORT_VISUAL_POLISH.md` uses **Performance 960×540**):

| `-Dcaustica.rt.dlssRr.quality` | Tier | Internal Render (at 1080p display) |
|---|---|---|
| `0` | Performance | `960x540` |
| `1` | Balanced (default) | `1114x626` |
| `2` | Quality | `1280x720` |

### Launch Command (Windows PowerShell 5.1)

```powershell
# Example: 960x540 Performance benchmark
$env:JAVA_TOOL_OPTIONS = '-Dcaustica.visualTest=visual-polish-accept -Dcaustica.rt.frameStats=true -Dcaustica.rt.dlssRr.quality=0'
.\gradlew.bat runClient --args="--quickPlaySingleplayer caustica-visual-test" --console=plain

# Example: default Balanced (1114x626) Round 2 scenario
$env:JAVA_TOOL_OPTIONS = '-Dcaustica.visualTest=round2-accept -Dcaustica.rt.frameStats=true'
.\gradlew.bat runClient --args="--quickPlaySingleplayer caustica-visual-test" --console=plain
```

## 3. Archiving Screenshots & Extracting Metrics

Archive `run/screenshots/` and `run/logs/latest.log` immediately after each run (subsequent runs overwrite `latest.log` and identically named screenshots):

```powershell
$lines = Get-Content 'run\logs\latest.log'
$lastGpu = ''; $lastFg = ''; $lastExp = ''
foreach ($l in $lines) {
  if ($l -match 'RT GPU timings') { $lastGpu = $l }
  elseif ($l -match 'FG present-rate') { $lastFg = $l }
  elseif ($l -match 'RT exposure diag') { $lastExp = $l }
  elseif ($l -match 'visual test requested screenshot (\S+)') {
    Write-Output "=== $($Matches[1]) ==="
    Write-Output "  $lastGpu"
    Write-Output "  $lastFg"
    Write-Output "  $lastExp"
  }
}
```

### Mandatory Sanity Checks
1. **Check for silent RT fallback**: If `RT GPU timings` is missing for any scene, search `run/logs/latest.log` for `Exception` / `fallback` — render-thread exceptions silently fall back to vanilla rendering while screenshots still succeed.
2. **Check 4x DLSS-FG health**: Confirm `interpFallbackDuplicate=0` in `[FG present-rate]`.
3. **Inspect every screenshot visually**: Read captured PNGs directly to verify both the targeted fix and absence of regressions (e.g., banding, clipping, exposure shift, or residual geometry).

## 4. Authoring `VisualTestDriver` Scenarios Safely

- **Minecraft `/fill` 32,768-block limit**: A single `/fill` command silently fails if `(dx * dy * dz) > 32768`, leaving structures from previous scenes blocking subsequent shots. Always split large clears into chunks of `<= 32,768` blocks.
- **Keep report images lightweight**: When embedding before/after screenshots under `docs/reports/images/`, resize to 1280×720 JPEG (quality ~88) rather than committing multi-MB 1080p PNGs.
