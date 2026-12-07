"""Collect and validate process, thread, or backpressure diagnostic pairs."""
import argparse
import copy
from datetime import datetime, timezone
import importlib.util
import json
from pathlib import Path
import re
import subprocess


ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("analysis", Path(__file__).with_name("Analyze-Experiments.py"))
analysis = importlib.util.module_from_spec(spec)
spec.loader.exec_module(analysis)
resource_spec = importlib.util.spec_from_file_location("resources", Path(__file__).with_name("Capture-Resources.py"))
resources = importlib.util.module_from_spec(resource_spec)
resource_spec.loader.exec_module(resources)


def collect(args, output):
    adb = [str(args.adb), "-s", args.serial]

    def call(*argv):
        return subprocess.run(adb + list(argv), check=True, capture_output=True, timeout=30).stdout

    def text(*argv):
        return call(*argv).decode("utf-8").strip()

    if text("emu", "avd", "name").splitlines()[0].strip() != args.avd:
        raise ValueError("AVD does not match the requested emulator")
    if text("shell", "getprop", "ro.kernel.qemu") != "1":
        raise ValueError("The camera diagnostics require an emulator")
    installed = text("shell", "pm", "path", "com.zhaomian.oslab")
    match = re.fullmatch(r"package:(/data/app/[A-Za-z0-9_./=+~-]+/base\.apk)", installed)
    if not match:
        raise ValueError("Expected a single installed debug APK")
    apk_hash = text("shell", "sha256sum", match[1]).split()[0]
    if apk_hash != analysis.digest(args.apk):
        raise ValueError("Installed APK hash differs from the selected local APK")

    call("shell", "am", "force-stop", "com.zhaomian.oslab")
    suite = "camera-process-pairs" if args.process else "camera-pairs"
    raw = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", suite,
                                "com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation"],
                         capture_output=True, encoding="utf-8", errors="replace", timeout=360)
    receipt = raw.stdout + "\n" + raw.stderr
    (output / "instrumentation.txt").write_text(receipt, encoding="utf-8")
    report = json.loads(receipt)
    directory = report["directory"]
    if not re.fullmatch(r"camera-pairs-[0-9a-f-]{36}", directory):
        raise ValueError("Unexpected device cache directory")
    comparisons = {"process": []} if args.process else {"threads": [], "backpressure": []}
    for entry in report["runs"]:
        group, filename = entry["comparison"], entry["csv"]
        if group not in comparisons or not re.fullmatch(rf"{group}-pair[123]-[12]\.csv", filename):
            raise ValueError("Unexpected camera export name")
        target = output / filename
        if target.exists():
            raise ValueError("Duplicate camera export")
        target.write_bytes(call("exec-out", "run-as", "com.zhaomian.oslab", "cat", f"cache/{directory}/{filename}"))
        if len(analysis.read_rows(target)) != entry["rows"]:
            raise ValueError("Captured row count differs from the device report")
        comparisons[group].append(dict(entry, csv_sha256=analysis.digest(target)))
    if raw.returncode != 0 or report["suite"] != "camera-pairs-v1" or report["failed"] != 0:
        raise ValueError(report.get("error", "Camera pairs did not complete"))
    if any(len(entries) != 6 for entries in comparisons.values()):
        raise ValueError("Expected six independent captures per comparison")
    camera = {(r["resolution"], r["rotation"]) for r in report["runs"]}
    if len(camera) != 1:
        raise ValueError("Camera resolution or rotation varies between rounds")
    resolution, rotation = camera.pop()
    template = json.loads((ROOT / "experiments/local-vs-remote.template.json").read_text(encoding="utf-8"))
    template["device"].update(
        serial=args.serial, model=text("shell", "getprop", "ro.product.model"),
        sdk=int(text("shell", "getprop", "ro.build.version.sdk")),
        abi=text("shell", "getprop", "ro.product.cpu.abi"),
        build_fingerprint=text("shell", "getprop", "ro.build.fingerprint"),
    )
    template.update(recorded_at=datetime.now(timezone.utc).isoformat(), operator_notes=args.notes)
    template["common"].update(
        apk_sha256=apk_hash, camera_source="operator-declared synthetic front camera", camera_resolution=resolution,
        camera_rotation=rotation, input_id=args.avd + "-synthetic-no-face", mode="LOCAL",
        host_load="not measured", thermal_conditions="not measured",
    )
    template["protocol"].update(warmup_s=5, measurement_s=10, minimum_displayed_frames=20)
    for comparison, runs in comparisons.items():
        manifest = copy.deepcopy(template)
        manifest.update(comparison=comparison, runs=runs, experiment_id=f"{output.name}-{comparison}")
        if comparison != "process":
            varied = "ort_intra_threads" if comparison == "threads" else "backpressure"
            manifest["common"][varied] = None
        else:
            manifest["common"].pop("mode")
        path = output / f"{comparison}.json"
        path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        summary = analysis.analyze_manifest(path)
        analysis.write_report(summary, output / comparison)
    if args.process:
        write_process_metrics(comparisons["process"], output, call, directory)
    return {"status": "verified", "runs": len(report["runs"]), "resolution": resolution, "rotation": rotation}


def write_process_metrics(runs, output, call, directory):
    result = []
    for run in runs:
        tag = Path(run["csv"]).stem
        roles = ("main", "inference") if run["mode"] == "REMOTE" else ("main",)
        if tuple(item["role"] for item in run["memory"]) != roles:
            raise ValueError("Unexpected process roles in memory capture")
        memory = {}
        previous_end = 0
        for item in run["memory"]:
            role = item["role"]
            name = f"{tag}-{role}-meminfo.txt"
            if item["file"] != name or not previous_end <= item["start_ns"] < item["end_ns"]:
                raise ValueError("Invalid memory capture identity or time")
            raw = call("exec-out", "run-as", "com.zhaomian.oslab", "cat", f"cache/{directory}/{name}")
            (output / name).write_bytes(raw)
            memory[role] = dict(resources.parse_memory(raw.decode("utf-8"), item["pid"], resources.ROLES[role]),
                                pid=item["pid"], start_ns=item["start_ns"], end_ns=item["end_ns"])
            previous_end = item["end_ns"]
        entry = {"pair": run["pair"], "mode": run["mode"], "session": run["session"], "memory": memory,
                 "active_process_pss_kib": sum(item["pss_kib"] for item in memory.values())}
        if run["mode"] == "REMOTE":
            recovery = run["recovery"]
            start = recovery["terminated_ns"]
            if not (recovery["old_pid"] == memory["inference"]["pid"]
                    and recovery["new_pid"] > 0
                    and recovery["new_pid"] not in (recovery["old_pid"], memory["main"]["pid"])
                    and previous_end <= start <= recovery["first_observed_death_ns"]
                        <= recovery["reconnect_requested_ns"] <= recovery["first_submission_ns"]
                    and recovery["frame_id"] > 0 and recovery["request_id"] > 0):
                raise ValueError("Invalid inference service recovery record")
            entry["recovery"] = dict(recovery, death_observed_ms=(recovery["first_observed_death_ns"] - start) / 1e6,
                                     first_submission_ms=(recovery["first_submission_ns"] - start) / 1e6)
        result.append(entry)
    (output / "process-metrics.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--process", action="store_true", help="capture local/remote pairs, memory and recovery")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--notes", required=True, help="confirm a synthetic front camera without a face")
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    try:
        result = collect(args, args.output)
    except (IndexError, KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        result = {"status": "failed", "error": str(error)}
    (args.output / "capture.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["status"] == "verified" else 1


if __name__ == "__main__":
    raise SystemExit(main())
