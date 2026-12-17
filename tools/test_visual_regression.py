"""Unit tests for tools.visual_regression metric detectors and log parser."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

from tools import visual_regression as vr


def _save_arr(path: Path, arr: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), mode="RGB").save(path)


class VisualRegressionTests(unittest.TestCase):
    def test_parse_log_telemetry_extracts_gpu_fg_and_exposure(self) -> None:
        sample_log = "\n".join(
            [
                "[16:00:01] [Render thread/INFO] (Caustica) RT GPU timings (avg 70 frames, render=1114x626 display=1920x1080): total=11.40ms tlas=0.31 primary=0.40 fogHalf=0.55 indirect=7.80 dlssRr=1.32 rain=1.10",
                "[16:00:01] [Render thread/INFO] (Caustica) [FG present-rate] real=70 gen=210 realFps=69.5 totalPresentFps=278.0 multiFrameCount=3 (requested 3, driverMax 5) interpOk=210 interpFallbackDuplicate=0",
                "[16:00:01] [Render thread/INFO] (Caustica) RT exposure diag: evScene(EV100)=4.50 evTarget=-4.60 evApplied=-4.62 preExposure=0.04 clipLow=0.00% clipHigh=0.00% skyScale=1.00",
                "[16:00:01] [Render thread/INFO] (Caustica) visual test requested screenshot 01-regression-suite-emissive-wall-t0.png fps=70 window=1920x1080",
            ]
        )
        parsed = vr.parse_log_telemetry(sample_log)
        self.assertEqual(parsed["rt_exceptions"], [])
        shot = parsed["shots"]["01-regression-suite-emissive-wall-t0.png"]
        self.assertAlmostEqual(shot["gpu"]["total_ms"], 11.40)
        self.assertAlmostEqual(shot["gpu"]["passes_ms"]["rain"], 1.10)
        self.assertEqual(shot["fg"]["fallback_duplicates"], 0)
        self.assertAlmostEqual(shot["fg"]["present_fps"], 278.0)
        self.assertAlmostEqual(shot["exposure"]["clip_high_pct"], 0.0)

    def test_grid_discontinuity_catches_hard_vertical_cut(self) -> None:
        smooth = np.full((120, 200), 25.0, dtype=np.float32)
        rng = np.random.default_rng(7)
        smooth += rng.normal(0.0, 1.2, size=smooth.shape).astype(np.float32)
        col_clean, _ = vr.grid_discontinuity_ratio(smooth)
        self.assertLess(col_clean, 3.0)

        cut = smooth.copy()
        cut[:, 100:] += 45.0
        col_cut, _ = vr.grid_discontinuity_ratio(cut)
        self.assertGreater(col_cut, 10.0)

    def test_evaluate_run_detects_blur_flicker_washout_and_fg_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp)
            shots = run_dir / "screenshots"
            h, w = 120, 160

            # Blurry entity image -> FAIL entity_sharpness
            _save_arr(shots / "22-regression-suite-zombie-player-closeup.png", np.full((h, w, 3), 120.0))
            # Flickering emissive pair -> FAIL temporal_flicker
            _save_arr(shots / "01-regression-suite-emissive-wall-t0.png", np.full((h, w, 3), 50.0))
            _save_arr(shots / "02-regression-suite-emissive-wall-t1.png", np.full((h, w, 3), 90.0))
            # Washed-out indoor cabin -> FAIL exposure_and_clipping
            _save_arr(shots / "06-regression-suite-cabin-held-still-t0.png", np.full((h, w, 3), 85.0))
            # Glowing blue night water over dark shore -> FAIL night_water_luminance
            shore_img = np.full((h, w, 3), 8.0)
            shore_img[int(h * 0.44) : int(h * 0.76), :] = [45.0, 70.0, 140.0]
            _save_arr(shots / "17-regression-suite-night-water-shore.png", shore_img)

            telemetry = {
                "rt_exceptions": [],
                "shots": {
                    "01-regression-suite-emissive-wall-t0.png": {
                        "gpu": {"total_ms": 11.0, "passes_ms": {"total": 11.0}},
                        "fg": {"real_frames": 60, "present_fps": 280.0, "fallback_duplicates": 2},
                        "exposure": {"clip_high_pct": 0.0},
                    }
                },
            }
            (run_dir / "telemetry.json").write_text(json.dumps(telemetry), encoding="utf-8")

            res = vr.evaluate_run(run_dir)
            self.assertEqual(res["overall"], "FAIL")
            by_id = {c["check_id"]: c["status"] for c in res["checks"]}
            self.assertEqual(by_id["entity_sharpness"], "FAIL")
            self.assertEqual(by_id["temporal_flicker"], "FAIL")
            self.assertEqual(by_id["exposure_and_clipping"], "FAIL")
            self.assertEqual(by_id["night_water_luminance"], "FAIL")
            self.assertEqual(by_id["perf_and_fallback"], "FAIL")


if __name__ == "__main__":
    unittest.main()
