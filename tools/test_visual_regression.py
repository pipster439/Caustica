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


    def test_cabin_black_level_headroom(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp)
            img = np.full((120, 160, 3), 31.0)
            _save_arr(run_dir / "screenshots" / "06-regression-suite-cabin-held-still-t0.png", img)
            res = vr.evaluate_run(run_dir)
            by_id = {c["check_id"]: c["status"] for c in res["checks"]}
            self.assertEqual(by_id["exposure_and_clipping"], "PASS")

    def test_lattice_peak_separates_dot_matrix_from_streaks(self) -> None:
        rng = np.random.default_rng(3)
        h, w = 200, 600
        sky = np.full((h, w), 150.0) + rng.normal(0.0, 1.0, (h, w))
        dots = sky.copy()
        for y in range(0, h, 7):
            for x in range(0, w, 7):
                dots[y : y + 2, x : x + 2] += 6.0
        streaks = sky.copy()
        for _ in range(150):
            x = int(rng.integers(20, w - 40))
            y = int(rng.integers(0, h - 40))
            for k in range(30):
                streaks[y + k, x + int(k * 0.55)] += 35.0
        self.assertGreater(vr.lattice_peak_ratio(dots)["ratio"], 200.0)
        self.assertLess(vr.lattice_peak_ratio(streaks)["ratio"], 40.0)
        self.assertLess(vr.lattice_peak_ratio(sky)["ratio"], 20.0)

    def test_hard_edge_fraction_hard_vs_soft_cut(self) -> None:
        hard = np.full((80, 200), 40.0, dtype=np.float32)
        hard[:, 100:] = 160.0
        ramp = np.clip((np.arange(200, dtype=np.float32) - 88.0) / 24.0, 0.0, 1.0)
        soft = np.tile(40.0 + 120.0 * ramp, (80, 1)).astype(np.float32)
        self.assertGreater(vr.hard_edge_fraction(hard)["hard_frac"], 0.9)
        self.assertLess(vr.hard_edge_fraction(soft)["hard_frac"], 0.1)

    def test_beam_slope_vertical_column_vs_oblique_shaft(self) -> None:
        h, w = 200, 300
        vertical = np.full((h, w), 20.0, dtype=np.float32)
        vertical[:, 140:160] = 150.0
        oblique = np.full((h, w), 20.0, dtype=np.float32)
        for y in range(h):
            x0 = 60 + int(y * 0.6)
            oblique[y, x0 : x0 + 20] = 150.0
        self.assertLess(vr.beam_slope(vertical)["slope"], 0.05)
        self.assertAlmostEqual(vr.beam_slope(oblique)["slope"], 0.6, delta=0.08)

    def test_new_extreme_checks_flag_before_artifacts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp)
            shots = run_dir / "screenshots"
            h, w = 270, 480
            rng = np.random.default_rng(5)
            # Overhang rain: dark ceiling, bright sky band with a regular dot lattice; one
            # micro-angle has an empty sky band (full rain wipe).
            for i, suf in enumerate(vr.OVERHANG_RAIN_SHOTS):
                img = np.full((h, w, 3), 20.0)
                band = np.full((150, w), 160.0) + rng.normal(0.0, 1.0, (150, w))
                if i != 2:
                    for y in range(0, 150, 6):
                        for x in range(0, w, 6):
                            band[y : y + 2, x : x + 2] += 10.0
                img[60:210] = band[..., None]
                _save_arr(shots / f"{30 + i:02d}-regression-suite-{suf}.png", img)
            # DV6 overlook: razor-sharp dry diamond footprint inside WET_CUTLINE_ROI.
            dv6 = np.full((h, w, 3), 140.0)
            dv6[int(h * 0.50) : int(h * 0.60), int(w * 0.42) : int(w * 0.58)] = 50.0
            _save_arr(shots / "40-regression-suite-overlook-platform-dv6.png", dv6)
            # Skylight: perfectly vertical column, godray-on adds 2x2 checker noise.
            off = np.full((h, w, 3), 25.0)
            off[:, 220:260] = 150.0
            on = off.copy()
            on[0::2, 0::2] += 12.0
            on[1::2, 1::2] += 12.0
            _save_arr(shots / "23-regression-suite-skylight-oblique-godrays.png", on)
            _save_arr(shots / "24-regression-suite-skylight-godrays-off.png", off)

            res = vr.evaluate_run(run_dir)
            by_id = {c["check_id"]: c for c in res["checks"]}
            self.assertEqual(by_id["overhang_rain"]["status"], "FAIL")
            self.assertEqual(by_id["wet_cutline"]["status"], "FAIL")
            self.assertEqual(by_id["skylight_godrays"]["status"], "FAIL")
            self.assertGreater(by_id["skylight_godrays"]["metrics"]["checker_ratio"], 1.4)

    def test_labpbr_relative_baseline_warn(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp)
            shots = run_dir / "screenshots"
            rng = np.random.default_rng(9)
            normals = rng.uniform(0.0, 255.0, (200, 300, 3))
            _save_arr(shots / "05-labpbr-accept-debug-normals-dry.png", normals)
            _save_arr(shots / "07-labpbr-accept-debug-specular-dry.png", np.full((200, 300, 3), 120.0))
            res = vr.evaluate_run(run_dir)
            cur = {c["check_id"]: c for c in res["checks"]}["labpbr_guides"]
            self.assertEqual(cur["status"], "PASS")
            sharp = cur["metrics"]["normal_guide_sharpness"]
            baseline = {"image_metrics": {"labpbr_guides": {
                "normal_guide_sharpness": sharp / 0.7,
                "metal_specular_guide_mean": 120.0,
            }}}
            res2 = vr.evaluate_run(run_dir, baseline=baseline)
            cur2 = {c["check_id"]: c for c in res2["checks"]}["labpbr_guides"]
            self.assertEqual(cur2["status"], "WARN")

    def test_parse_log_telemetry_extracts_segment_markers(self) -> None:
        log = "\n".join(
            [
                "[00:01:00] [Render thread/INFO] (Caustica) visual test segment start overhang-rain-sweep epochMs=1700000001000",
                "[00:01:03] [Render thread/INFO] (Caustica) visual test segment end overhang-rain-sweep epochMs=1700000004000",
            ]
        )
        parsed = vr.parse_log_telemetry(log)
        self.assertEqual(
            parsed["segments"]["overhang-rain-sweep"],
            {"start_epoch_ms": 1700000001000, "end_epoch_ms": 1700000004000},
        )

    def test_lattice_peak_ignores_display_ign_dither_and_catches_real_dots(self) -> None:
        h, w = 200, 400
        yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
        # Replicate display/main.comp.slang +/-1/255 IGN de-banding dither on smooth sky.
        ign = np.mod(52.9829189 * np.mod(0.06711056 * xx + 0.00583715 * yy, 1.0), 1.0)
        sky_dither = 140.0 + (ign - 0.5) * 1.0
        self.assertLess(vr.lattice_peak_ratio(sky_dither)["ratio"], 5.0)

        # Real dot matrix (+6 luma) must still fire cleanly.
        dots = sky_dither.copy()
        for y in range(0, h, 7):
            for x in range(0, w, 7):
                dots[y : y + 2, x : x + 2] += 6.0
        self.assertGreater(vr.lattice_peak_ratio(dots)["ratio"], 100.0)

    def test_video_segment_frame_by_frame_analyzers(self) -> None:
        th = dict(vr.DEFAULT_THRESHOLDS)
        h, w = 160, 240
        rng = np.random.default_rng(11)

        # 1. Static cabin firefly: clean vs sudden spike frame
        base = np.full((h, w), 45.0, dtype=np.float32)
        clean_frames = [base + rng.normal(0.0, 0.3, (h, w)).astype(np.float32) for _ in range(8)]
        self.assertEqual(
            vr.evaluate_video_segment_frames("cabin-static-firefly", clean_frames, th)["status"], "PASS"
        )
        spiky = [f.copy() for f in clean_frames]
        spiky[4][20:40, 20:40] += 80.0
        self.assertEqual(
            vr.evaluate_video_segment_frames("cabin-static-firefly", spiky, th)["status"], "FAIL"
        )

        # 2. Overhang rain sweep: continuous streaks vs 1-frame rain wipeout
        def make_rain_frame(with_streaks: bool) -> np.ndarray:
            img = np.full((h, w), 20.0, dtype=np.float32)
            band = np.full((90, w), 145.0, dtype=np.float32)
            if with_streaks:
                for _ in range(120):
                    x = int(rng.integers(10, w - 15))
                    y = int(rng.integers(0, 60))
                    for k in range(24):
                        band[y + k, x + int(k * 0.3)] += 25.0
            img[35:125] = band
            return img

        rain_ok = [make_rain_frame(True) for _ in range(8)]
        self.assertEqual(
            vr.evaluate_video_segment_frames("overhang-rain-sweep", rain_ok, th)["status"], "PASS"
        )
        rain_wipe = list(rain_ok)
        rain_wipe[3] = make_rain_frame(False)
        res_wipe = vr.evaluate_video_segment_frames("overhang-rain-sweep", rain_wipe, th)
        self.assertEqual(res_wipe["status"], "FAIL")
        self.assertEqual(res_wipe["wipe_frames"], 1)
        self.assertEqual(res_wipe["worst_idx"], 3)

        # 3. Mouse-whip recovery: fast settle PASS vs lingering high diff FAIL
        whip_ok = [
            np.full((h, w), 30.0, dtype=np.float32),
            np.full((h, w), 110.0, dtype=np.float32),
            np.full((h, w), 60.0, dtype=np.float32),
            *[np.full((h, w), 61.0, dtype=np.float32) for _ in range(8)],
        ]
        self.assertEqual(
            vr.evaluate_video_segment_frames("mouse-whip-recovery", whip_ok, th)["status"], "PASS"
        )

        # 4. Sunrise exposure sweep: monotonic PASS vs oscillatory pumping FAIL
        mono = [np.full((h, w), v, dtype=np.float32) for v in [10, 10, 210, 185, 165, 148, 136, 128, 124, 122, 121]]
        self.assertEqual(
            vr.evaluate_video_segment_frames("sunrise-exposure-sweep", mono, th)["status"], "PASS"
        )
        osc = [np.full((h, w), v, dtype=np.float32) for v in [10, 10, 210, 160, 190, 140, 175, 130, 165, 125, 155]]
        self.assertEqual(
            vr.evaluate_video_segment_frames("sunrise-exposure-sweep", osc, th)["status"], "FAIL"
        )

    def test_skylight_wall_blotchiness_catches_gi_maze_clustering(self) -> None:
        h, w = 270, 480
        yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
        rng = np.random.default_rng(17)
        # Smooth indirect-lit stone room with fine stone grain and a clean diagonal sunbeam -> PASS.
        base = 35.0 + 0.05 * xx + 0.04 * yy + rng.normal(0.0, 2.0, (h, w)).astype(np.float32)
        beam = np.exp(-((xx - (290.0 - 0.7 * yy)) ** 2) / (2.0 * 14.0**2)) * 90.0
        on_clean = np.repeat((base + beam)[..., None], 3, axis=2)
        off_clean = np.repeat(base[..., None], 3, axis=2)
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp)
            shots = run_dir / "screenshots"
            _save_arr(shots / "23-regression-suite-skylight-oblique-godrays.png", on_clean)
            _save_arr(shots / "24-regression-suite-skylight-godrays-off.png", off_clean)
            res_ok = vr.evaluate_run(run_dir)
            sky_ok = {c["check_id"]: c for c in res_ok["checks"]}["skylight_godrays"]
            self.assertEqual(sky_ok["status"], "PASS")
            self.assertLess(sky_ok["metrics"]["wall_blotch_grad"], 2.0)

            # Inject bimodal maze/worm blotches on the walls -> FAIL even with oblique beam intact.
            maze = (np.sin(xx * 0.22) * np.cos(yy * 0.22) > 0.0).astype(np.float32) * 55.0 - 25.0
            on_maze = np.clip(on_clean + maze[..., None], 0.0, 255.0)
            off_maze = np.clip(off_clean + maze[..., None], 0.0, 255.0)
            _save_arr(shots / "23-regression-suite-skylight-oblique-godrays.png", on_maze)
            _save_arr(shots / "24-regression-suite-skylight-godrays-off.png", off_maze)
            res_bad = vr.evaluate_run(run_dir)
            sky_bad = {c["check_id"]: c for c in res_bad["checks"]}["skylight_godrays"]
            self.assertEqual(sky_bad["status"], "FAIL")
            self.assertGreater(sky_bad["metrics"]["wall_blotch_grad"], 7.5)


if __name__ == "__main__":
    unittest.main()
