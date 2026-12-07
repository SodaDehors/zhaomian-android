"""Measure Android app-window rendering and jank over a foreground interval."""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import time


spec = importlib.util.spec_from_file_location("resources", Path(__file__).with_name("Capture-Resources.py"))
resources = importlib.util.module_from_spec(spec)
spec.loader.exec_module(resources)


def read_snapshot(raw):
    def value(pattern, label, source):
        matches = re.findall(pattern, source, flags=re.MULTILINE)
        if len(matches) != 1:
            raise ValueError(f"Missing or duplicate {label} in gfxinfo")
        return int(matches[0])

    headers = re.findall(r"^\*\* Graphics info for pid ([1-9][0-9]*) \[([^\]]+)\] \*\*[ \t]*$", raw, re.MULTILINE)
    if len(headers) != 1 or headers[0][1] != resources.PACKAGE:
        raise ValueError("Expected one graphics report for the main app process")
    # gfxinfo repeats the same counters under each window after its process summary.
    process = re.split(r"^[ \t]*Window:", raw, maxsplit=1, flags=re.MULTILINE)[0]
    snapshot = {
        "pid": int(headers[0][0]),
        "uptime_ms": value(r"^Uptime: ([0-9]+) Realtime: [0-9]+[ \t]*$", "device uptime", process),
        "stats_since_ns": value(r"^Stats since: ([0-9]+)ns[ \t]*$", "counter epoch", process),
        "rendered": value(r"^Total frames rendered: ([0-9]+)[ \t]*$", "rendered count", process),
        "janky": value(r"^Janky frames: ([0-9]+) \([0-9]+(?:\.[0-9]+)?%\)[ \t]*$", "janky count", process),
    }
    if snapshot["stats_since_ns"] == 0 or snapshot["janky"] > snapshot["rendered"]:
        raise ValueError("Invalid graphics counters")
    return snapshot


def summarize(before, after):
    if any(before[key] != after[key] for key in ("pid", "stats_since_ns")):
        raise ValueError("App process or counter epoch changed")
    interval_ms = after["uptime_ms"] - before["uptime_ms"]
    rendered = after["rendered"] - before["rendered"]
    janky = after["janky"] - before["janky"]
    if interval_ms <= 0 or rendered <= 0 or not 0 <= janky <= rendered:
        raise ValueError("No measurable rendering, or invalid counter delta")
    return {
        "elapsed_s": interval_ms / 1000,
        "rendered_frames": rendered,
        "janky_frames": janky,
        "janky_percent": 100 * janky / rendered,
        "rendered_fps": 1000 * rendered / interval_ms,
    }


def foreground(raw):
    components = re.findall(
        r"^[ \t]*(?:topResumedActivity|mResumedActivity|ResumedActivity|Resumed)\s*[:=]\s*"
        r"ActivityRecord\{[^\n]*?\bu[0-9]+\s+([^ /\n]+)/([^ }\n]+)",
        raw, re.MULTILINE,
    )
    activity = resources.PACKAGE + ".MainActivity"
    return bool(components) and all(pkg == resources.PACKAGE and name in (".MainActivity", activity)
                                    for pkg, name in components)


def capture(args):
    args.output.mkdir(parents=True, exist_ok=False)
    adb = resources.Adb(args.adb, args.serial)
    report = {
        "schema": "zhaomian-ui-frames-v1",
        "serial": args.serial,
        "started_utc": resources.utc_now(),
        "requested_seconds": args.seconds,
        "operator_notes": args.notes,
        "limits": [
            "Native app process counters aggregate its hardware-rendered windows.",
            "Foreground activity is verified at both snapshots. Keep the recognition page open during capture.",
            "Rendered FPS measures app frames completed by HWUI. It is distinct from analysis, state submission, "
            "camera preview, and SurfaceFlinger presentation rates.",
            "The device uptime interval is independent of the app's fixed CSV window.",
        ],
    }

    def snapshot(label):
        if not foreground(adb.call("shell", "dumpsys", "activity", "activities")):
            raise ValueError("Keep the Zhaomian recognition activity in the foreground")
        raw = adb.call("shell", "dumpsys", "gfxinfo", resources.PACKAGE, "framestats")
        (args.output / f"{label}-gfxinfo.txt").write_text(raw, encoding="utf-8")
        report[label] = read_snapshot(raw)

    try:
        if adb.call("get-state").strip() != "device":
            raise ValueError("Device unavailable")
        report["build_fingerprint"] = adb.call("shell", "getprop", "ro.build.fingerprint").strip()
        snapshot("before")
        time.sleep(args.seconds)
        snapshot("after")
        report["metrics"] = summarize(report["before"], report["after"])
        report["status"] = "recorded"
    except KeyboardInterrupt:
        report["status"] = "interrupted"
    except (ValueError, RuntimeError, OSError, subprocess.TimeoutExpired) as error:
        report.update(status="failed", error=str(error))
    finally:
        report["finished_utc"] = resources.utc_now()
        (args.output / "capture.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report))
    return 0 if report["status"] == "recorded" else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--seconds", type=int, choices=range(5, 121), default=30, metavar="5..120")
    parser.add_argument("--notes", required=True)
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args()
    if not options.notes.strip():
        parser.error("provide nonempty run notes")
    raise SystemExit(capture(options))
