"""Synthetic text and mocked ADB tests; no device-performance evidence."""
import argparse
import contextlib
import csv
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("resources", Path(__file__).resolve().parents[1] / "Capture-Resources.py")
resources = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(resources)

CPU = """Load: 1.0 / 1.1 / 1.2
CPU usage from 5100ms to 100ms ago (2026-12-06 12:00 to 12:00):
  120.5% 101/com.zhaomian.oslab: 100% user + 20.5% kernel
  2.5% 102/com.zhaomian.oslab:inference: 2% user + 0.5% kernel
  90% 999/com.unrelated.fixture: 90% user + 0% kernel
"""


def memory(pid=101, name=resources.PACKAGE):
    return f"""Applications Memory Usage (in Kilobytes):
** MEMINFO in pid {pid} [{name}] **
 App Summary
 TOTAL PSS: 12000 TOTAL RSS: 24000 TOTAL SWAP PSS: 300
"""


class FakeClock:
    def __init__(self):
        self.now = 0

    def monotonic(self):
        return self.now

    def sleep(self, duration):
        self.now += duration


class FakeAdb:
    missing = None
    cpu = CPU
    wrong_memory = False
    disconnected = False

    def __init__(self, *unused):
        pass

    def call(self, *args, **unused):
        if self.disconnected:
            raise RuntimeError("synthetic disconnected device")
        if args == ("get-state",):
            return "device\n"
        if args[:2] == ("shell", "getprop"):
            return "synthetic-fixture\n"
        if args[:2] == ("shell", "pidof"):
            if args[2] == self.missing:
                return ""
            return "101\n" if args[2] == resources.PACKAGE else "102\n"
        if args == ("shell", "dumpsys", "cpuinfo"):
            return self.cpu
        if args[:3] == ("shell", "dumpsys", "meminfo"):
            pid = int(args[3])
            return memory(pid, "unexpected.fixture" if self.wrong_memory else
                          (resources.PACKAGE if pid == 101 else resources.ROLES["inference"]))
        raise AssertionError(args)


