"""Capture app-only dumpsys CPU/memory diagnostics, without extra dependencies.

Native cpuinfo windows are retained verbatim and may overlap. They are not
instantaneous CPU measurements or synchronized with the app's frame windows.
"""
import argparse
import csv
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import re
import subprocess
import sys
import time

PACKAGE = "com.zhaomian.oslab"
ROLES = {"main": PACKAGE, "inference": PACKAGE + ":inference"}
COLUMNS = ("sample", "requested_mode", "workload", "role", "pid", "status",
           "pss_kib", "rss_kib", "swap_pss_kib", "cpu_percent", "cpu_status",
           "cpu_from_ms_ago", "cpu_to_ms_ago", "cpu_window_ms", "cpu_read_started_utc",
           "cpu_read_finished_utc", "memory_read_started_utc", "memory_read_finished_utc")


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def parse_pid(output):
    value = output.strip()
    if not value:
        return None
    if not re.fullmatch(r"[1-9][0-9]*", value):
        raise ValueError("Expected exactly one PID")
    return int(value)


def parse_memory(output, pid, process):
    header = re.findall(r"\*\* MEMINFO in pid (\d+) \[([^\]]+)\] \*\*", output)
    if header != [(str(pid), process)]:
        raise ValueError("Memory PID/name differs from selected process")
    def total(label, required=False):
        values = re.findall(r"\b" + re.escape(label) + r":\s*(\S+)", output)
        if len(values) > 1 or (required and not values):
            raise ValueError("Missing or duplicate " + label)
        if values and not (values[0].isascii() and values[0].isdigit()):
            raise ValueError("Invalid " + label)
        return int(values[0]) if values else None
    return {"pss_kib": total("TOTAL PSS", True), "rss_kib": total("TOTAL RSS"),
            "swap_pss_kib": total("TOTAL SWAP PSS")}


def parse_cpu(output, targets):
    headers = [line.strip() for line in output.splitlines() if line.strip().startswith("CPU usage from ")]
    if len(headers) != 1:
        raise ValueError("Missing or duplicate native CPU sampling window")
    match = re.match(r"CPU usage from (\d+)ms to (\d+)ms ago\b", headers[0])
    if not match or int(match[1]) <= int(match[2]):
        raise ValueError("Invalid or zero-length native CPU window")
    start, end = int(match[1]), int(match[2])
    result = {}
    selected_lines = [headers[0]]
    for line in output.splitlines():
        found = re.match(r"^\s*([+-]?)\s*(\d+(?:\.\d+)?)%\s+(\d+)/(.+?):\s+", line)
        if not found:
            continue
        marker, value, pid, process = found.groups()
        pid = int(pid)
        if targets.get(pid) != process:
            continue
        if pid in result:
            raise ValueError("Duplicate target PID in CPU report")
        percent = float(value)
        if not math.isfinite(percent):
            raise ValueError("Non-finite CPU value")
        result[pid] = {"cpu_percent": percent if not marker else None,
                       "cpu_status": {"+": "process_added", "-": "process_removed"}.get(marker, "reported")}
        selected_lines.append(line.strip())
    return {"from_ms": start, "to_ms": end, "duration_ms": start - end,
            "processes": result, "app_only_raw": "\n".join(selected_lines) + "\n"}


