import csv
import unittest
import test_experiment_analysis as fixtures


class ExperimentConfigChecks(unittest.TestCase):
    def test_thread_and_backpressure_pairs_keep_other_settings_fixed(self):
        for comparison, field, levels in (
            ("threads", "ort_intra_threads", (1, 2)),
            ("backpressure", "camera_backpressure", ("KEEP_ONLY_LATEST", "BLOCK_PRODUCER_2")),
        ):
            with self.subTest(comparison=comparison):
                f = fixtures.ExperimentChecks()
                f.setUp()
                self.addCleanup(f.doCleanups)
                f.manifest["comparison"] = comparison
                f.manifest["common"]["mode"] = "LOCAL"
                f.manifest["common"]["ort_intra_threads" if comparison == "threads" else "backpressure"] = None
                for index, run in enumerate(f.manifest["runs"]):
                    level = levels[index % 2 if run["pair"] % 2 else 1 - index % 2]
                    run.update(mode="LOCAL", **{field: level})
                    rows = f.make_rows("LOCAL", run["session"])
                    for row in rows:
                        row.update(ort_intra_threads=2, camera_backpressure="KEEP_ONLY_LATEST",
                                   scrfd_run_ns=500_000, minifas_run_ns=1_000_000, edgeface_run_ns=500_000)
                        row[field] = level
                    path = f.root / run["csv"]
                    with path.open("w", newline="", encoding="utf-8") as stream:
                        writer = csv.DictWriter(stream, fieldnames=fixtures.analysis.MODEL_HEADER)
                        writer.writeheader()
                        writer.writerows(rows)
                    run["csv_sha256"] = fixtures.analysis.digest(path)
                report = f.evaluate()
                self.assertEqual(report["levels"], levels)
                self.assertEqual(report["runs"][0]["model_timings"]["edgeface"]["count"], 30)
                self.assertEqual(report["paired_deltas"][0]["p95_ms_b_minus_a"], 0)
                self.assertIn("完成帧", fixtures.analysis.markdown(report))
                held = "backpressure" if comparison == "threads" else "ort_intra_threads"
                f.manifest["common"][held] = "BLOCK_PRODUCER_2" if comparison == "threads" else 1
                with self.assertRaisesRegex(ValueError, "Recorded settings differ"):
                    f.evaluate()

    def test_model_timings_reject_feature_without_liveness(self):
        f = fixtures.ExperimentChecks()
        f.setUp()
        self.addCleanup(f.doCleanups)
        run = f.manifest["runs"][0]
        rows = f.make_rows("LOCAL", run["session"])
        for row in rows:
            row.update(ort_intra_threads=2, camera_backpressure="KEEP_ONLY_LATEST",
                       scrfd_run_ns=500_000, minifas_run_ns=0, edgeface_run_ns=500_000)
        path = f.root / run["csv"]
        with path.open("w", newline="", encoding="utf-8") as stream:
            writer = csv.DictWriter(stream, fieldnames=fixtures.analysis.MODEL_HEADER)
            writer.writeheader()
            writer.writerows(rows)
        with self.assertRaisesRegex(ValueError, "invalid downstream model timing"):
            fixtures.analysis.read_rows(path)

    def test_recorded_settings_roundtrip_and_manifest_conflict(self):
        f = fixtures.ExperimentChecks()
        f.setUp()
        self.addCleanup(f.doCleanups)
        for run in f.manifest['runs']:
            rows = f.make_rows(run['mode'], run['session'])
            for row in rows:
                row.update(ort_intra_threads='2', camera_backpressure='KEEP_ONLY_LATEST')
            path = f.root / run['csv']
            with path.open('w', newline='', encoding='utf-8') as stream:
                writer = csv.DictWriter(stream, fieldnames=fixtures.analysis.CONFIG_HEADER)
                writer.writeheader(); writer.writerows(rows)
            run['csv_sha256'] = fixtures.analysis.digest(path)
        report = f.evaluate()
        self.assertEqual(report['runs'][0]['recorded_configuration']['ort_intra_threads'], 2)
        f.manifest['common']['ort_intra_threads'] = 1
        with self.assertRaises(ValueError): f.evaluate()

    def test_legacy_is_unknown_and_mixed_configurations_are_rejected(self):
        f = fixtures.ExperimentChecks()
        f.setUp()
        self.addCleanup(f.doCleanups)
        run = f.manifest['runs'][0]
        path = f.root / run['csv']
        self.assertIsNone(fixtures.analysis.read_rows(path)[0]['ort_intra_threads'])
        for bad in ('1','9',''):
            rows = f.make_rows(run['mode'], run['session'])
            for row in rows:
                row.update(ort_intra_threads='2', camera_backpressure='BLOCK_PRODUCER_2')
            rows[-1]['ort_intra_threads'] = bad
            with path.open('w', newline='', encoding='utf-8') as stream:
                writer=csv.DictWriter(stream,fieldnames=fixtures.analysis.CONFIG_HEADER)
                writer.writeheader(); writer.writerows(rows)
            with self.subTest(value=bad), self.assertRaises(ValueError): fixtures.analysis.read_rows(path)
