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
import time
from contextlib import contextmanager
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterator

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
    "rain_grid_col_warn": 6.5,
    "rain_grid_col_fail": 9.0,
    "rain_grid_row_warn": 6.5,
    "rain_grid_row_fail": 9.0,
    # Rain sky blotch / left-right asymmetry (0..255 luma)
    "rain_sky_asym_warn": 16.0,
    "rain_sky_asym_fail": 28.0,
    # Static temporal flicker (0..255 luma abs diff between static frames)
    "flicker_mean_warn": 3.5,
    "flicker_mean_fail": 6.5,
    "flicker_p995_warn": 24.0,
    "flicker_p995_fail": 42.0,
    # Indoor / underwater black-level washout (1st percentile 0..255 luma)
    "indoor_black_p01_warn": 38.0,
    "indoor_black_p01_fail": 54.0,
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
    "labpbr_metal_spec_min": 45.0,
    "labpbr_baseline_warn_ratio": 0.85,
    # Overhang rain across micro-angles: positive thin-line streak energy (0..255 luma above
    # background), off-axis display-dither-safe FFT lattice peak ratio (deadzone ignores +/-1/255
    # SDR de-banding IGN while catching real dot matrices), and weakest/strongest angle ratio.
    "overhang_rain_energy_min": 0.14,
    "overhang_rain_deep_energy_min": 0.10,
    "overhang_rain_lattice_warn": 30.0,
    "overhang_rain_lattice_fail": 60.0,
    "overhang_rain_angle_ratio_warn": 0.45,
    "overhang_rain_angle_ratio_fail": 0.25,
    # Frame-by-frame burst video recording thresholds (consecutive in-game frames).
    "video_static_mean_diff_warn": 2.5,
    "video_static_mean_diff_fail": 5.5,
    "video_static_p995_warn": 22.0,
    "video_static_p995_fail": 40.0,
    "video_firefly_px_frac_warn": 0.0015,
    "video_firefly_px_frac_fail": 0.0050,
    "video_rain_wipe_energy_min": 0.12,
    "video_rain_lattice_warn": 30.0,
    "video_rain_lattice_fail": 60.0,
    "video_skylight_checker_warn": 1.6,
    "video_skylight_checker_fail": 2.8,
    "video_whip_tail_diff_warn": 3.5,
    "video_whip_tail_diff_fail": 7.0,
    "video_exposure_osc_warn": 0.45,
    "video_exposure_osc_fail": 0.70,
    # Wetness footprint hard-edge fraction in DEBUG_VIEW=6 after 3x3 smoothing of nearest-sampled
    # render-res guide texels (BEFORE cliff ~0.29, AFTER soft penumbra ~0.001).
    "wet_cutline_hard_frac_warn": 0.08,
    "wet_cutline_hard_frac_fail": 0.16,
    "wet_cutline_jump_min": 18.0,
    # Narrow skylight godrays: godray-on over godray-off 2x2 checker energy ratio, minimum
    # |dx/dy| screen slope of the brightest shaft, and indoor stone-wall GI blotchiness
    # (plane-detrended coarse wall residual gradient & std to catch ReSTIR GI maze/worm clustering).
    "skylight_checker_ratio_warn": 1.20,
    "skylight_checker_ratio_fail": 1.40,
    "skylight_beam_slope_warn": 0.25,
    "skylight_beam_slope_fail": 0.12,
    "skylight_beam_excess_min": 18.0,
    "skylight_wall_blotch_grad_warn": 4.5,
    "skylight_wall_blotch_grad_fail": 7.5,
    "skylight_wall_blotch_std_warn": 9.0,
    "skylight_wall_blotch_std_fail": 15.0,
    "skylight_wall_blotch_baseline_warn_ratio": 1.8,
    "skylight_wall_blotch_baseline_fail_ratio": 2.5,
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
SEGMENT_RE = re.compile(r"visual test segment (start|end) (\S+) epochMs=(\d+)")

# Shots captured mid-adaptation, mid-spin, or as debug guides are excluded from the global
# clipHigh gate because their exposure is transient or not scene-referred by design.
CLIP_EXEMPT_TAGS = ("falsecolor", "debug-", "-dv6", "transition-early", "mouse-whip")

OVERHANG_LIP_SHOTS = (
    "overhang-rain-level-a",
    "overhang-rain-level-b",
    "overhang-rain-up-a",
    "overhang-rain-up-b",
)
OVERHANG_RAIN_SHOTS = OVERHANG_LIP_SHOTS + ("overhang-rain-deep",)
# (y0, y1, x0, x1) fractions of the frame.
WET_CUTLINE_ROI = (0.48, 0.62, 0.34, 0.66)
SKYLIGHT_ROI = (0.02, 0.90, 0.05, 0.95)

# (file name, scene id, columns, [(panel label, shot suffix), ...])
EXTREME_PACKS: tuple[tuple[str, str, int, tuple[tuple[str, str], ...]], ...] = (
    (
        "diag_godrays_halo_pack.jpg",
        "godrays-halo",
        2,
        (
            ("2x2 Skylight Godrays", "skylight-oblique-godrays"),
            ("2x2 Skylight Godrays Off", "skylight-godrays-off"),
            ("Indoor Glowstone/Lantern Halo", "lantern-close-halo"),
            ("Halo, Local Light Cones Off", "lantern-close-halo-cones-off"),
            ("Outdoor Gap Godrays", "outdoor-gap-godrays"),
            ("Mouse-Whip Disocclusion", "mouse-whip-disocclusion"),
        ),
    ),
    (
        "diag_overhang_rain_pack.jpg",
        "overhang-rain",
        2,
        (
            ("Overhang Rain Level A", "overhang-rain-level-a"),
            ("Overhang Rain Level B", "overhang-rain-level-b"),
            ("Overhang Rain Up A", "overhang-rain-up-a"),
            ("Overhang Rain Up B", "overhang-rain-up-b"),
            ("Overhang Rain Deep (7 blocks back)", "overhang-rain-deep"),
            ("Overhang Corner 45deg Grazing", "corner-grazing-45"),
            ("Rain Heightmap Edge Panorama", "rain-heightmap-edge"),
        ),
    ),
    (
        "diag_overlook_extremes_pack.jpg",
        "overlook-extremes",
        2,
        (
            ("Floating Platform Overlook (Lit)", "overlook-platform-lit"),
            ("Floating Platform Overlook (DV=6)", "overlook-platform-dv6"),
            ("Half-Waterline Look-Down", "halfline-lookdown"),
            ("Half-Waterline Look-Up", "halfline-lookup"),
            ("Dark->Sunrise Transition (Early)", "sunrise-transition-early"),
            ("Dark->Sunrise Transition (Settled)", "sunrise-transition-settled"),
        ),
    ),
)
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
    segments: dict[str, dict[str, int]] = {}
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

        m_seg = SEGMENT_RE.search(line)
        if m_seg:
            phase, seg_name, epoch_ms = m_seg.group(1), m_seg.group(2), int(m_seg.group(3))
            seg = segments.setdefault(seg_name, {})
            seg[f"{phase}_epoch_ms"] = epoch_ms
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
        "segments": segments,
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