class Adb:
    def __init__(self, executable, serial):
        self.executable, self.serial = str(executable), serial

    def call(self, *arguments, missing_ok=False):
        completed = subprocess.run([self.executable, "-s", self.serial, *arguments],
            capture_output=True, encoding="utf-8", errors="replace", timeout=20,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if completed.returncode:
            if missing_ok and completed.returncode == 1 and not completed.stdout.strip() and not completed.stderr.strip():
                return ""
            raise RuntimeError(f"ADB {arguments[0]} failed: {completed.stderr.strip() or completed.stdout.strip()}")
        return completed.stdout


def capture(args):
    # Refuse overwriting previous evidence, including a previous failed attempt.
    args.output.mkdir(parents=True, exist_ok=False)
    started = utc_now()
    metadata = {"schema": "zhaomian-resource-capture-v1", "status": "starting",
        "started_utc": started, "serial": args.serial,
        "operator_declared": {"mode": args.mode, "workload": args.workload,
                              "session_label": args.session, "notes": args.notes},
        "requested_duration_s": args.seconds, "requested_interval_s": args.interval,
        "limits": ["Dumpsys polling perturbs the workload; use a separate diagnostic run.",
                   "Native CPU windows can overlap and are not frame-window-aligned; do not average as independent samples.",
                   "Missing CPU entries are unknown, not zero. CPU percent is native output, not normalized to total device capacity.",
                   "Main and service memory snapshots are sequential, not simultaneous. No automatic sum or mode ranking.",
                   "Mode/workload/session labels are operator-declared, not verified app runtime configuration."]}
    receipt = args.output / "capture.json"
    def save_receipt():
        receipt.write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    save_receipt()
    adb = Adb(args.adb, args.serial)
    try:
        if adb.call("get-state").strip() != "device":
            raise RuntimeError("Selected device is unavailable")
        metadata["device"] = {key: adb.call("shell", "getprop", prop).strip() for key, prop in (
            ("model", "ro.product.model"), ("sdk", "ro.build.version.sdk"),
            ("abi", "ro.product.cpu.abi"), ("fingerprint", "ro.build.fingerprint"))}
        rows, errors = 0, 0
        missing_main, missing_service = 0, 0
        begin = time.monotonic()
        tick = 0
        with (args.output / "resources.csv").open("w", encoding="utf-8-sig", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=COLUMNS)
            writer.writeheader()
            while time.monotonic() - begin < args.seconds:
                round_started = time.monotonic()
                tick += 1
                selected = {role: parse_pid(adb.call("shell", "pidof", process, missing_ok=True)) for role, process in ROLES.items()}
                missing_main += selected["main"] is None
                missing_service += selected["inference"] is None
                targets = {pid: ROLES[role] for role, pid in selected.items() if pid is not None}
                cpu_begin = utc_now()
                cpu_output = adb.call("shell", "dumpsys", "cpuinfo")
                cpu_end = utc_now()
                cpu_error = False
                try:
                    cpu = parse_cpu(cpu_output, targets)
                    (args.output / f"cpu-{tick:04}.txt").write_text(cpu["app_only_raw"], encoding="utf-8")
                except ValueError as error:
                    cpu_error = True
                    errors += 1
                    cpu = {"from_ms": None, "to_ms": None, "duration_ms": None, "processes": {}}
                    (args.output / f"cpu-{tick:04}-error.txt").write_text(str(error), encoding="utf-8")
                for role, pid in selected.items():
                    row = {"sample": tick, "requested_mode": args.mode, "workload": args.workload,
                        "role": role, "pid": pid, "status": "process_absent" if pid is None else "ok",
                        "cpu_status": "process_absent" if pid is None else ("report_unavailable" if cpu_error else "unreported"),
                        "cpu_from_ms_ago": cpu["from_ms"], "cpu_to_ms_ago": cpu["to_ms"],
                        "cpu_window_ms": cpu["duration_ms"], "cpu_read_started_utc": cpu_begin, "cpu_read_finished_utc": cpu_end}
                    if pid is not None:
                        row.update(cpu["processes"].get(pid, {}))
                        row["memory_read_started_utc"] = utc_now()
                        try:
                            raw = adb.call("shell", "dumpsys", "meminfo", str(pid))
                            row["memory_read_finished_utc"] = utc_now()
                            memory = parse_memory(raw, pid, ROLES[role])
                            row.update(memory)
                            (args.output / f"memory-{tick:04}-{role}-{pid}.txt").write_text(raw, encoding="utf-8")
                        except (RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
                            errors += 1
                            row["memory_read_finished_utc"] = utc_now()
                            row["status"] = "memory_unavailable"
                            (args.output / f"memory-{tick:04}-{role}-error.txt").write_text(str(error), encoding="utf-8")
                    writer.writerow(row)
                    rows += 1
                stream.flush()
                # The interval is a minimum between starts; never launch overlapping dumps.
                deadline = round_started + args.interval
                remaining = min(deadline - time.monotonic(), args.seconds - (time.monotonic() - begin))
                if remaining > 0:
                    time.sleep(remaining)
        metadata.update(status="recorded" if not errors and not missing_main else "incomplete",
            rows=rows, rounds=tick, errors=errors, missing_main_rounds=missing_main,
            missing_service_rounds=missing_service, elapsed_s=time.monotonic() - begin)
        # A LOCAL run can still retain the service process. Always report both.
        if args.mode == "REMOTE" and missing_service:
            metadata["status"] = "incomplete"
        return 0 if metadata["status"] == "recorded" else 1
    except KeyboardInterrupt:
        metadata.update(status="interrupted", error="Stopped by user")
        return 130
    except (RuntimeError, ValueError, OSError, subprocess.TimeoutExpired) as error:
        metadata.update(status="failed", error=str(error))
        return 1
    finally:
        metadata["finished_utc"] = utc_now()
        save_receipt()
        print(json.dumps({"status": metadata["status"], "output": str(args.output),
                          "error": metadata.get("error")}, ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--mode", choices=("LOCAL", "REMOTE"), required=True)
    parser.add_argument("--workload", choices=("no-face", "live-face"), required=True)
    parser.add_argument("--session", required=True, help="operator-declared app session label")
    parser.add_argument("--notes", required=True)
    parser.add_argument("--seconds", type=int, default=60, choices=range(5, 301), metavar="5..300")
    parser.add_argument("--interval", type=float, default=2)
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not math.isfinite(args.interval) or not 1 <= args.interval <= 30:
        parser.error("interval must be finite and between 1 and 30 seconds")
    if not args.session.strip() or not args.notes.strip():
        parser.error("session and notes must be nonempty")
    try:
        return capture(args)
    except OSError as error:
        print(f"Cannot create output directory: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
