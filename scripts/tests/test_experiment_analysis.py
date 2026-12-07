"""Regression tests for validation gates and the experiment estimator.

Synthetic timings test the estimator, never stand in for device performance.
Run: python -m unittest discover -s scripts/tests -v
"""
import copy
import csv
import importlib.util
import json
from pathlib import Path
import tempfile
import subprocess
import sys
import unittest


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("experiment_analysis", ROOT / "scripts/Analyze-Experiments.py")
analysis = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(analysis)


class ExperimentChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.manifest = json.loads((ROOT / "experiments/local-vs-remote.template.json").read_text(encoding="utf-8"))
        self.manifest.update(experiment_id="synthetic-fixture", recorded_at="2026-12-05T21:00:00+08:00",
                             operator_notes="Synthetic timings for estimator verification only")
        self.manifest["device"].update(serial="test", model="synthetic", abi="test", build_fingerprint="test")
        self.manifest["common"].update(apk_sha256="0" * 64, camera_source="synthetic",
            camera_resolution="640x480", input_id="fixture-v1", host_load="test", thermal_conditions="test")
        self.manifest["protocol"].update(warmup_s=1, measurement_s=3, minimum_displayed_frames=20)
        for index, run in enumerate(self.manifest["runs"]):
            run["session"] = f"test-session-{index}"
            self.write_rows(run, self.make_rows(run["mode"], run["session"]))

    def make_rows(self, mode, session):
        # 10 frames/s, steady 10ms LOCAL and 20ms REMOTE. Warmup first
        # frame is 900ms; it must not contaminate the measured distribution.
        result = []
        for i in range(51):
            callback = 1_000_000_000 + i * 100_000_000
            delay = 900_000_000 if i == 0 else (10_000_000 if mode == "LOCAL" else 20_000_000)
            row = dict(session=session, frame_id=i + 1, mode=mode, joint="true",
                       callback_ns=callback, detection_end_ns=callback + 1_000_000,
                       preprocessing_end_ns=callback + 2_000_000,
                       inference_start_ns=callback + 3_000_000,
                       inference_end_ns=callback + delay - 3_000_000,
                       server_duration_ns=1_000_000 if mode == "REMOTE" else 0,
                       request_id=i + 1 if mode == "REMOTE" else 0,
                       analysis_end_ns=callback + delay - 2_000_000,
                       ui_queued_ns=callback + delay - 1_000_000,
                       ui_published_ns=callback + delay, outcome="displayed", callback_to_ui_ms=delay / 1e6)
            result.append(row)
        return result

    def write_rows(self, run, rows):
        path = self.root / run["csv"]
        with path.open("w", newline="", encoding="utf-8") as stream:
            writer = csv.DictWriter(stream, fieldnames=analysis.HEADER)
            writer.writeheader()
            writer.writerows(rows)
        run["csv_sha256"] = analysis.digest(path)

    def evaluate(self):
        path = self.root / "manifest.json"
        path.write_text(json.dumps(self.manifest), encoding="utf-8")
        return analysis.analyze_manifest(path)

    def test_fixed_window_warmup_percentiles_and_pairs(self):
        report = self.evaluate()
        self.assertEqual(len(report["runs"]), 6)
        for run in report["runs"]:
            self.assertEqual(run["samples"], 30)
            self.assertEqual(run["warmup_samples"], 10)
            self.assertEqual(run["analyzed_fps"], 10)
            self.assertEqual(run["callback_to_ui"]["p95_ms"], 10 if run["mode"] == "LOCAL" else 20)
        self.assertEqual([r["mean_ms_remote_minus_local"] for r in report["paired_deltas"]], [10, 10, 10])
        analysis.write_report(report, self.root / "output")
        self.assertTrue((self.root / "output/rounds.csv").is_file())

    def test_nearest_rank_not_interpolation(self):
        self.assertEqual(analysis.distribution(list(range(1, 21)))["p95_ms"], 19)
        self.assertEqual(analysis.distribution([2, 4])["p50_ms"], 2)

    def test_tail_latency_retained_without_counting_completion(self):
        rows = self.make_rows("REMOTE", "tail")[10:40]
        rows[-1]["analysis_end_ns"] += 200_000_000
        rows[-1]["ui_queued_ns"] += 200_000_000
        rows[-1]["ui_published_ns"] += 200_000_000
        summary = analysis.summarize(rows, 2_000_000_000, 5_000_000_000)
        self.assertEqual(summary["displayed"], 30)
        self.assertEqual(summary["tail_completions"], 1)
        self.assertAlmostEqual(summary["published_fps"], 29 / 3)

    def test_errors_and_discards_visible_but_not_latency(self):
        rows = self.make_rows("LOCAL", "status")[10:40]
        rows[0].update(outcome="error", callback_to_ui_ms="")
        rows[1].update(outcome="discarded", callback_to_ui_ms="")
        result = analysis.summarize(rows, 2_000_000_000, 5_000_000_000)
        self.assertEqual((result["displayed"], result["errors"], result["discarded"]), (28, 1, 1))
        self.assertEqual(result["callback_to_ui"]["count"], 28)

    def test_csv_validation_rejects_corruption(self):
        base = self.make_rows("REMOTE", "bad")
        cases = {}
        rows = copy.deepcopy(base); rows[1]["frame_id"] = 1; cases["duplicate frame"] = rows
        rows = copy.deepcopy(base); rows[1]["mode"] = "LOCAL"; cases["mixed config"] = rows
        rows = copy.deepcopy(base); rows[1]["session"] = "other"; cases["mixed session"] = rows
        rows = copy.deepcopy(base); rows[1]["ui_published_ns"] = 1; cases["reversed time"] = rows
        rows = copy.deepcopy(base); rows[1]["callback_to_ui_ms"] = "nan"; cases["nonfinite latency"] = rows
        rows = copy.deepcopy(base); rows[1]["callback_to_ui_ms"] = 99; cases["wrong latency"] = rows
        rows = copy.deepcopy(base); rows[1]["server_duration_ns"] = 999_000_000; cases["server too long"] = rows
        rows = copy.deepcopy(base); rows[1]["request_id"] = 1; cases["duplicate request"] = rows
        rows = copy.deepcopy(base); rows[1]["ui_queued_ns"] = 0; cases["missing UI event"] = rows
        for label, rows in cases.items():
            with self.subTest(label=label):
                run = {"csv": "bad.csv"}
                self.write_rows(run, rows)
                with self.assertRaises(ValueError):
                    analysis.read_rows(self.root / "bad.csv")

    def test_manifest_rejects_uncontrolled_inputs(self):
        original = copy.deepcopy(self.manifest)
        cases = [
            ("missing metadata", lambda m: m["device"].update(model=None)),
            ("missing round", lambda m: m["runs"].pop()),
            ("wrong checksum", lambda m: m["runs"][0].update(csv_sha256="f" * 64)),
            ("wrong order", lambda m: m["runs"].reverse()),
            ("wrong mode", lambda m: m["runs"][0].update(mode="REMOTE")),
            ("wrong session", lambda m: m["runs"][0].update(session="wrong")),
            ("insufficient samples", lambda m: m["protocol"].update(minimum_displayed_frames=100)),
            ("insufficient duration", lambda m: m["protocol"].update(measurement_s=30)),
            ("zero warmup", lambda m: m["protocol"].update(warmup_s=0)),
            ("invalid workload", lambda m: m["common"].update(workload="unknown")),
        ]
        for label, mutate in cases:
            with self.subTest(label=label):
                self.manifest = copy.deepcopy(original)
                mutate(self.manifest)
                with self.assertRaises(ValueError):
                    self.evaluate()

    def test_reused_export_and_rolling_window_rejected(self):
        first, third = self.manifest["runs"][0], self.manifest["runs"][3]
        third.update(csv=first["csv"], csv_sha256=first["csv_sha256"], session=first["session"])
        with self.assertRaisesRegex(ValueError, "reused"):
            self.evaluate()
        # Restore independent export; dropping frame 1 invalidates warmup origin.
        third.update(csv="pair2-local.csv", session="independent-session")
        self.write_rows(third, self.make_rows("LOCAL", third["session"])[1:])
        with self.assertRaisesRegex(ValueError, "beginning missing"):
            self.evaluate()

    def test_real_exports_when_present(self):
        # Optional local evidence: these private/ignored CSVs are not fixtures
        # required on another checkout. Synthetic estimator tests always run.
        paths = [ROOT / "test-results/zhaomian-c900464a.csv", ROOT / "test-results/perfetto/zhaomian-e3e75bb3.csv"]
        expected = [(19, 610.014195), (405, None)]
        for path, (count, mean) in zip(paths, expected):
            if not path.exists():
                continue
            with self.subTest(path=path.name):
                rows = analysis.read_rows(path)
                self.assertEqual(len(rows), count)
                summary = analysis.summarize(rows, rows[0]["callback_ns"], max(r["analysis_end_ns"] for r in rows))
                if mean is not None:
                    self.assertAlmostEqual(summary["callback_to_ui"]["mean_ms"], mean, places=5)

    def test_cli_invalidates_old_success_report(self):
        source = self.root / "single.csv"
        self.write_rows({"csv": source.name}, self.make_rows("LOCAL", "diagnostic"))
        output = self.root / "report"
        command = [sys.executable, str(ROOT / "scripts/Analyze-Experiments.py"),
                   "--diagnostic", str(source), "--output", str(output)]
        good = subprocess.run(command, capture_output=True, text=True)
        self.assertEqual(good.returncode, 0, good.stderr)
        self.assertEqual(json.loads((output / "summary.json").read_text(encoding="utf-8"))["kind"], "diagnostic")
        source.write_text("invalid CSV", encoding="utf-8")
        bad = subprocess.run(command, capture_output=True, text=True)
        self.assertEqual(bad.returncode, 1)
        self.assertEqual(json.loads((output / "summary.json").read_text(encoding="utf-8"))["kind"], "validation-failed")


if __name__ == "__main__":
    unittest.main()
