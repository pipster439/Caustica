"""Semi-automated visual regression runner, diagnostic pack builder, and assertion suite.

Orchestrates Caustica's live-GPU VisualTestDriver suites (``regression-suite`` and optional
SPBR/LabPBR ``labpbr-accept``), extracts per-shot RtGpuProfiler / 4x DLSS-FG / exposure
telemetry from ``run/logs/latest.log``, generates lightweight diagnostic image bundles
(exposure false-color, DLSS-RR off raw, amplified 2-frame diff heatmaps, and contact sheets),
and evaluates automated PASS / WARN / FAIL metric assertions against an optional JSON baseline.

Usage:
    # Full live-GPU regression run (vanilla + optional temporary SPBR mount & auto-cleanup)
    python tools/visual_regression.py run \\
        --out-dir run/regression/latest \\
        --spbr-zip "C:\\Users\\ROG\\Downloads\\Compressed\\SPBR-23.zip" \\
        --baseline docs/reports/baselines/regression_baseline.json

    # Offline analysis on an already-archived run directory
    python tools/visual_regression.py analyze \\
        --run-dir run/regression/latest \\
        --baseline docs/reports/baselines/regression_baseline.json
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image, ImageDraw

REPO_ROOT = Path(__file__).resolve().parent.parent
RUN_DIR = REPO_ROOT / "run"
SCREENSHOTS_DIR = RUN_DIR / "screenshots"
LATEST_LOG = RUN_DIR / "logs" / "latest.log"
OPTIONS_TXT = RUN_DIR / "options.txt"
RESOURCEPACKS_DIR = RUN_DIR / "resourcepacks"

# Default thresholds calibrated to catch historical Round 1-3 regressions without false positives.
DEFAULT_THRESHOLDS: dict[str, float] = {
    # Entity sharpness (Laplacian variance on zombie+player ROI at 1080p; bilinear blur drops ~90%+)
    "entity_sharpness_min_abs": 28.0,
    "entity_sharpness_warn_ratio": 0.80,
    "entity_sharpness_fail_ratio": 0.65,
    # Rain vertical/horizontal grid discontinuity (peak/median column gradient on upper sky)
    "rain_grid_col_warn": 5.5,
    "rain_grid_col_fail": 8.5,
    "rain_grid_row_warn": 5.5,
    "rain_grid_row_fail": 8.5,
    # Rain sky blotch / left-right asymmetry (0..255 luma)
    "rain_sky_asym_warn": 16.0,
    "rain_sky_asym_fail": 28.0,
    # Static temporal flicker (0..255 luma abs diff between static frames)
    "flicker_mean_warn": 3.5,
    "flicker_mean_fail": 6.5,
    "flicker_p995_warn": 24.0,
    "flicker_p995_fail": 42.0,
    # Indoor / underwater black-level washout (1st percentile 0..255 luma)
    "indoor_black_p01_warn": 32.0,
    "indoor_black_p01_fail": 50.0,
    "underwater_night_p01_warn": 30.0,
    "underwater_night_p01_fail": 48.0,
    # Overexposure / clipping
    "clip_high_pct_warn": 0.50,
    "clip_high_pct_fail": 2.00,
    "lava_white_frac_warn": 0.12,
    "lava_white_frac_fail": 0.25,
    "emissive_white_frac_warn": 0.08,
    "emissive_white_frac_fail": 0.18,
    # Night water luminance vs dark shore
    "night_water_mean_warn": 42.0,
    "night_water_mean_fail": 60.0,
    "night_water_shore_ratio_warn": 2.8,
    "night_water_shore_ratio_fail": 4.2,
    # LabPBR normal-map guide sharpness (DEBUG_VIEW=1 Laplacian variance)
    "labpbr_normal_sharpness_min": 80.0,
    # Performance regression vs baseline
    "perf_gpu_ms_warn_pct": 12.0,
    "perf_gpu_ms_min_delta": 0.80,
    "perf_fps_drop_warn_pct": 12.0,
}

GPU_RE = re.compile(
    r"RT GPU timings \(avg (\d+) frames, render=(\d+x\d+) display=(\d+x\d+)\): (.+)"
)
FG_RE = re.compile(
    r"\[FG present-rate\] real=(\d+) gen=(\d+) realFps=([\d.]+) totalPresentFps=([\d.]+)"
    r" .*?interpOk=(\d+) interpFallbackDuplicate=(\d+)"
)
EXP_RE = re.compile(
    r"RT exposure diag: evScene\(EV100\)=([-\d.]+) evTarget=([-\d.]+) evApplied=([-\d.]+)"
    r" preExposure=([-\d.]+) clipLow=([\d.]+)% clipHigh=([\d.]+)%"
)
SHOT_RE = re.compile(r"visual test requested screenshot (\S+)")
KV_MS_RE = re.compile(r"([a-zA-Z0-9_]+)=([\d.]+)(?:ms)?")


@dataclass
class CheckResult:
    check_id: str
    status: str  # PASS, WARN, FAIL, SKIP
    summary: str
    metrics: dict[str, Any] = field(default_factory=dict)


def parse_log_telemetry(log_text: str) -> dict[str, Any]:
    """Extract per-shot GPU, 4x DLSS-FG, exposure, and fallback telemetry from a client log."""
    shots: dict[str, dict[str, Any]] = {}
    last_gpu: dict[str, Any] | None = None
    last_fg: dict[str, Any] | None = None
    last_exp: dict[str, Any] | None = None
    rt_exceptions: list[str] = []

    for line in log_text.splitlines():
        if (
            "falling back to vanilla" in line.lower()
            or "rt composite failed" in line.lower()
            or "illegalargumentexception" in line.lower()
        ):
            rt_exceptions.append(line.strip())

        m_gpu = GPU_RE.search(line)
        if m_gpu:
            passes: dict[str, float] = {}
            for k, v in KV_MS_RE.findall(m_gpu.group(4)):
                passes[k] = float(v)
            last_gpu = {
                "avg_frames": int(m_gpu.group(1)),
                "render_res": m_gpu.group(2),
                "display_res": m_gpu.group(3),
                "total_ms": passes.get("total", 0.0),
                "passes_ms": passes,
            }
            continue

        m_fg = FG_RE.search(line)
        if m_fg:
            last_fg = {
                "real_frames": int(m_fg.group(1)),
                "gen_frames": int(m_fg.group(2)),
                "real_fps": float(m_fg.group(3)),
                "present_fps": float(m_fg.group(4)),
                "interp_ok": int(m_fg.group(5)),
                "fallback_duplicates": int(m_fg.group(6)),
            }
            continue

        m_exp = EXP_RE.search(line)
        if m_exp:
            last_exp = {
                "ev_scene": float(m_exp.group(1)),
                "ev_target": float(m_exp.group(2)),
                "ev_applied": float(m_exp.group(3)),
                "pre_exposure": float(m_exp.group(4)),
                "clip_low_pct": float(m_exp.group(5)),
                "clip_high_pct": float(m_exp.group(6)),
            }
            continue

        m_shot = SHOT_RE.search(line)
        if m_shot:
            filename = m_shot.group(1)
            shots[filename] = {
                "gpu": dict(last_gpu) if last_gpu else None,
                "fg": dict(last_fg) if last_fg else None,
                "exposure": dict(last_exp) if last_exp else None,
            }

    return {
        "shots": shots,
        "rt_exceptions": rt_exceptions,
    }


def load_rgb_f32(path: Path) -> np.ndarray:
    with Image.open(path) as img:
        return np.asarray(img.convert("RGB"), dtype=np.float32)


def rgb_to_luma(rgb: np.ndarray) -> np.ndarray:
    return 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]


def crop_roi(arr: np.ndarray, y0: float, y1: float, x0: float, x1: float) -> np.ndarray:
    h, w = arr.shape[:2]
    r0, r1 = max(0, int(h * y0)), min(h, int(h * y1))
    c0, c1 = max(0, int(w * x0)), min(w, int(w * x1))
    return arr[r0:r1, c0:c1]


def laplacian_variance(luma: np.ndarray) -> float:
    """Compute 4-neighbor Laplacian variance as a fast high-frequency sharpness metric."""
    if luma.shape[0] < 3 or luma.shape[1] < 3:
        return 0.0
    lap = (
        -4.0 * luma[1:-1, 1:-1]
        + luma[:-2, 1:-1]
        + luma[2:, 1:-1]
        + luma[1:-1, :-2]
        + luma[1:-1, 2:]
    )
    return float(np.var(lap))


def grid_discontinuity_ratio(luma: np.ndarray) -> tuple[float, float]:
    """Detect screen-aligned vertical/horizontal block cuts via peak/median line gradient ratio."""
    col_grad = np.mean(np.abs(np.diff(luma, axis=1)), axis=0)
    row_grad = np.mean(np.abs(np.diff(luma, axis=0)), axis=1)
    col_ratio = float(np.max(col_grad) / (float(np.median(col_grad)) + 1e-4))
    row_ratio = float(np.max(row_grad) / (float(np.median(row_grad)) + 1e-4))
    return col_ratio, row_ratio


def frame_diff_metrics(luma0: np.ndarray, luma1: np.ndarray) -> dict[str, float]:
    diff = np.abs(luma1 - luma0)
    return {
        "mean_abs_diff": float(np.mean(diff)),
        "p95_diff": float(np.percentile(diff, 95.0)),
        "p995_diff": float(np.percentile(diff, 99.5)),
        "max_diff": float(np.max(diff)),
    }


def make_diff_heatmap(rgb0: np.ndarray, rgb1: np.ndarray, gain: float = 10.0) -> Image.Image:
    """Create a false-color heatmap of |luma1 - luma0| * gain (dark -> blue -> yellow -> red)."""
    diff = np.abs(rgb_to_luma(rgb1) - rgb_to_luma(rgb0))
    t = np.clip((diff * gain) / 255.0, 0.0, 1.0)
    r = np.clip(np.where(t < 0.5, t * 2.0 * 0.25, 0.25 + (t - 0.5) * 1.5), 0.0, 1.0)
    g = np.clip(np.where(t < 0.5, t * 1.6, 0.8 - (t - 0.5) * 1.4), 0.0, 1.0)
    b = np.clip(np.where(t < 0.35, t * 2.4, np.maximum(0.0, 0.84 - (t - 0.35) * 1.5)), 0.0, 1.0)
    # Boost hot spikes toward bright yellow/white so tiny high-amplitude flickers pop immediately.
    hot = np.clip((t - 0.7) / 0.3, 0.0, 1.0)
    r = np.clip(r + hot * 0.6, 0.0, 1.0)
    g = np.clip(g + hot * 0.8, 0.0, 1.0)
    b = np.clip(b + hot * 0.4, 0.0, 1.0)
    out = np.stack([r, g, b], axis=-1)
    return Image.fromarray((out * 255.0).astype(np.uint8), mode="RGB")


def save_contact_sheet(
    panels: list[tuple[str, Image.Image]],
    dst_path: Path,
    cols: int = 2,
    tile_width: int = 640,
    quality: int = 86,
) -> None:
    if not panels:
        return
    rows = (len(panels) + cols - 1) // cols
    first_w, first_h = panels[0][1].size
    tile_h = int(round(first_h * tile_width / max(first_w, 1)))
    pad = 8
    header_h = 22
    canvas_w = cols * tile_width + (cols + 1) * pad
    canvas_h = rows * (tile_h + header_h) + (rows + 1) * pad
    sheet = Image.new("RGB", (canvas_w, canvas_h), (18, 20, 26))
    draw = ImageDraw.Draw(sheet)

    for idx, (label, img) in enumerate(panels):
        r, c = divmod(idx, cols)
        x = pad + c * (tile_width + pad)
        y = pad + r * (tile_h + header_h + pad)
        resized = img.convert("RGB").resize((tile_width, tile_h), Image.Resampling.BICUBIC)
        sheet.paste(resized, (x, y + header_h))
        draw.rectangle([x, y, x + tile_width, y + header_h], fill=(32, 36, 46))
        draw.text((x + 6, y + 4), label, fill=(235, 240, 248))

    dst_path.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(dst_path, format="JPEG", quality=quality, optimize=True)


def find_shot(shots_dir: Path, suffix: str) -> Path | None:
    matches = sorted(shots_dir.glob(f"*-{suffix}.png"))
    if matches:
        return matches[0]
    direct = shots_dir / f"{suffix}.png"
    return direct if direct.exists() else None


def find_telemetry(telemetry: dict[str, Any], suffix: str) -> tuple[str | None, dict[str, Any] | None]:
    shots = telemetry.get("shots", {})
    for name, data in shots.items():
        if name.endswith(f"-{suffix}.png") or name == f"{suffix}.png":
            return name, data
    return None, None


def evaluate_run(
    run_dir: Path,
    baseline: dict[str, Any] | None = None,
    thresholds: dict[str, float] | None = None,
    export_diag_dir: Path | None = None,
) -> dict[str, Any]:
    """Run all automated assertions and generate diagnostic packs for an archived run."""
    th = dict(DEFAULT_THRESHOLDS)
    if thresholds:
        th.update(thresholds)

    shots_dir = run_dir / "screenshots"
    diag_dir = export_diag_dir if export_diag_dir is not None else (run_dir / "diagnostics")
    diag_dir.mkdir(parents=True, exist_ok=True)

    telemetry_path = run_dir / "telemetry.json"
    if telemetry_path.exists():
        telemetry = json.loads(telemetry_path.read_text(encoding="utf-8"))
    else:
        telemetry = {"shots": {}, "rt_exceptions": []}

    checks: list[CheckResult] = []
    metrics_snapshot: dict[str, Any] = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "image_metrics": {},
        "telemetry": telemetry,
    }
    diagnostics_index: list[dict[str, str]] = []

    # --- 1. Entity Sharpness Regression ---
    zombie_path = find_shot(shots_dir, "zombie-player-closeup")
    if zombie_path:
        z_luma = rgb_to_luma(load_rgb_f32(zombie_path))
        z_roi = crop_roi(z_luma, 0.18, 0.88, 0.22, 0.80)
        sharp = laplacian_variance(z_roi)
        metrics_snapshot["image_metrics"]["entity_sharpness"] = round(sharp, 2)

        base_sharp = (
            baseline.get("image_metrics", {}).get("entity_sharpness") if baseline else None
        )
        ratio = (sharp / base_sharp) if (base_sharp and base_sharp > 1e-3) else None
        status = "PASS"
        reasons: list[str] = []
        if sharp < th["entity_sharpness_min_abs"]:
            status = "FAIL"
            reasons.append(f"sharpness {sharp:.1f} < floor {th['entity_sharpness_min_abs']:.1f}")
        if ratio is not None:
            if ratio < th["entity_sharpness_fail_ratio"]:
                status = "FAIL"
                reasons.append(f"ratio {ratio:.2f}x vs baseline {base_sharp:.1f}")
            elif ratio < th["entity_sharpness_warn_ratio"] and status == "PASS":
                status = "WARN"
                reasons.append(f"ratio {ratio:.2f}x vs baseline {base_sharp:.1f}")
        summary = (
            f"Laplacian var={sharp:.1f}"
            + (f" ({ratio:.2f}x baseline)" if ratio is not None else "")
            + (f" — {'; '.join(reasons)}" if reasons else "")
        )
        checks.append(
            CheckResult(
                "entity_sharpness",
                status,
                summary,
                {"laplacian_var": round(sharp, 2), "baseline_ratio": round(ratio, 3) if ratio else None},
            )
        )
    else:
        checks.append(CheckResult("entity_sharpness", "SKIP", "zombie-player-closeup missing"))

    # --- 2. Rain Grid Discontinuity & Sky Blotch ---
    rain_sky_path = find_shot(shots_dir, "rain-night-sky") or find_shot(
        shots_dir, "rain-night-glowstone-sky"
    )
    rain_lvl0_path = find_shot(shots_dir, "rain-night-level-t0") or find_shot(
        shots_dir, "rain-night-level"
    )
    rain_ang_path = find_shot(shots_dir, "rain-night-angled")
    if rain_sky_path or rain_lvl0_path:
        grid_metrics: dict[str, Any] = {}
        status = "PASS"
        notes: list[str] = []

        if rain_sky_path:
            sky_luma = rgb_to_luma(load_rgb_f32(rain_sky_path))
            upper = crop_roi(sky_luma, 0.05, 0.55, 0.05, 0.95)
            col_r, row_r = grid_discontinuity_ratio(upper)
            left_mean = float(np.mean(crop_roi(sky_luma, 0.08, 0.52, 0.05, 0.45)))
            right_mean = float(np.mean(crop_roi(sky_luma, 0.08, 0.52, 0.55, 0.95)))
            asym = abs(left_mean - right_mean)
            grid_metrics.update(
                {
                    "sky_col_grad_ratio": round(col_r, 2),
                    "sky_row_grad_ratio": round(row_r, 2),
                    "sky_lr_asymmetry": round(asym, 2),
                    "sky_left_mean": round(left_mean, 2),
                    "sky_right_mean": round(right_mean, 2),
                }
            )
            if col_r > th["rain_grid_col_fail"] or row_r > th["rain_grid_row_fail"]:
                status = "FAIL"
                notes.append(f"sky grid spike col={col_r:.2f} row={row_r:.2f}")
            elif col_r > th["rain_grid_col_warn"] or row_r > th["rain_grid_row_warn"]:
                status = "WARN"
                notes.append(f"sky grid elevated col={col_r:.2f} row={row_r:.2f}")
            if asym > th["rain_sky_asym_fail"]:
                status = "FAIL"
                notes.append(f"sky L/R blotch asymmetry={asym:.1f}")
            elif asym > th["rain_sky_asym_warn"] and status == "PASS":
                status = "WARN"
                notes.append(f"sky L/R asymmetry={asym:.1f}")

        if rain_ang_path:
            ang_luma = rgb_to_luma(load_rgb_f32(rain_ang_path))
            ang_sky = crop_roi(ang_luma, 0.04, 0.36, 0.10, 0.90)
            a_col, a_row = grid_discontinuity_ratio(ang_sky)
            grid_metrics["angled_col_grad_ratio"] = round(a_col, 2)
            grid_metrics["angled_row_grad_ratio"] = round(a_row, 2)
            if a_col > th["rain_grid_col_fail"] or a_row > th["rain_grid_row_fail"]:
                status = "FAIL"
                notes.append(f"angled rain grid spike col={a_col:.2f} row={a_row:.2f}")
            elif (
                a_col > th["rain_grid_col_warn"] or a_row > th["rain_grid_row_warn"]
            ) and status == "PASS":
                status = "WARN"
                notes.append(f"angled rain grid elevated col={a_col:.2f} row={a_row:.2f}")

        metrics_snapshot["image_metrics"]["rain_grid"] = grid_metrics
        summary = (
            f"sky col/row={grid_metrics.get('sky_col_grad_ratio')}/{grid_metrics.get('sky_row_grad_ratio')}, "
            f"L/R asym={grid_metrics.get('sky_lr_asymmetry')}"
            + (f" — {'; '.join(notes)}" if notes else "")
        )
        checks.append(CheckResult("rain_grid_discontinuity", status, summary, grid_metrics))
    else:
        checks.append(CheckResult("rain_grid_discontinuity", "SKIP", "rain shots missing"))

    # --- 3. Static Temporal Flicker + Diff Heatmaps ---
    flicker_pairs = [
        ("emissive-wall", "emissive-wall-t0", "emissive-wall-t1", True),
        ("cabin-held-still", "cabin-held-still-t0", "cabin-held-still-t1", True),
        ("rain-night-level", "rain-night-level-t0", "rain-night-level-t1", False),
    ]
    flicker_metrics: dict[str, Any] = {}
    diff_heatmaps: dict[str, Image.Image] = {}
    flicker_status = "PASS"
    flicker_notes: list[str] = []
    any_static_pair = False

    for pair_key, k0, k1, is_static in flicker_pairs:
        p0, p1 = find_shot(shots_dir, k0), find_shot(shots_dir, k1)
        if not (p0 and p1):
            continue
        rgb0, rgb1 = load_rgb_f32(p0), load_rgb_f32(p1)
        m = frame_diff_metrics(rgb_to_luma(rgb0), rgb_to_luma(rgb1))
        flicker_metrics[pair_key] = {k: round(v, 3) for k, v in m.items()}
        heat = make_diff_heatmap(rgb0, rgb1, gain=10.0)
        diff_heatmaps[pair_key] = heat
        heat_out = diag_dir / f"diff_{pair_key}.jpg"
        heat.resize((1280, int(round(heat.height * 1280 / heat.width))), Image.Resampling.BICUBIC).save(
            heat_out, format="JPEG", quality=86
        )
        diagnostics_index.append({"name": heat_out.name, "kind": "diff_heatmap", "scene": pair_key})

        if is_static:
            any_static_pair = True
            if (
                m["mean_abs_diff"] > th["flicker_mean_fail"]
                or m["p995_diff"] > th["flicker_p995_fail"]
            ):
                flicker_status = "FAIL"
                flicker_notes.append(
                    f"{pair_key}: mean={m['mean_abs_diff']:.2f}, p995={m['p995_diff']:.1f}"
                )
            elif (
                m["mean_abs_diff"] > th["flicker_mean_warn"]
                or m["p995_diff"] > th["flicker_p995_warn"]
            ) and flicker_status == "PASS":
                flicker_status = "WARN"
                flicker_notes.append(
                    f"{pair_key}: mean={m['mean_abs_diff']:.2f}, p995={m['p995_diff']:.1f}"
                )

    metrics_snapshot["image_metrics"]["temporal_flicker"] = flicker_metrics
    if any_static_pair:
        summary_parts = [
            f"{k} mean={v['mean_abs_diff']:.2f}/p995={v['p995_diff']:.1f}"
            for k, v in flicker_metrics.items()
            if k != "rain-night-level"
        ]
        checks.append(
            CheckResult(
                "temporal_flicker",
                flicker_status,
                "; ".join(summary_parts)
                + (f" — {'; '.join(flicker_notes)}" if flicker_notes else ""),
                flicker_metrics,
            )
        )
    else:
        checks.append(CheckResult("temporal_flicker", "SKIP", "no static t0/t1 pairs found"))

    # --- 4. Indoor Black-Level Washout & Overexposure / Clipping ---
    cabin_path = find_shot(shots_dir, "cabin-held-still-t0")
    uw_path = find_shot(shots_dir, "night-water-underwater")
    lava_path = find_shot(shots_dir, "lava-closeup") or find_shot(shots_dir, "lava-pool-closeup")
    emissive_path = find_shot(shots_dir, "emissive-wall-t0") or find_shot(
        shots_dir, "emissive-wall-mix"
    )
    exp_metrics: dict[str, Any] = {}
    exp_status = "PASS"
    exp_notes: list[str] = []

    if cabin_path:
        c_p01 = float(np.percentile(rgb_to_luma(load_rgb_f32(cabin_path)), 1.0))
        exp_metrics["cabin_black_p01"] = round(c_p01, 2)
        if c_p01 > th["indoor_black_p01_fail"]:
            exp_status = "FAIL"
            exp_notes.append(f"cabin black p01={c_p01:.1f} washed out")
        elif c_p01 > th["indoor_black_p01_warn"] and exp_status == "PASS":
            exp_status = "WARN"
            exp_notes.append(f"cabin black p01={c_p01:.1f} elevated")

    if uw_path:
        u_p01 = float(np.percentile(rgb_to_luma(load_rgb_f32(uw_path)), 1.0))
        exp_metrics["underwater_night_p01"] = round(u_p01, 2)
        if u_p01 > th["underwater_night_p01_fail"]:
            exp_status = "FAIL"
            exp_notes.append(f"underwater night p01={u_p01:.1f} washed out")
        elif u_p01 > th["underwater_night_p01_warn"] and exp_status == "PASS":
            exp_status = "WARN"
            exp_notes.append(f"underwater night p01={u_p01:.1f} elevated")

    if lava_path:
        l_rgb = load_rgb_f32(lava_path)
        l_white = float(np.mean(np.all(l_rgb >= 250.0, axis=-1)))
        exp_metrics["lava_white_frac"] = round(l_white, 4)
        if l_white > th["lava_white_frac_fail"]:
            exp_status = "FAIL"
            exp_notes.append(f"lava pure-white frac={l_white:.2%}")
        elif l_white > th["lava_white_frac_warn"] and exp_status == "PASS":
            exp_status = "WARN"
            exp_notes.append(f"lava pure-white frac={l_white:.2%}")

    if emissive_path:
        e_rgb = load_rgb_f32(emissive_path)
        e_white = float(np.mean(np.all(e_rgb >= 250.0, axis=-1)))
        exp_metrics["emissive_white_frac"] = round(e_white, 4)
        if e_white > th["emissive_white_frac_fail"]:
            exp_status = "FAIL"
            exp_notes.append(f"emissive pure-white frac={e_white:.2%}")
        elif e_white > th["emissive_white_frac_warn"] and exp_status == "PASS":
            exp_status = "WARN"
            exp_notes.append(f"emissive pure-white frac={e_white:.2%}")

    max_clip_high = 0.0
    max_clip_shot = ""
    for sname, sdata in telemetry.get("shots", {}).items():
        if "falsecolor" in sname or "debug-" in sname:
            continue
        exp = sdata.get("exposure") or {}
        ch = float(exp.get("clip_high_pct", 0.0))
        if ch > max_clip_high:
            max_clip_high = ch
            max_clip_shot = sname
    exp_metrics["max_clip_high_pct"] = round(max_clip_high, 3)
    exp_metrics["max_clip_high_shot"] = max_clip_shot
    if max_clip_high > th["clip_high_pct_fail"]:
        exp_status = "FAIL"
        exp_notes.append(f"clipHigh={max_clip_high:.2f}% ({max_clip_shot})")
    elif max_clip_high > th["clip_high_pct_warn"] and exp_status == "PASS":
        exp_status = "WARN"
        exp_notes.append(f"clipHigh={max_clip_high:.2f}% ({max_clip_shot})")

    metrics_snapshot["image_metrics"]["exposure_and_clipping"] = exp_metrics
    if exp_metrics:
        checks.append(
            CheckResult(
                "exposure_and_clipping",
                exp_status,
                f"cabin_p01={exp_metrics.get('cabin_black_p01')}, uw_p01={exp_metrics.get('underwater_night_p01')}, "
                f"lava_white={exp_metrics.get('lava_white_frac')}, max_clipHigh={max_clip_high:.2f}%"
                + (f" — {'; '.join(exp_notes)}" if exp_notes else ""),
                exp_metrics,
            )
        )
    else:
        checks.append(CheckResult("exposure_and_clipping", "SKIP", "exposure scenes missing"))

    # --- 5. Night Water Luminance vs Dark Shore ---
    shore_path = find_shot(shots_dir, "night-water-shore")
    if shore_path:
        s_rgb = load_rgb_f32(shore_path)
        s_luma = rgb_to_luma(s_rgb)
        water_roi = crop_roi(s_luma, 0.44, 0.76, 0.15, 0.85)
        shore_roi = crop_roi(s_luma, 0.80, 0.97, 0.10, 0.90)
        water_mean = float(np.mean(water_roi))
        shore_mean = float(np.mean(shore_roi))
        ratio = water_mean / max(shore_mean, 4.0)
        w_metrics = {
            "water_mean_luma": round(water_mean, 2),
            "shore_mean_luma": round(shore_mean, 2),
            "water_to_shore_ratio": round(ratio, 2),
        }
        metrics_snapshot["image_metrics"]["night_water"] = w_metrics
        w_status = "PASS"
        w_notes: list[str] = []
        if water_mean > th["night_water_mean_fail"] or ratio > th["night_water_shore_ratio_fail"]:
            w_status = "FAIL"
            w_notes.append(f"water too bright: mean={water_mean:.1f}, ratio={ratio:.2f}x")
        elif water_mean > th["night_water_mean_warn"] or ratio > th["night_water_shore_ratio_warn"]:
            w_status = "WARN"
            w_notes.append(f"water elevated: mean={water_mean:.1f}, ratio={ratio:.2f}x")
        checks.append(
            CheckResult(
                "night_water_luminance",
                w_status,
                f"water={water_mean:.1f}, shore={shore_mean:.1f}, ratio={ratio:.2f}x"
                + (f" — {'; '.join(w_notes)}" if w_notes else ""),
                w_metrics,
            )
        )
    else:
        checks.append(CheckResult("night_water_luminance", "SKIP", "night-water-shore missing"))

    # --- 6. Performance, RT Fallback, & 4x DLSS-FG Health ---
    t_shots = telemetry.get("shots", {})
    if t_shots:
        perf_status = "PASS"
        perf_notes: list[str] = []
        missing_gpu: list[str] = []
        fg_fallback_shots: list[str] = []
        regressions: list[str] = []

        if telemetry.get("rt_exceptions"):
            perf_status = "FAIL"
            perf_notes.append(f"RT exception/fallback logged ({len(telemetry['rt_exceptions'])})")

        base_shots = (baseline or {}).get("telemetry", {}).get("shots", {})
        base_by_suffix = {
            re.sub(r"^\d+-", "", k): v for k, v in base_shots.items()
        }

        for sname, sdata in t_shots.items():
            gpu = sdata.get("gpu")
            fg = sdata.get("fg")
            if gpu is None:
                missing_gpu.append(sname)
            if fg is not None and fg.get("fallback_duplicates", 0) > 0:
                fg_fallback_shots.append(f"{sname}={fg['fallback_duplicates']}")

            suffix_key = re.sub(r"^\d+-", "", sname)
            bdata = base_by_suffix.get(suffix_key)
            if bdata and gpu and bdata.get("gpu"):
                cur_ms = gpu["total_ms"]
                base_ms = bdata["gpu"]["total_ms"]
                if (
                    base_ms > 0.1
                    and (cur_ms - base_ms) >= th["perf_gpu_ms_min_delta"]
                    and ((cur_ms - base_ms) / base_ms * 100.0) >= th["perf_gpu_ms_warn_pct"]
                ):
                    regressions.append(
                        f"{suffix_key} GPU {base_ms:.2f}->{cur_ms:.2f}ms (+{(cur_ms-base_ms)/base_ms*100:.1f}%)"
                    )
            if bdata and fg and bdata.get("fg"):
                cur_fps = fg["present_fps"]
                base_fps = bdata["fg"]["present_fps"]
                if (
                    base_fps > 30.0
                    and cur_fps > 15.0
                    and ((base_fps - cur_fps) / base_fps * 100.0) >= th["perf_fps_drop_warn_pct"]
                ):
                    regressions.append(
                        f"{suffix_key} 4xFG {base_fps:.1f}->{cur_fps:.1f} FPS"
                    )

        if missing_gpu:
            perf_status = "FAIL"
            perf_notes.append(f"missing RT GPU timings (vanilla fallback?): {', '.join(missing_gpu[:4])}")
        if fg_fallback_shots:
            perf_status = "FAIL"
            perf_notes.append(f"FG interpFallbackDuplicate > 0: {', '.join(fg_fallback_shots[:4])}")
        if regressions and perf_status == "PASS":
            perf_status = "WARN"
            perf_notes.append("; ".join(regressions[:5]))

        totals = [d["gpu"]["total_ms"] for d in t_shots.values() if d.get("gpu")]
        fps_list = [
            d["fg"]["present_fps"]
            for d in t_shots.values()
            if d.get("fg") and d["fg"].get("real_frames", 0) >= 15
        ]
        p_metrics = {
            "shot_count": len(t_shots),
            "missing_gpu_count": len(missing_gpu),
            "fg_fallback_shots": len(fg_fallback_shots),
            "gpu_total_ms_min": round(min(totals), 2) if totals else None,
            "gpu_total_ms_max": round(max(totals), 2) if totals else None,
            "fg_present_fps_min": round(min(fps_list), 1) if fps_list else None,
            "fg_present_fps_max": round(max(fps_list), 1) if fps_list else None,
            "perf_regressions": regressions,
        }
        summary = (
            f"{len(t_shots)} shots, fallback=0, GPU={p_metrics['gpu_total_ms_min']}..{p_metrics['gpu_total_ms_max']}ms, "
            f"4xFG={p_metrics['fg_present_fps_min']}..{p_metrics['fg_present_fps_max']} FPS"
            if perf_status == "PASS"
            else "; ".join(perf_notes)
        )
        checks.append(CheckResult("perf_and_fallback", perf_status, summary, p_metrics))
    else:
        checks.append(CheckResult("perf_and_fallback", "SKIP", "telemetry.json has no shot records"))

    # --- 7. Optional LabPBR Normal & Specular Guide Sanity ---
    lab_norm = find_shot(shots_dir, "debug-normals-dry")
    lab_spec = find_shot(shots_dir, "debug-specular-dry")
    if lab_norm and lab_spec:
        n_luma = rgb_to_luma(load_rgb_f32(lab_norm))
        n_sharp = laplacian_variance(crop_roi(n_luma, 0.08, 0.85, 0.08, 0.72))
        s_rgb = load_rgb_f32(lab_spec)
        metal_spec_mean = float(np.mean(crop_roi(rgb_to_luma(s_rgb), 0.25, 0.85, 0.06, 0.70)))
        l_metrics = {
            "normal_guide_sharpness": round(n_sharp, 2),
            "metal_specular_guide_mean": round(metal_spec_mean, 2),
        }
        metrics_snapshot["image_metrics"]["labpbr_guides"] = l_metrics
        l_status = "PASS"
        l_notes: list[str] = []
        if n_sharp < th["labpbr_normal_sharpness_min"]:
            l_status = "FAIL"
            l_notes.append(f"LabPBR normal guide blurry ({n_sharp:.1f} < {th['labpbr_normal_sharpness_min']:.1f})")
        if metal_spec_mean < 45.0:
            l_status = "FAIL"
            l_notes.append(f"LabPBR metal specular guide too dark ({metal_spec_mean:.1f})")
        checks.append(
            CheckResult(
                "labpbr_guides",
                l_status,
                f"normal_sharp={n_sharp:.1f}, metal_spec_mean={metal_spec_mean:.1f}"
                + (f" — {'; '.join(l_notes)}" if l_notes else ""),
                l_metrics,
            )
        )
    else:
        checks.append(CheckResult("labpbr_guides", "SKIP", "LabPBR SPBR pass not run"))

    # --- Build Diagnostic Contact Sheets ---
    def open_if(p: Path | None) -> Image.Image | None:
        return Image.open(p).convert("RGB") if p and p.exists() else None

    emissive_panels: list[tuple[str, Image.Image]] = []
    for lbl, suf in [
        ("Emissive Wall (Final)", "emissive-wall-t0"),
        ("Exposure False-Color (DV=8)", "emissive-wall-falsecolor"),
        ("DLSS-RR Off Raw", "emissive-wall-norr"),
    ]:
        im = open_if(find_shot(shots_dir, suf))
        if im:
            emissive_panels.append((lbl, im))
    if "emissive-wall" in diff_heatmaps:
        emissive_panels.append(("10x Static Diff Heatmap (t1-t0)", diff_heatmaps["emissive-wall"]))
    if emissive_panels:
        out = diag_dir / "diag_emissive_pack.jpg"
        save_contact_sheet(emissive_panels, out, cols=2)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "emissive-wall"})

    cabin_panels: list[tuple[str, Image.Image]] = []
    for lbl, suf in [
        ("Wood Cabin Held Still", "cabin-held-still-t0"),
        ("Cabin Exposure False-Color (DV=8)", "cabin-held-falsecolor"),
        ("Rapid Yaw Spin Disocclusion", "cabin-held-spin"),
    ]:
        im = open_if(find_shot(shots_dir, suf))
        if im:
            cabin_panels.append((lbl, im))
    if "cabin-held-still" in diff_heatmaps:
        cabin_panels.append(("10x Cabin Diff Heatmap (t1-t0)", diff_heatmaps["cabin-held-still"]))
    if cabin_panels:
        out = diag_dir / "diag_cabin_pack.jpg"
        save_contact_sheet(cabin_panels, out, cols=2)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "cabin-held"})

    rain_panels: list[tuple[str, Image.Image]] = []
    im_r0 = open_if(rain_lvl0_path)
    if im_r0:
        rain_panels.append(("Rain Night Level", im_r0))
    if "rain-night-level" in diff_heatmaps:
        rain_panels.append(("10x Rain Diff Heatmap (t1-t0)", diff_heatmaps["rain-night-level"]))
    im_rs = open_if(rain_sky_path)
    if im_rs:
        rain_panels.append(("Rain Night Sky (Offhand Glowstone)", im_rs))
    im_fl = open_if(find_shot(shots_dir, "floating-stone-ledge-rain"))
    if im_fl:
        rain_panels.append(("Floating Ledge Vertical Wetness", im_fl))
    if rain_panels:
        out = diag_dir / "diag_rain_pack.jpg"
        save_contact_sheet(rain_panels, out, cols=2)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "rain-night"})

    water_panels: list[tuple[str, Image.Image]] = []
    for lbl, suf in [
        ("Night Water Shore", "night-water-shore"),
        ("Night Water Underwater", "night-water-underwater"),
        ("Night Underwater False-Color (DV=8)", "night-water-underwater-falsecolor"),
        ("Night Water Half-Waterline", "night-water-halfline"),
    ]:
        im = open_if(find_shot(shots_dir, suf))
        if im:
            water_panels.append((lbl, im))
    if water_panels:
        out = diag_dir / "diag_water_pack.jpg"
        save_contact_sheet(water_panels, out, cols=2)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "night-water"})

    extra_panels: list[tuple[str, Image.Image]] = []
    for lbl, suf in [
        ("Lava Close-up", "lava-closeup"),
        ("Day Underwater Caustics", "day-underwater-caustics"),
        ("Zombie & Player Skin Sharpness", "zombie-player-closeup"),
        ("Placed Lantern Player Torso Shadow", "cabin-placed-lantern-shadow"),
    ]:
        im = open_if(find_shot(shots_dir, suf))
        if im:
            extra_panels.append((lbl, im))
    if extra_panels:
        out = diag_dir / "diag_core_checks_pack.jpg"
        save_contact_sheet(extra_panels, out, cols=2)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "core-checks"})

    lab_panels: list[tuple[str, Image.Image]] = []
    for lbl, suf in [
        ("SPBR Oblique Dry", "oblique-dry"),
        ("SPBR Metal & Glass Dry", "closeup-metal-glass-dry"),
        ("Normals Guide (DV=1)", "debug-normals-dry"),
        ("Roughness Guide (DV=4)", "debug-roughness-dry"),
        ("Specular Reflectance Guide (DV=6)", "debug-specular-dry"),
        ("SPBR Oblique Rain Wet", "oblique-rain-wet"),
    ]:
        im = open_if(find_shot(shots_dir, suf))
        if im:
            lab_panels.append((lbl, im))
    if lab_panels:
        out = diag_dir / "diag_labpbr_pack.jpg"
        save_contact_sheet(lab_panels, out, cols=3, tile_width=440)
        diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": "labpbr"})

    overall = "PASS"
    for c in checks:
        if c.status == "FAIL":
            overall = "FAIL"
            break
        if c.status == "WARN" and overall == "PASS":
            overall = "WARN"

    result = {
        "overall": overall,
        "run_dir": str(run_dir),
        "thresholds": th,
        "checks": [asdict(c) for c in checks],
        "diagnostics": diagnostics_index,
        "snapshot": metrics_snapshot,
    }
    (run_dir / "verdict.json").write_text(
        json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    (run_dir / "summary.md").write_text(render_markdown_summary(result), encoding="utf-8")
    return result


def render_markdown_summary(result: dict[str, Any]) -> str:
    lines = [
        f"# Visual Regression Summary — **{result['overall']}**",
        "",
        "| Check | Verdict | Summary |",
        "|---|---|---|",
    ]
    for c in result["checks"]:
        lines.append(f"| `{c['check_id']}` | **{c['status']}** | {c['summary']} |")
    lines.append("")
    if result["diagnostics"]:
        lines.append("## Diagnostic Bundles")
        for d in result["diagnostics"]:
            lines.append(f"- `{d['name']}` ({d['kind']}, `{d['scene']}`)")
    return "\n".join(lines) + "\n"


def _set_options_resource_packs(packs_json_list: str) -> str | None:
    """Update exact `resourcePacks:` line in run/options.txt without touching incompatibleResourcePacks."""
    if not OPTIONS_TXT.exists():
        return None
    original = OPTIONS_TXT.read_text(encoding="utf-8")
    updated = re.sub(
        r"(?m)^resourcePacks:.*$",
        f"resourcePacks:{packs_json_list}",
        original,
    )
    OPTIONS_TXT.write_text(updated, encoding="utf-8")
    return original


def _run_visual_scenario(
    scenario: str,
    dlss_quality: int | None,
    archive_shots_dir: Path,
    archive_log_path: Path,
) -> dict[str, Any]:
    archive_shots_dir.mkdir(parents=True, exist_ok=True)
    # Clear matching scenario screenshots in run/screenshots before launch so stale files cannot mix.
    if SCREENSHOTS_DIR.exists():
        for stale in SCREENSHOTS_DIR.glob(f"*-{scenario}-*.png"):
            stale.unlink(missing_ok=True)

    jvm_opts = f"-Dcaustica.visualTest={scenario} -Dcaustica.rt.frameStats=true"
    if dlss_quality is not None:
        jvm_opts += f" -Dcaustica.rt.dlssRr.quality={dlss_quality}"

    env = dict(os.environ)
    env["JAVA_TOOL_OPTIONS"] = jvm_opts
    gradle = str(REPO_ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    cmd = [gradle, "runClient", "--args=--quickPlaySingleplayer caustica-visual-test", "--console=plain"]
    print(f"[visual_regression] Launching scenario={scenario} ({jvm_opts})")
    proc = subprocess.run(cmd, cwd=str(REPO_ROOT), env=env)
    if proc.returncode != 0:
        raise RuntimeError(f"Scenario {scenario} exited with code {proc.returncode}")

    log_text = LATEST_LOG.read_text(encoding="utf-8", errors="replace") if LATEST_LOG.exists() else ""
    archive_log_path.write_text(log_text, encoding="utf-8")
    for png in sorted(SCREENSHOTS_DIR.glob(f"*-{scenario}-*.png")):
        shutil.copy2(png, archive_shots_dir / png.name)
    return parse_log_telemetry(log_text)


def cmd_run(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir).resolve()
    shots_dir = out_dir / "screenshots"
    shots_dir.mkdir(parents=True, exist_ok=True)

    merged_telemetry: dict[str, Any] = {"shots": {}, "rt_exceptions": []}

    # Ensure vanilla options before running vanilla regression-suite.
    saved_options = _set_options_resource_packs("[]")
    try:
        if not args.skip_vanilla:
            t_van = _run_visual_scenario(
                "regression-suite",
                args.dlss_quality,
                shots_dir,
                out_dir / "regression-suite.log",
            )
            merged_telemetry["shots"].update(t_van["shots"])
            merged_telemetry["rt_exceptions"].extend(t_van["rt_exceptions"])

        if args.spbr_zip:
            spbr_src = Path(args.spbr_zip).resolve()
            if not spbr_src.exists():
                raise FileNotFoundError(f"SPBR zip not found: {spbr_src}")
            RESOURCEPACKS_DIR.mkdir(parents=True, exist_ok=True)
            mounted_zip = RESOURCEPACKS_DIR / spbr_src.name
            existed_before = mounted_zip.exists()
            try:
                if not existed_before:
                    shutil.copy2(spbr_src, mounted_zip)
                _set_options_resource_packs(f'["vanilla","file/{spbr_src.name}"]')
                t_lab = _run_visual_scenario(
                    "labpbr-accept",
                    args.dlss_quality,
                    shots_dir,
                    out_dir / "labpbr-accept.log",
                )
                merged_telemetry["shots"].update(t_lab["shots"])
                merged_telemetry["rt_exceptions"].extend(t_lab["rt_exceptions"])
            finally:
                # Always clean up temporary SPBR mount unless --keep-spbr was explicitly passed.
                if not args.keep_spbr:
                    mounted_zip.unlink(missing_ok=True)
                    _set_options_resource_packs("[]")
    finally:
        if saved_options is not None and not args.keep_spbr:
            _set_options_resource_packs("[]")

    (out_dir / "telemetry.json").write_text(
        json.dumps(merged_telemetry, indent=2, ensure_ascii=False), encoding="utf-8"
    )

    baseline = (
        json.loads(Path(args.baseline).read_text(encoding="utf-8"))
        if args.baseline and Path(args.baseline).exists()
        else None
    )
    result = evaluate_run(
        out_dir,
        baseline=baseline,
        export_diag_dir=Path(args.export_diag_dir).resolve() if args.export_diag_dir else None,
    )
    if args.write_baseline:
        bp = Path(args.write_baseline).resolve()
        bp.parent.mkdir(parents=True, exist_ok=True)
        bp.write_text(json.dumps(result["snapshot"], indent=2, ensure_ascii=False), encoding="utf-8")

    print(render_markdown_summary(result))
    if result["overall"] == "FAIL":
        return 2
    if result["overall"] == "WARN" and args.strict_warn:
        return 1
    return 0


def cmd_analyze(args: argparse.Namespace) -> int:
    run_dir = Path(args.run_dir).resolve()
    baseline = (
        json.loads(Path(args.baseline).read_text(encoding="utf-8"))
        if args.baseline and Path(args.baseline).exists()
        else None
    )
    result = evaluate_run(
        run_dir,
        baseline=baseline,
        export_diag_dir=Path(args.export_diag_dir).resolve() if args.export_diag_dir else None,
    )
    if args.write_baseline:
        bp = Path(args.write_baseline).resolve()
        bp.parent.mkdir(parents=True, exist_ok=True)
        bp.write_text(json.dumps(result["snapshot"], indent=2, ensure_ascii=False), encoding="utf-8")

    print(render_markdown_summary(result))
    if result["overall"] == "FAIL":
        return 2
    if result["overall"] == "WARN" and args.strict_warn:
        return 1
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Caustica semi-automated visual regression suite")
    sub = p.add_subparsers(dest="command", required=True)

    p_run = sub.add_parser("run", help="Launch live-GPU scenarios, archive outputs, and analyze")
    p_run.add_argument("--out-dir", default=str(RUN_DIR / "regression" / "latest"))
    p_run.add_argument("--dlss-quality", type=int, default=None, choices=[0, 1, 2])
    p_run.add_argument("--skip-vanilla", action="store_true")
    p_run.add_argument("--spbr-zip", default=None, help="Optional local SPBR/LabPBR zip path")
    p_run.add_argument("--keep-spbr", action="store_true", help="Leave mounted SPBR zip after run")
    p_run.add_argument("--baseline", default=None, help="Baseline snapshot JSON for regression compare")
    p_run.add_argument("--write-baseline", default=None, help="Write current snapshot as baseline JSON")
    p_run.add_argument("--export-diag-dir", default=None, help="Override directory for diagnostic JPEGs")
    p_run.add_argument("--strict-warn", action="store_true", help="Exit non-zero on WARN")
    p_run.set_defaults(func=cmd_run)

    p_an = sub.add_parser("analyze", help="Analyze an archived regression run directory offline")
    p_an.add_argument("--run-dir", required=True)
    p_an.add_argument("--baseline", default=None)
    p_an.add_argument("--write-baseline", default=None)
    p_an.add_argument("--export-diag-dir", default=None)
    p_an.add_argument("--strict-warn", action="store_true")
    p_an.set_defaults(func=cmd_analyze)
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
