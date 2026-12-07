"""Verify CameraX overlay presentation using a local Perfetto Trace Processor."""
import argparse
import csv
import io
import json
import math
from pathlib import Path
import statistics
import subprocess


def distribution(ns):
    if not ns:
        return None
    ordered = sorted(ns)
    return {
        "count": len(ordered),
        "mean_ms": statistics.mean(ordered) / 1e6,
        "p50_ms": ordered[math.ceil(.5 * len(ordered)) - 1] / 1e6,
        "p95_ms": ordered[math.ceil(.95 * len(ordered)) - 1] / 1e6,
    }


def summarize(rows):
    if not rows:
        raise ValueError("No confirmed overlay presentations found")
    if len({row["frame_key"] for row in rows}) != len(rows):
        raise ValueError("Duplicate analysis frame")
    errors = int(rows[0]["trace_errors"])
    if errors:
        raise ValueError(f"Perfetto reported {errors} trace error/data-loss counters")
    callbacks, captures = [], []
    unknown_clock, invalid_sensor_order = 0, 0
    for row in rows:
        callback, image, draw, present = (int(row[key]) for key in ("callback_ns", "image_ns", "draw_ns", "present_ns"))
        if not 0 < callback <= draw <= present:
            raise ValueError("Invalid frame order")
        callbacks.append(present - callback)
        if row["realtime"] != "1":
            unknown_clock += 1
        elif not 0 < image <= callback:
            invalid_sensor_order += 1
        else:
            captures.append(present - image)
    return {
        "callback_to_present": distribution(callbacks),
        "camera_timestamp_to_present": distribution(captures) if len(captures) == len(rows) else None,
        "ordered_realtime_camera_frames": len(captures),
        "unknown_camera_clock_frames": unknown_clock,
        "invalid_sensor_order_frames": invalid_sensor_order,
        "ftrace_setup_errors": int(rows[0]["ftrace_setup_errors"]),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("--trace-processor", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--require-sensor", action="store_true", help="require an ordered REALTIME camera timestamp for every matched frame")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    result = {"schema": "zhaomian-display-timeline-v1", "trace": args.trace.name}
    try:
        query = Path(__file__).with_name("Display-Timeline.sql")
        completed = subprocess.run(
            [str(args.trace_processor.resolve()), "-q", str(query.resolve()), str(args.trace.resolve())],
            check=True, capture_output=True, encoding="utf-8", timeout=90,
        )
        (args.output / "processor.log").write_text(completed.stderr, encoding="utf-8")
        (args.output / "presented-frames.csv").write_text(completed.stdout, encoding="utf-8")
        result.update(summarize(list(csv.DictReader(io.StringIO(completed.stdout)))))
        if args.require_sensor and result["camera_timestamp_to_present"] is None:
            raise ValueError("One or more presented frames lack a verified, chronologically ordered camera timestamp")
        result["status"] = "verified"
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        result.update(status="failed", error=str(error))
        if isinstance(error, subprocess.CalledProcessError):
            (args.output / "processor.log").write_text(error.stderr or "", encoding="utf-8")
    (args.output / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["status"] == "verified" else 1


if __name__ == "__main__":
    raise SystemExit(main())