def checker_energy(luma: np.ndarray) -> float:
    """Mean magnitude of the 2x2 checkerboard (Nyquist in both axes) component."""
    h = (luma.shape[0] // 2) * 2
    w = (luma.shape[1] // 2) * 2
    if h < 2 or w < 2:
        return 0.0
    x = luma[:h, :w] - float(np.mean(luma[:h, :w]))
    k = x[0::2, 0::2] + x[1::2, 1::2] - x[0::2, 1::2] - x[1::2, 0::2]
    return float(np.mean(np.abs(k)) * 0.25)


def box_blur_1d(arr: np.ndarray, radius: int, axis: int) -> np.ndarray:
    """Edge-clamped box blur of width ``2 * radius + 1`` along ``axis``."""
    if radius <= 0:
        return arr.copy()
    pad = [(0, 0)] * arr.ndim
    pad[axis] = (radius + 1, radius)
    padded = np.pad(arr, pad, mode="edge")
    c = np.cumsum(padded, axis=axis, dtype=np.float64)
    n = arr.shape[axis]
    hi = np.take(c, np.arange(2 * radius + 1, 2 * radius + 1 + n), axis=axis)
    lo = np.take(c, np.arange(0, n), axis=axis)
    return ((hi - lo) / float(2 * radius + 1)).astype(np.float32)


def streak_metrics(luma: np.ndarray) -> dict[str, float]:
    """Rain streak energy and anisotropy on a high-passed region.

    Energy is the mean absolute horizontal high-pass response, which thin near-vertical streaks
    excite strongly. Anisotropy compares horizontal to vertical gradient magnitude of the
    high-passed image: streaks give values well above 1, an isotropic dot lattice stays near 1.
    """
    if luma.shape[0] < 8 or luma.shape[1] < 8:
        return {"energy": 0.0, "anisotropy": 1.0, "checker": 0.0}
    low = box_blur_1d(box_blur_1d(luma, 6, axis=1), 6, axis=0)
    hp = luma - low
    energy = float(np.mean(np.abs(luma - box_blur_1d(luma, 4, axis=1))))
    gx = float(np.mean(np.abs(np.diff(hp, axis=1))))
    gy = float(np.mean(np.abs(np.diff(hp, axis=0))))
    return {
        "energy": energy,
        "anisotropy": gx / max(gy, 1e-4),
        "checker": checker_energy(luma),
    }


def positive_streak_energy(luma: np.ndarray, deadzone: float = 1.5) -> float:
    """Mean bright thin-line residual above horizontal local average (captures rain streaks)."""
    if luma.shape[0] < 8 or luma.shape[1] < 12:
        return 0.0
    hp_h = luma - box_blur_1d(luma, 4, axis=1)
    return float(np.mean(np.clip(hp_h - deadzone, 0.0, None)))


def lattice_peak_ratio(
    luma: np.ndarray, clip: float = 8.0, deadzone: float = 1.5
) -> dict[str, float]:
    """Two-quadrant off-axis high-pass FFT lattice ratio above a display-dither deadzone.

    A 2D screen-space dot matrix produces reciprocal lattice peaks in BOTH upper diagonal
    quadrants (``fx > 0, fy > 0`` and ``fx < 0, fy > 0``), whereas parallel slanted rain streaks
    concentrate energy along a single normal ridge (one quadrant high, orthogonal quadrant near
    baseline). Taking ``min(q1_peak, q2_peak)`` separates 2D dot matrices from slanted streaks,
    while zeroing residuals within ``deadzone`` ignores +/-1/255 SDR IGN display de-banding.
    """
    if luma.shape[0] < 16 or luma.shape[1] < 16:
        return {"ratio": 0.0, "q1": 0.0, "q2": 0.0, "fy": 0.0, "fx": 0.0}
    low = box_blur_1d(box_blur_1d(luma, 6, axis=1), 6, axis=0)
    hp_raw = luma - low
    hp = np.where(np.abs(hp_raw) > deadzone, np.clip(hp_raw, -clip, clip), 0.0)
    if float(np.max(np.abs(hp))) <= 0.0:
        return {"ratio": 0.0, "q1": 0.0, "q2": 0.0, "fy": 0.0, "fx": 0.0}
    h, w = hp.shape
    win = np.outer(np.hanning(h), np.hanning(w))
    power = np.abs(np.fft.fftshift(np.fft.fft2(hp * win))) ** 2
    cy, cx = h // 2, w // 2
    yy, xx = np.mgrid[0:h, 0:w]
    fy = (yy - cy) / h
    fx = (xx - cx) / w
    q1 = (fx > 0.025) & (fy > 0.025)
    q2 = (fx < -0.025) & (fy > 0.025)
    mask = q1 | q2
    vals = power[mask]
    p99 = float(np.percentile(vals, 99.0))
    if p99 <= 1e-9:
        return {"ratio": 0.0, "q1": 0.0, "q2": 0.0, "fy": 0.0, "fx": 0.0}
    r1 = float(np.max(power[q1])) / p99
    r2 = float(np.max(power[q2])) / p99
    weak_mask = q1 if r1 <= r2 else q2
    idx = int(np.argmax(np.where(weak_mask, power, 0.0)))
    py, px = divmod(idx, w)
    return {
        "ratio": min(r1, r2),
        "q1": r1,
        "q2": r2,
        "fy": (py - cy) / h,
        "fx": (px - cx) / w,
    }


def bright_row_band(luma: np.ndarray, y_max_frac: float = 0.80, rel: float = 0.60) -> tuple[int, int]:
    """Longest run of rows (above ``y_max_frac``) whose mean luma is near the brightest rows.

    Used to find the open-sky band between a dark overhang ceiling and the ground.
    """
    h = luma.shape[0]
    limit = max(1, int(h * y_max_frac))
    rows = np.mean(luma[:limit], axis=1)
    thresh = float(np.percentile(rows, 95.0)) * rel
    ok = rows >= thresh
    best = (0, 0)
    start = None
    for i, v in enumerate(list(ok) + [False]):
        if v and start is None:
            start = i
        elif not v and start is not None:
            if i - start > best[1] - best[0]:
                best = (start, i)
            start = None
    return best


def hard_edge_fraction(
    luma: np.ndarray, span: int = 8, jump_min: float = 20.0, hard_ratio: float = 0.6
) -> dict[str, float]:
    """Share of large luma transitions that happen within a single pixel.

    For every pixel pair ``span`` apart (both axes) whose difference exceeds ``jump_min``, the
    largest single-pixel step inside the span is divided by the total jump. A razor-sharp cut
    gives ~1.0; a penumbra spread over the span gives ~1/span. Returns the fraction of such
    transitions with ratio above ``hard_ratio`` and the number of transitions considered.
    """
    hard = 0
    total = 0
    for axis in (0, 1):
        n = luma.shape[axis]
        if n <= span + 1:
            continue
        d1 = np.abs(np.diff(luma, axis=axis))
        far = np.abs(
            np.take(luma, np.arange(span, n), axis=axis) - np.take(luma, np.arange(0, n - span), axis=axis)
        )
        step_max = np.take(d1, np.arange(0, n - span), axis=axis)
        for k in range(1, span):
            step_max = np.maximum(step_max, np.take(d1, np.arange(k, n - span + k), axis=axis))
        sel = far > jump_min
        cnt = int(np.count_nonzero(sel))
        if cnt:
            ratio = step_max[sel] / np.maximum(far[sel], 1e-3)
            hard += int(np.count_nonzero(ratio > hard_ratio))
            total += cnt
    return {"hard_frac": (hard / total) if total else 0.0, "transitions": float(total)}


def wall_blotchiness(luma: np.ndarray, grid: int = 20) -> dict[str, float]:
    """Low-frequency GI blotchiness and dark/bright dead-zone clustering on a wall ROI.

    Downsamples the ROI to a scale-invariant ``grid x grid`` lattice and subtracts a 2D linear
    plane fit so smooth natural lighting falloff produces near-zero residual while ReSTIR GI
    maze/worm clustering produces elevated residual std, neighbor gradient, and dark-hole fraction.
    """
    if luma.shape[0] < 16 or luma.shape[1] < 16:
        return {"resid_std": 0.0, "resid_grad": 0.0, "dark_hole_frac": 0.0}
    sm = np.asarray(
        Image.fromarray(luma.astype(np.float32)).resize((grid, grid), Image.Resampling.BILINEAR),
        dtype=np.float64,
    )
    yy, xx = np.mgrid[0:grid, 0:grid]
    design = np.column_stack([xx.ravel(), yy.ravel(), np.ones(grid * grid, dtype=np.float64)])
    coef, *_ = np.linalg.lstsq(design, sm.ravel(), rcond=None)
    resid = (sm.ravel() - design @ coef).reshape(grid, grid)
    gx = float(np.mean(np.abs(np.diff(resid, axis=1))))
    gy = float(np.mean(np.abs(np.diff(resid, axis=0))))
    return {
        "resid_std": float(np.std(resid)),
        "resid_grad": 0.5 * (gx + gy),
        "dark_hole_frac": float(np.mean(resid < -15.0)),
    }


def beam_slope(luma: np.ndarray, excess_min: float = 18.0) -> dict[str, float]:
    """Screen-space slope |dx/dy| of the brightest shaft plus its row coverage.

    Per row, the excess over the row median is thresholded and its x-centroid taken; a weighted
    least-squares line through those centroids gives the slope. A straight-down fog column
    yields ~0, a side-on low-sun shaft a clearly non-zero slope.
    """
    h, w = luma.shape
    xs = np.arange(w, dtype=np.float64)
    ys: list[float] = []
    cs: list[float] = []
    ws: list[float] = []
    for y in range(h):
        row = luma[y].astype(np.float64)
        ex = row - float(np.median(row))
        peak = float(np.max(ex))
        if peak < excess_min:
            continue
        wgt = np.clip(ex - 0.5 * peak, 0.0, None)
        s = float(np.sum(wgt))
        if s <= 0.0:
            continue
        ys.append(float(y))
        cs.append(float(np.sum(wgt * xs) / s))
        ws.append(peak)
    coverage = len(ys) / max(h, 1)
    if len(ys) < 8:
        return {"slope": 0.0, "coverage": coverage, "peak_excess": max(ws) if ws else 0.0}
    y_arr, c_arr, w_arr = np.array(ys), np.array(cs), np.array(ws)
    ym = float(np.average(y_arr, weights=w_arr))
    cm = float(np.average(c_arr, weights=w_arr))
    var = float(np.sum(w_arr * (y_arr - ym) ** 2))
    slope = float(np.sum(w_arr * (y_arr - ym) * (c_arr - cm)) / var) if var > 1e-6 else 0.0
    return {"slope": abs(slope), "coverage": coverage, "peak_excess": float(np.max(w_arr))}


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
        if any(tag in sname for tag in CLIP_EXEMPT_TAGS):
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
        if metal_spec_mean < th["labpbr_metal_spec_min"]:
            l_status = "FAIL"
            l_notes.append(f"LabPBR metal specular guide too dark ({metal_spec_mean:.1f})")
        base_lab = (baseline or {}).get("image_metrics", {}).get("labpbr_guides") or {}
        for key, cur in (
            ("normal_guide_sharpness", n_sharp),
            ("metal_specular_guide_mean", metal_spec_mean),
        ):
            ref = base_lab.get(key)
            if ref and ref > 1e-3:
                ratio = cur / ref
                l_metrics[f"{key}_baseline_ratio"] = round(ratio, 3)
                if ratio < th["labpbr_baseline_warn_ratio"] and l_status == "PASS":
                    l_status = "WARN"
                    l_notes.append(f"{key} {cur:.1f} is {ratio:.2f}x baseline {ref:.1f}")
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

    # --- 8. Overhang Rain Across Micro-Angles (non-empty, non-dot-matrix, no screen wipe) ---
    checks.append(_check_overhang_rain(shots_dir, th, metrics_snapshot))

    # --- 9. Elevated Overlook DEBUG_VIEW=6 Wetness Footprint Cutline ---
    checks.append(_check_wet_cutline(shots_dir, th, metrics_snapshot))

    # --- 10. Narrow Skylight Godrays (2x2 checker noise + oblique beam + indoor wall GI smoothness) ---
    checks.append(_check_skylight_godrays(shots_dir, th, metrics_snapshot, baseline))

    # --- 11. Recorded Video Frame-by-Frame Analysis + Filmstrips ---
    checks.append(
        analyze_video_segments(run_dir, telemetry, th, diag_dir, diagnostics_index, metrics_snapshot)
    )

    # --- Build Diagnostic Contact Sheets ---
    def open_if(p: Path | None) -> Image.Image | None:
        return Image.open(p).convert("RGB") if p and p.exists() else None

    for pack_name, scene, cols, entries in EXTREME_PACKS:
        panels: list[tuple[str, Image.Image]] = []
        for lbl, suf in entries:
            im = open_if(find_shot(shots_dir, suf))
            if im:
                panels.append((lbl, im))
        if panels:
            out = diag_dir / pack_name
            save_contact_sheet(panels, out, cols=cols, tile_width=640 if cols == 2 else 440)
            diagnostics_index.append({"name": out.name, "kind": "contact_sheet", "scene": scene})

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


def _status_from(value: float, warn: float, fail: float, higher_is_worse: bool) -> str:
    if higher_is_worse:
        if value > fail:
            return "FAIL"
        if value > warn:
            return "WARN"
        return "PASS"
    if value < fail:
        return "FAIL"
    if value < warn:
        return "WARN"
    return "PASS"


def _worst(*statuses: str) -> str:
    order = {"PASS": 0, "SKIP": 0, "WARN": 1, "FAIL": 2}
    return max(statuses, key=lambda s: order.get(s, 0)) if statuses else "PASS"


def _overhang_opening_roi(luma: np.ndarray) -> tuple[np.ndarray, int]:
    """Return the center open-air/backdrop ROI below the overhang ceiling."""
    y0, y1 = bright_row_band(luma)
    band_h = y1 - y0
    if band_h < 24:
        return np.empty((0, 0), dtype=np.float32), band_h
    pad_y = min(12, band_h // 6)
    w = luma.shape[1]
    return luma[y0 + pad_y : y1 - pad_y, int(w * 0.25) : int(w * 0.75)], band_h


def _check_overhang_rain(
    shots_dir: Path, th: dict[str, float], snapshot: dict[str, Any]
) -> CheckResult:
    per_angle: dict[str, dict[str, float]] = {}
    for suf in OVERHANG_RAIN_SHOTS:
        p = find_shot(shots_dir, suf)
        if not p:
            continue
        luma = rgb_to_luma(load_rgb_f32(p))
        roi, band_h = _overhang_opening_roi(luma)
        if roi.size == 0:
            per_angle[suf] = {
                "energy": 0.0, "anisotropy": 1.0, "checker": 0.0, "lattice_peak": 0.0,
                "band_rows": float(band_h),
            }
            continue
        m = streak_metrics(roi)
        m["energy"] = positive_streak_energy(roi)
        lat = lattice_peak_ratio(roi)
        m["lattice_peak"] = lat["ratio"]
        m["lattice_fy"] = lat["fy"]
        m["lattice_fx"] = lat["fx"]
        m["band_rows"] = float(band_h)
        per_angle[suf] = {k: round(v, 3) for k, v in m.items()}
    if not per_angle:
        return CheckResult("overhang_rain", "SKIP", "overhang-rain shots missing")

    lip_energies = [per_angle[s]["energy"] for s in OVERHANG_LIP_SHOTS if s in per_angle]
    e_max = max(lip_energies) if lip_energies else max(v["energy"] for v in per_angle.values())
    angle_ratio = (min(lip_energies) / e_max) if (lip_energies and e_max > 1e-6) else 1.0
    notes: list[str] = []
    status = "PASS"
    for suf, v in per_angle.items():
        min_req = (
            th["overhang_rain_deep_energy_min"]
            if suf == "overhang-rain-deep"
            else th["overhang_rain_energy_min"]
        )
        if v["energy"] < min_req:
            status = "FAIL"
            notes.append(f"{suf}: rain empty (energy={v['energy']:.2f} < {min_req:.2f})")
            continue
        a_status = _status_from(
            v["lattice_peak"], th["overhang_rain_lattice_warn"], th["overhang_rain_lattice_fail"], True
        )
        if a_status != "PASS":
            notes.append(f"{suf}: dot-matrix lattice peak={v['lattice_peak']:.0f}")
        status = _worst(status, a_status)
    r_status = _status_from(
        angle_ratio, th["overhang_rain_angle_ratio_warn"], th["overhang_rain_angle_ratio_fail"], False
    )
    if r_status != "PASS":
        notes.append(f"lip micro-angle energy ratio={angle_ratio:.2f} (rain wipe)")
    status = _worst(status, r_status)
    all_energies = [v["energy"] for v in per_angle.values()]
    metrics = {"per_angle": per_angle, "angle_energy_ratio": round(angle_ratio, 3)}
    snapshot["image_metrics"]["overhang_rain"] = metrics
    summary = (
        f"{len(per_angle)} angles, energy={min(all_energies):.2f}..{max(all_energies):.2f}, "
        f"lattice_max={max(v['lattice_peak'] for v in per_angle.values()):.1f}, lip_ratio={angle_ratio:.2f}"
        + (f" — {'; '.join(notes)}" if notes else "")
    )
    return CheckResult("overhang_rain", status, summary, metrics)


def _check_wet_cutline(
    shots_dir: Path, th: dict[str, float], snapshot: dict[str, Any]
) -> CheckResult:
    p = find_shot(shots_dir, "overlook-platform-dv6")
    if not p:
        return CheckResult("wet_cutline", "SKIP", "overlook-platform-dv6 missing")
    luma = rgb_to_luma(load_rgb_f32(p))
    roi = crop_roi(luma, *WET_CUTLINE_ROI)
    # 3x3 pre-smooth removes 1.72x nearest-sampled guide texel stairsteps while preserving real
    # block-grid cutlines (~0.29 BEFORE vs ~0.001 AFTER C2 penumbra).
    roi_smooth = box_blur_1d(box_blur_1d(roi, 1, axis=0), 1, axis=1)
    m = hard_edge_fraction(roi_smooth, span=16, jump_min=th["wet_cutline_jump_min"], hard_ratio=0.35)
    col_r, row_r = grid_discontinuity_ratio(roi_smooth)
    metrics = {
        "hard_edge_frac": round(m["hard_frac"], 4),
        "transitions": int(m["transitions"]),
        "col_grad_ratio": round(col_r, 2),
        "row_grad_ratio": round(row_r, 2),
    }
    snapshot["image_metrics"]["wet_cutline"] = metrics
    status = _status_from(
        m["hard_frac"], th["wet_cutline_hard_frac_warn"], th["wet_cutline_hard_frac_fail"], True
    )
    summary = f"DV6 footprint hard-edge frac={m['hard_frac']:.4f} over {int(m['transitions'])} transitions"
    if status != "PASS":
        summary += " — hard block-grid wetness cutline under floating platform"
    return CheckResult("wet_cutline", status, summary, metrics)


SKYLIGHT_RIGHT_WALL_ROI = (0.35, 0.88, 0.74, 0.97)
SKYLIGHT_BACK_WALL_ROI = (0.58, 0.92, 0.40, 0.68)


def _check_skylight_godrays(
    shots_dir: Path,
    th: dict[str, float],
    snapshot: dict[str, Any],
    baseline: dict[str, Any] | None = None,
) -> CheckResult:
    on_p = find_shot(shots_dir, "skylight-oblique-godrays")
    off_p = find_shot(shots_dir, "skylight-godrays-off")
    if not on_p:
        return CheckResult("skylight_godrays", "SKIP", "skylight-oblique-godrays missing")
    on = rgb_to_luma(load_rgb_f32(on_p))
    roi = SKYLIGHT_ROI
    on_roi = crop_roi(on, *roi)
    metrics: dict[str, Any] = {}
    notes: list[str] = []
    status = "PASS"
    off: np.ndarray | None = None
    if off_p:
        off = rgb_to_luma(load_rgb_f32(off_p))
        off_roi = crop_roi(off, *roi)
        c_on, c_off = checker_energy(on_roi), checker_energy(off_roi)
        ratio = c_on / max(c_off, 1e-3)
        metrics.update(
            {"checker_on": round(c_on, 3), "checker_off": round(c_off, 3), "checker_ratio": round(ratio, 3)}
        )
        c_status = _status_from(
            ratio, th["skylight_checker_ratio_warn"], th["skylight_checker_ratio_fail"], True
        )
        if c_status != "PASS":
            notes.append(f"godray 2x2 checker ratio={ratio:.2f}")
        status = _worst(status, c_status)
    b = beam_slope(on_roi, excess_min=th["skylight_beam_excess_min"])
    metrics.update({k: round(v, 3) for k, v in b.items()})
    if b["peak_excess"] < th["skylight_beam_excess_min"] or b["coverage"] < 0.15:
        status = "FAIL"
        notes.append(f"no visible shaft (peak excess={b['peak_excess']:.1f}, coverage={b['coverage']:.2f})")
    else:
        s_status = _status_from(b["slope"], th["skylight_beam_slope_warn"], th["skylight_beam_slope_fail"], False)
        if s_status != "PASS":
            notes.append(f"shaft not oblique (|dx/dy|={b['slope']:.2f}, vertical fog column)")
        status = _worst(status, s_status)

    # Check indoor stone walls away from the diagonal beam for low-frequency GI maze/worm blotches.
    wall_samples = [wall_blotchiness(crop_roi(on, *SKYLIGHT_RIGHT_WALL_ROI))]
    if off is not None:
        wall_samples.append(wall_blotchiness(crop_roi(off, *SKYLIGHT_RIGHT_WALL_ROI)))
        wall_samples.append(wall_blotchiness(crop_roi(off, *SKYLIGHT_BACK_WALL_ROI)))
    wall_grad = max(s["resid_grad"] for s in wall_samples)
    wall_std = max(s["resid_std"] for s in wall_samples)
    wall_holes = max(s["dark_hole_frac"] for s in wall_samples)
    metrics.update(
        {
            "wall_blotch_grad": round(wall_grad, 2),
            "wall_blotch_std": round(wall_std, 2),
            "wall_dark_hole_frac": round(wall_holes, 4),
        }
    )
    w_status = _worst(
        _status_from(wall_grad, th["skylight_wall_blotch_grad_warn"], th["skylight_wall_blotch_grad_fail"], True),
        _status_from(wall_std, th["skylight_wall_blotch_std_warn"], th["skylight_wall_blotch_std_fail"], True),
    )
    base_sky = (baseline or {}).get("image_metrics", {}).get("skylight_godrays") or {}
    base_grad = base_sky.get("wall_blotch_grad")
    if base_grad and base_grad > 0.5:
        g_ratio = wall_grad / base_grad
        metrics["wall_blotch_grad_baseline_ratio"] = round(g_ratio, 3)
        w_status = _worst(
            w_status,
            _status_from(
                g_ratio,
                th["skylight_wall_blotch_baseline_warn_ratio"],
                th["skylight_wall_blotch_baseline_fail_ratio"],
                True,
            ),
        )
    if w_status != "PASS":
        notes.append(f"indoor wall GI blotchiness grad={wall_grad:.2f} std={wall_std:.2f}")
    status = _worst(status, w_status)

    snapshot["image_metrics"]["skylight_godrays"] = metrics
    summary = (
        f"checker_ratio={metrics.get('checker_ratio')}, slope={b['slope']:.2f}, "
        f"coverage={b['coverage']:.2f}, wall_blotch={wall_grad:.2f}/{wall_std:.2f}"
        + (f" — {'; '.join(notes)}" if notes else "")
    )
    return CheckResult("skylight_godrays", status, summary, metrics)


def save_filmstrip(
    frames_rgb: list[tuple[str, np.ndarray]],
    dst_path: Path,
    max_width: int = 1280,
    quality: int = 86,
) -> None:
    """Save a compact horizontal strip of annotated RGB frames (uint8 or float32) as JPEG."""
    if not frames_rgb:
        return
    cols = len(frames_rgb)
    pad = 6
    tile_w = max(160, (max_width - (cols + 1) * pad) // cols)
    panels = [
        (label, Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), mode="RGB"))
        for label, arr in frames_rgb
    ]
    save_contact_sheet(panels, dst_path, cols=cols, tile_width=tile_w, quality=quality)


def evaluate_video_segment_frames(
    seg_name: str,
    lumas: list[np.ndarray],
    th: dict[str, float],
) -> dict[str, Any]:
    """Run frame-by-frame temporal analysis on consecutive decoded luma frames for one segment."""
    n = len(lumas)
    if n < 3:
        return {"status": "SKIP", "frames": n, "notes": ["fewer than 3 decoded frames"], "worst_idx": 0}

    mean_diffs: list[float] = []
    p995_diffs: list[float] = []
    firefly_fracs: list[float] = []
    luma_means: list[float] = [float(np.mean(f)) for f in lumas]

    for i in range(n - 1):
        d = np.abs(lumas[i + 1] - lumas[i])
        mean_diffs.append(float(np.mean(d)))
        p995_diffs.append(float(np.percentile(d, 99.5)))
        firefly_fracs.append(float(np.mean(d > 35.0)))

    status = "PASS"
    notes: list[str] = []
    metrics: dict[str, Any] = {
        "frames": n,
        "mean_diff_avg": round(float(np.mean(mean_diffs)), 3),
        "mean_diff_max": round(float(np.max(mean_diffs)), 3),
        "p995_diff_max": round(float(np.max(p995_diffs)), 2),
        "luma_mean_min": round(float(min(luma_means)), 2),
        "luma_mean_max": round(float(max(luma_means)), 2),
    }
    worst_idx = int(np.argmax(p995_diffs)) + 1

    if seg_name in ("cabin-static-firefly", "emissive-static-flicker"):
        # Skip the first 2 frames after marker to avoid screenshot HUD/disk stalls at start.
        md = mean_diffs[1:] if len(mean_diffs) > 3 else mean_diffs
        p9 = p995_diffs[1:] if len(p995_diffs) > 3 else p995_diffs
        ff = firefly_fracs[1:] if len(firefly_fracs) > 3 else firefly_fracs
        max_md, max_p9, max_ff = max(md), max(p9), max(ff)
        worst_idx = int(np.argmax(ff if max_ff > 0 else p9)) + 2
        metrics["firefly_px_frac_max"] = round(max_ff, 6)
        s_md = _status_from(max_md, th["video_static_mean_diff_warn"], th["video_static_mean_diff_fail"], True)
        s_p9 = _status_from(max_p9, th["video_static_p995_warn"], th["video_static_p995_fail"], True)
        s_ff = _status_from(max_ff, th["video_firefly_px_frac_warn"], th["video_firefly_px_frac_fail"], True)
        status = _worst(s_md, s_p9, s_ff)
        if status != "PASS":
            notes.append(f"static flicker/firefly max_diff={max_md:.2f} p995={max_p9:.1f} spike_px={max_ff:.4%}")

    elif seg_name == "overhang-rain-sweep":
        energies: list[float] = []
        lattices: list[float] = []
        for f in lumas:
            roi, _ = _overhang_opening_roi(f)
            if roi.size == 0:
                energies.append(0.0)
                lattices.append(0.0)
            else:
                energies.append(positive_streak_energy(roi))
                lattices.append(lattice_peak_ratio(roi)["ratio"])
        min_e, max_e, max_lat = min(energies), max(energies), max(lattices)
        min_e_idx = int(np.argmin(energies))
        max_lat_idx = int(np.argmax(lattices))
        wipe_frames = sum(1 for e in energies if e < th["video_rain_wipe_energy_min"])
        metrics.update(
            {
                "streak_energy_min": round(min_e, 3),
                "streak_energy_max": round(max_e, 3),
                "wipe_frames": wipe_frames,
                "lattice_peak_max": round(max_lat, 1),
            }
        )
        if wipe_frames > 0:
            status = "FAIL"
            worst_idx = min_e_idx
            notes.append(f"rain wipeout on {wipe_frames}/{n} frames (min energy={min_e:.3f} at f{min_e_idx})")
        s_lat = _status_from(max_lat, th["video_rain_lattice_warn"], th["video_rain_lattice_fail"], True)
        if s_lat != "PASS":
            if status == "PASS":
                worst_idx = max_lat_idx
            notes.append(f"dot-matrix lattice peak={max_lat:.0f} at f{max_lat_idx}")
            status = _worst(status, s_lat)

    elif seg_name == "skylight-godrays-pan":
        checkers = [checker_energy(crop_roi(f, *SKYLIGHT_ROI)) for f in lumas]
        max_c, med_c = max(checkers), float(np.median(checkers))
        worst_idx = int(np.argmax(checkers))
        metrics.update({"checker_median": round(med_c, 3), "checker_max": round(max_c, 3)})
        status = _status_from(max_c, th["video_skylight_checker_warn"], th["video_skylight_checker_fail"], True)
        if status != "PASS":
            notes.append(f"godray 2x2 checker peak={max_c:.2f} (median={med_c:.2f})")

    elif seg_name == "mouse-whip-recovery":
        peak_idx = int(np.argmax(mean_diffs))
        tail = mean_diffs[max(peak_idx + 4, int(len(mean_diffs) * 0.65)) :]
        tail_med = float(np.median(tail)) if tail else float(mean_diffs[-1])
        tail_max = float(max(tail)) if tail else float(mean_diffs[-1])
        worst_idx = peak_idx + 1
        metrics.update(
            {
                "whip_peak_diff": round(float(mean_diffs[peak_idx]), 2),
                "whip_peak_frame": peak_idx,
                "recovery_tail_median_diff": round(tail_med, 2),
                "recovery_tail_max_diff": round(tail_max, 2),
            }
        )
        status = _status_from(tail_med, th["video_whip_tail_diff_warn"], th["video_whip_tail_diff_fail"], True)
        if status != "PASS":
            notes.append(f"slow disocclusion recovery tail_median_diff={tail_med:.2f}")

    elif seg_name == "sunrise-exposure-sweep":
        # Measure exposure smoothness after the teleport jump frame.
        step_deltas = np.diff(np.array(luma_means, dtype=np.float64))
        jump_idx = int(np.argmax(np.abs(step_deltas)))
        adapt = step_deltas[jump_idx + 1 :]
        sig = adapt[np.abs(adapt) > 0.35]
        sign_flips = int(np.sum(np.diff(np.sign(sig)) != 0)) if len(sig) >= 3 else 0
        osc_ratio = sign_flips / max(len(sig) - 1, 1)
        worst_idx = min(n - 1, jump_idx + 1)
        metrics.update(
            {
                "teleport_frame": jump_idx,
                "luma_start": round(luma_means[0], 2),
                "luma_peak": round(max(luma_means), 2),
                "luma_settled": round(float(np.mean(luma_means[-5:])), 2),
                "oscillation_ratio": round(osc_ratio, 3),
            }
        )
        if len(sig) >= 6:
            status = _status_from(
                osc_ratio, th["video_exposure_osc_warn"], th["video_exposure_osc_fail"], True
            )
            if status != "PASS":
                notes.append(f"exposure oscillation ratio={osc_ratio:.2f} ({sign_flips} flips)")

    metrics["status"] = status
    metrics["worst_idx"] = min(max(worst_idx, 0), n - 1)
    metrics["notes"] = notes
    return metrics


def _assemble_burst_videos(scenario: str, rec_dir: Path, fps: int = 20) -> dict[str, Any]:
    """Encode direct in-game burst PNG sequences into per-segment MP4s and clean up raw PNGs."""
    if not SCREENSHOTS_DIR.exists():
        return {}
    prefix = f"burst-{scenario}-"
    grouped: dict[str, list[Path]] = {}
    for p in sorted(SCREENSHOTS_DIR.glob(f"{prefix}*-f*.png")):
        stem = p.stem[len(prefix) :]
        m = re.match(r"^(.+)-f(\d+)$", stem)
        if not m:
            continue
        grouped.setdefault(m.group(1), []).append(p)
    if not grouped:
        return {}

    rec_dir.mkdir(parents=True, exist_ok=True)
    ffmpeg = shutil.which("ffmpeg")
    segments_meta: dict[str, Any] = {}
    for seg_name, frames in grouped.items():
        frames = sorted(frames)
        mp4 = rec_dir / f"{seg_name}.mp4"
        encoded = False
        if ffmpeg:
            pattern = str(SCREENSHOTS_DIR / f"{prefix}{seg_name}-f%03d.png")
            cmd = [
                ffmpeg,
                "-y",
                "-hide_banner",
                "-loglevel",
                "warning",
                "-framerate",
                str(fps),
                "-i",
                pattern,
                "-c:v",
                "libx264",
                "-preset",
                "fast",
                "-crf",
                "16",
                "-pix_fmt",
                "yuv420p",
                str(mp4),
            ]
            res = subprocess.run(cmd, capture_output=True, text=True)
            encoded = res.returncode == 0 and mp4.exists()
        if encoded:
            segments_meta[seg_name] = {"video": mp4.name, "fps": fps, "frames": len(frames)}
            for p in frames:
                p.unlink(missing_ok=True)
        else:
            # Fallback if ffmpeg is unavailable: archive PNG frames inside recordings/<seg>/
            seg_dir = rec_dir / seg_name
            seg_dir.mkdir(parents=True, exist_ok=True)
            for p in frames:
                shutil.move(str(p), str(seg_dir / p.name))
            segments_meta[seg_name] = {"frames_dir": seg_name, "fps": fps, "frames": len(frames)}
    return segments_meta


def analyze_video_segments(
    run_dir: Path,
    telemetry: dict[str, Any],
    th: dict[str, float],
    diag_dir: Path,
    diagnostics_index: list[dict[str, str]],
    snapshot: dict[str, Any],
) -> CheckResult:
    """Decode recorded in-game MP4 segments frame-by-frame, verify stability, and save filmstrips."""
    rec_dir = run_dir / "recordings"
    meta_path = rec_dir / "video_meta.json"
    if not meta_path.exists():
        return CheckResult("video_frame_analysis", "SKIP", "no screen recording metadata found")

    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    burst_segments = meta.get("burst_segments")
    if not burst_segments:
        return CheckResult("video_frame_analysis", "SKIP", "no in-game burst segment recordings found")

    cv2_mod = None
    try:
        import cv2 as cv2_mod  # type: ignore[no-redef]
    except Exception:
        cv2_mod = None

    seg_results: dict[str, Any] = {}
    overall = "PASS"
    notes: list[str] = []
    analyzed_frames_total = 0
    fps_ref = 20.0

    for seg_name, info in burst_segments.items():
        frames_rgb: list[np.ndarray] = []
        lumas: list[np.ndarray] = []
        fps_ref = float(info.get("fps", 20.0))

        if "video" in info and cv2_mod is not None:
            video_path = rec_dir / info["video"]
            if video_path.exists():
                cap = cv2_mod.VideoCapture(str(video_path))
                if cap.isOpened():
                    try:
                        while True:
                            ok, bgr = cap.read()
                            if not ok:
                                break
                            rgb = cv2_mod.cvtColor(bgr, cv2_mod.COLOR_BGR2RGB)
                            frames_rgb.append(rgb)
                            lumas.append(rgb_to_luma(rgb.astype(np.float32)))
                    finally:
                        cap.release()
        elif "frames_dir" in info:
            seg_dir = rec_dir / info["frames_dir"]
            for p in sorted(seg_dir.glob("*.png")):
                arr = load_rgb_f32(p)
                frames_rgb.append(arr.astype(np.uint8))
                lumas.append(rgb_to_luma(arr))

        if len(lumas) < 3:
            continue
        analyzed_frames_total += len(lumas)
        res = evaluate_video_segment_frames(seg_name, lumas, th)
        seg_results[seg_name] = res
        overall = _worst(overall, res["status"])
        for note in res.get("notes", []):
            notes.append(f"{seg_name}: {note}")

        n_f = len(frames_rgb)
        picks = sorted(
            {
                0,
                n_f // 4,
                n_f // 2,
                (3 * n_f) // 4,
                n_f - 1,
                int(res.get("worst_idx", 0)),
            }
        )[:6]
        strip_panels = [
            (
                f"f{idx:02d}" + ("*" if idx == res.get("worst_idx") else "")
                + f" (Y={float(np.mean(lumas[idx])):.0f})",
                frames_rgb[idx],
            )
            for idx in picks
        ]
        out = diag_dir / f"filmstrip_{seg_name}.jpg"
        save_filmstrip(strip_panels, out, max_width=1280, quality=86)
        diagnostics_index.append({"name": out.name, "kind": "filmstrip", "scene": seg_name})

    if not seg_results:
        return CheckResult("video_frame_analysis", "SKIP", "no decodable video segments found")

    (run_dir / "video_metrics.json").write_text(
        json.dumps({"fps": fps_ref, "segments": seg_results}, indent=2),
        encoding="utf-8",
    )
    snapshot["image_metrics"]["video_frame_analysis"] = {
        k: {mk: mv for mk, mv in v.items() if mk != "notes"} for k, v in seg_results.items()
    }
    summary = (
        f"{len(seg_results)} segments, {analyzed_frames_total} in-game frames @ {fps_ref:.0f}fps"
        + (f" — {'; '.join(notes)}" if notes else " — all consecutive frames clean")
    )
    return CheckResult("video_frame_analysis", overall, summary, seg_results)


@contextmanager
def _record_screen_ddagrab(
    dst_mp4: Path, fps: int = 30
) -> Iterator[dict[str, Any] | None]:
    """Record the primary 1080p Windows display via ffmpeg ddagrab during a live-GPU run."""
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg or os.name != "nt":
        yield None
        return
    dst_mp4.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        ffmpeg,
        "-y",
        "-hide_banner",
        "-loglevel",
        "warning",
        "-filter_complex",
        f"ddagrab=framerate={fps}:draw_mouse=0,hwdownload,format=bgra",
        "-c:v",
        "libx264",
        "-preset",
        "ultrafast",
        "-crf",
        "20",
        "-pix_fmt",
        "yuv420p",
        str(dst_mp4),
    ]
    start_epoch_ms = int(time.time() * 1000)
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    info = {"video": dst_mp4.name, "start_epoch_ms": start_epoch_ms, "fps": fps}
    print(f"[visual_regression] Recording screen via ddagrab -> {dst_mp4.name} ({fps} fps)")
    try:
        yield info
    finally:
        try:
            if proc.stdin:
                proc.stdin.write(b"q\n")
                proc.stdin.flush()
            proc.communicate(timeout=15)
        except Exception:
            proc.kill()
            proc.wait(timeout=5)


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
    rec_dir: Path | None = None,
    video_fps: int = 20,
) -> tuple[dict[str, Any], dict[str, Any]]:
    archive_shots_dir.mkdir(parents=True, exist_ok=True)
    # Clear matching scenario screenshots & bursts before launch so stale files cannot mix.
    if SCREENSHOTS_DIR.exists():
        for stale in SCREENSHOTS_DIR.glob(f"*-{scenario}-*.png"):
            stale.unlink(missing_ok=True)
        for stale in SCREENSHOTS_DIR.glob(f"burst-{scenario}-*.png"):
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
    burst_meta = _assemble_burst_videos(scenario, rec_dir, fps=video_fps) if rec_dir else {}
    return parse_log_telemetry(log_text), burst_meta


