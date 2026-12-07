import importlib.util
from pathlib import Path
import unittest


path = Path(__file__).resolve().parents[1] / "Inspect-DisplayTimeline.py"
spec = importlib.util.spec_from_file_location("display_timeline", path)
display = importlib.util.module_from_spec(spec)
spec.loader.exec_module(display)


class DisplayTimelineTests(unittest.TestCase):
    def setUp(self):
        self.frame = {
            "frame_key": "123abcd0.f1",
            "callback_ns": "2000000",
            "image_ns": "1000000",
            "realtime": "1",
            "draw_ns": "3000000",
            "present_ns": "5000000",
            "trace_errors": "0",
            "ftrace_setup_errors": "2",
        }

    def test_separates_callback_from_camera_latency(self):
        result = display.summarize([self.frame])
        self.assertEqual(result["callback_to_present"]["p95_ms"], 3)
        self.assertEqual(result["camera_timestamp_to_present"]["p95_ms"], 4)
        self.assertEqual(result["ftrace_setup_errors"], 2)

    def test_withholds_sensor_latency_on_mixed_clock_or_invalid_order(self):
        mixed = [self.frame, dict(self.frame, frame_key="123abcd0.f2", realtime="0"),
                 dict(self.frame, frame_key="123abcd0.f3", image_ns="2100000")]
        result = display.summarize(mixed)
        self.assertEqual(result["callback_to_present"]["count"], 3)
        self.assertIsNone(result["camera_timestamp_to_present"])
        self.assertEqual((result["ordered_realtime_camera_frames"], result["unknown_camera_clock_frames"],
                          result["invalid_sensor_order_frames"]), (1, 1, 1))

    def test_rejects_impossible_order_empty_duplicate_or_trace_loss(self):
        for frames in ([], [self.frame, self.frame], [dict(self.frame, draw_ns="5100000")],
                       [dict(self.frame, trace_errors="1")]):
            with self.subTest(frames=frames), self.assertRaises(ValueError):
                display.summarize(frames)
