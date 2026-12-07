import importlib.util
from pathlib import Path
import unittest


path = Path(__file__).resolve().parents[1] / "Capture-UiFrames.py"
spec = importlib.util.spec_from_file_location("ui_frames", path)
ui = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ui)


def raw(uptime, rendered, janky):
    return (
        f"Uptime: {uptime} Realtime: {uptime}\n"
        "** Graphics info for pid 42 [com.zhaomian.oslab] **\n"
        "Stats since: 15000000ns\n"
        f"Total frames rendered: {rendered}\n"
        f"Janky frames: {janky} (5.00%)\n"
        "Janky frames (legacy): 0 (0.00%)\n"
    )


class UiFramesTests(unittest.TestCase):
    def test_uses_deltas_and_device_uptime(self):
        before = ui.read_snapshot(raw(1000, 100, 5))
        after = ui.read_snapshot(raw(6000, 350, 15))
        self.assertEqual(ui.summarize(before, after), {
            "elapsed_s": 5.0,
            "rendered_frames": 250,
            "janky_frames": 10,
            "janky_percent": 4.0,
            "rendered_fps": 50.0,
        })

    def test_rejects_foreign_duplicate_and_invalid_reports(self):
        valid = raw(1000, 100, 5)
        for value in (
            valid.replace("com.zhaomian.oslab", "other.app"),
            valid + valid,
            raw(1000, 5, 10),
        ):
            with self.subTest(value=value), self.assertRaises(ValueError):
                ui.read_snapshot(value)

    def test_uses_process_counters_when_window_counters_follow(self):
        window = "Window: com.zhaomian.oslab/.MainActivity\n"
        window += "Stats since: 9000000ns\nTotal frames rendered: 5\nJanky frames: 2 (40.00%)\n"
        self.assertEqual(ui.read_snapshot(raw(1000, 100, 5) + window)["rendered"], 100)

    def test_rejects_resets_restarts_and_idle_windows(self):
        before = ui.read_snapshot(raw(1000, 100, 5))
        after = ui.read_snapshot(raw(6000, 350, 15))
        for changes in (
            {"stats_since_ns": 9999}, {"pid": 99}, {"uptime_ms": 900},
            {"rendered": 100}, {"janky": 3}, {"janky": 260},
        ):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                ui.summarize(before, dict(after, **changes))

    def test_foreground_requires_the_recognition_activity(self):
        active = "  topResumedActivity=ActivityRecord{abc u0 com.zhaomian.oslab/.MainActivity t4}\n"
        inactive = "mResumedActivity: ActivityRecord{abc u0 other.app/.MainActivity t4}\n"
        self.assertTrue(ui.foreground(active))
        self.assertFalse(ui.foreground(inactive))
        self.assertFalse(ui.foreground(active + inactive))


if __name__ == "__main__":
    unittest.main()