def cmd_run(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir).resolve()
    shots_dir = out_dir / "screenshots"
    shots_dir.mkdir(parents=True, exist_ok=True)
    rec_dir = out_dir / "recordings"

    merged_telemetry: dict[str, Any] = {"shots": {}, "segments": {}, "rt_exceptions": []}
    burst_meta_all: dict[str, Any] = {}
    record_enabled = not args.no_record_video

    # Ensure vanilla options before running vanilla regression-suite.
    saved_options = _set_options_resource_packs("[]")
    try:
        if not args.skip_vanilla:
            t_van, burst_van = _run_visual_scenario(
                "regression-suite",
                args.dlss_quality,
                shots_dir,
                out_dir / "regression-suite.log",
                rec_dir=rec_dir if record_enabled else None,
                video_fps=args.video_fps,
            )
            merged_telemetry["shots"].update(t_van["shots"])
            merged_telemetry["segments"].update(t_van.get("segments", {}))
            merged_telemetry["rt_exceptions"].extend(t_van["rt_exceptions"])
            burst_meta_all.update(burst_van)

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
                t_lab, burst_lab = _run_visual_scenario(
                    "labpbr-accept",
                    args.dlss_quality,
                    shots_dir,
                    out_dir / "labpbr-accept.log",
                )
                merged_telemetry["shots"].update(t_lab["shots"])
                merged_telemetry["segments"].update(t_lab.get("segments", {}))
                merged_telemetry["rt_exceptions"].extend(t_lab["rt_exceptions"])
                burst_meta_all.update(burst_lab)
            finally:
                # Always clean up temporary SPBR mount unless --keep-spbr was explicitly passed.
                if not args.keep_spbr:
                    mounted_zip.unlink(missing_ok=True)
                    _set_options_resource_packs("[]")
    finally:
        if saved_options is not None and not args.keep_spbr:
            _set_options_resource_packs("[]")

    if burst_meta_all:
        rec_dir.mkdir(parents=True, exist_ok=True)
        (rec_dir / "video_meta.json").write_text(
            json.dumps({"burst_segments": burst_meta_all}, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )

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
    p_run.add_argument("--dlss-quality", type=int, default=1, choices=[0, 1, 2, 5])
    p_run.add_argument("--record-video", action="store_true", help="Encode in-game burst sequences to MP4")
    p_run.add_argument("--no-record-video", action="store_true", help="Disable burst MP4 assembly")
    p_run.add_argument("--video-fps", type=int, default=20, help="Burst video playback FPS (default 20)")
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