class ResourceCaptureTests(unittest.TestCase):
    def test_pid_requires_one_exact_number(self):
        self.assertIsNone(resources.parse_pid("\n"))
        self.assertEqual(resources.parse_pid("123\n"), 123)
        for invalid in ("1 2", "-1", "0", "error", "123;echo fixture"):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                resources.parse_pid(invalid)

    def test_memory_identity_and_units(self):
        self.assertEqual(resources.parse_memory(memory(), 101, resources.PACKAGE),
                         {"pss_kib": 12000, "rss_kib": 24000, "swap_pss_kib": 300})
        for pid, process in ((999, resources.PACKAGE), (101, "another.fixture")):
            with self.assertRaises(ValueError):
                resources.parse_memory(memory(), pid, process)

    def test_memory_missing_optional_is_unknown_and_corruption_rejected(self):
        without_optional = memory().replace(" TOTAL RSS: 24000 TOTAL SWAP PSS: 300", "")
        self.assertIsNone(resources.parse_memory(without_optional, 101, resources.PACKAGE)["rss_kib"])
        for raw in (memory().replace("TOTAL PSS: 12000", "TOTAL PSS: -1"),
                    memory().replace("TOTAL PSS: 12000", "TOTAL PSS: 1.5"),
                    memory().replace("TOTAL PSS: 12000", "TOTAL PSS: 12,000"),
                    memory() + "TOTAL PSS: 99\n", memory().replace("TOTAL PSS:", "MISSING PSS:")):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                resources.parse_memory(raw, 101, resources.PACKAGE)

    def test_cpu_service_name_native_window_and_app_only_evidence(self):
        parsed = resources.parse_cpu(CPU, {101: resources.PACKAGE, 102: resources.ROLES["inference"]})
        self.assertEqual(parsed["duration_ms"], 5000)
        self.assertEqual(parsed["processes"][101]["cpu_percent"], 120.5)
        self.assertEqual(parsed["processes"][102]["cpu_percent"], 2.5)
        self.assertNotIn("unrelated", parsed["app_only_raw"])
        self.assertEqual(resources.parse_cpu(CPU, {999: "wrong.fixture"})["processes"], {})

    def test_cpu_added_removed_missing_and_invalid_windows(self):
        for marker, status in (("+", "process_added"), ("-", "process_removed")):
            parsed = resources.parse_cpu(CPU.replace("120.5%", marker + "120.5%"), {101: resources.PACKAGE})
            self.assertEqual(parsed["processes"][101]["cpu_status"], status)
            self.assertIsNone(parsed["processes"][101]["cpu_percent"])
        self.assertEqual(resources.parse_cpu(CPU, {888: resources.PACKAGE})["processes"], {})
        for raw in ("", CPU.replace("5100ms", "100ms"), CPU + "CPU usage from 2ms to 1ms ago:\n",
                    CPU + " 1% 101/com.zhaomian.oslab: 1% user\n"):
            with self.assertRaises(ValueError):
                resources.parse_cpu(raw, {101: resources.PACKAGE})

    def run_capture(self, folder, fake=FakeAdb, mode="REMOTE"):
        args = argparse.Namespace(output=folder, serial="fixture", mode=mode, workload="no-face",
            session="synthetic-only", notes="synthetic test, not a device run", seconds=5,
            interval=2, adb=Path("unused"))
        clock = FakeClock()
        with patch.object(resources, "Adb", fake), patch.object(resources.time, "monotonic", clock.monotonic), \
             patch.object(resources.time, "sleep", clock.sleep), contextlib.redirect_stdout(io.StringIO()):
            status = resources.capture(args)
        receipt = json.loads((folder / "capture.json").read_text(encoding="utf-8"))
        rows = []
        if (folder / "resources.csv").exists():
            with (folder / "resources.csv").open(encoding="utf-8-sig", newline="") as stream:
                rows = list(csv.DictReader(stream))
        return status, receipt, rows

    def test_capture_records_raw_and_two_roles_without_aggregating(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary) / "run"
            status, receipt, rows = self.run_capture(folder)
            self.assertEqual((status, receipt["status"], receipt["rounds"]), (0, "recorded", 3))
            self.assertEqual(len(rows), 6)
            self.assertEqual({r["role"] for r in rows}, {"main", "inference"})
            self.assertEqual(rows[0]["pss_kib"], "12000")
            self.assertEqual(rows[0]["cpu_window_ms"], "5000")
            self.assertTrue(list(folder.glob("memory-*.txt")))
            self.assertTrue(all("unrelated" not in p.read_text() for p in folder.glob("cpu-*.txt")))
            with self.assertRaises(FileExistsError):
                self.run_capture(folder)

    def test_capture_absent_remote_is_incomplete_and_keeps_blanks(self):
        class MissingRemote(FakeAdb):
            missing = resources.ROLES["inference"]
        with tempfile.TemporaryDirectory() as temporary:
            status, receipt, rows = self.run_capture(Path(temporary) / "run", MissingRemote)
            self.assertEqual((status, receipt["status"]), (1, "incomplete"))
            missing = [row for row in rows if row["role"] == "inference"]
            self.assertTrue(all(row["pss_kib"] == row["cpu_percent"] == "" for row in missing))
        class MissingMain(FakeAdb):
            missing = resources.PACKAGE
        with tempfile.TemporaryDirectory() as temporary:
            status, receipt, rows = self.run_capture(Path(temporary) / "main", MissingMain, mode="LOCAL")
            self.assertEqual((status, receipt["status"]), (1, "incomplete"))
            status, receipt, rows = self.run_capture(Path(temporary) / "local", MissingRemote, mode="LOCAL")
            self.assertEqual((status, receipt["status"]), (0, "recorded"))

    def test_bad_reports_are_not_success_and_device_failure_has_receipt(self):
        class WrongMemory(FakeAdb):
            wrong_memory = True
        class WrongCpu(FakeAdb):
            cpu = "synthetic unsupported cpu report"
        class Disconnected(FakeAdb):
            disconnected = True
        with tempfile.TemporaryDirectory() as temporary:
            for index, fake in enumerate((WrongMemory, WrongCpu, Disconnected)):
                status, receipt, rows = self.run_capture(Path(temporary) / str(index), fake)
                self.assertEqual(status, 1)
                self.assertIn(receipt["status"], ("incomplete", "failed"))
                if fake is WrongCpu:
                    self.assertTrue(all(row["cpu_status"] == "report_unavailable" for row in rows))
                if fake is WrongMemory:
                    self.assertTrue(all(row["pss_kib"] == "" for row in rows))


if __name__ == "__main__":
    unittest.main()
