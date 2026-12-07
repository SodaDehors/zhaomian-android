"""Validate Zhaomian exports and summarize fixed-window, paired experiments.

Standard library only. Metadata in a manifest is operator-declared; it is never
inferred from timing rows. Diagnostic mode cannot produce a comparison verdict.
"""
import argparse
import csv
import hashlib
import io
import json
import math
from pathlib import Path
import statistics
import sys


NS_FIELDS = (
    "callback_ns", "detection_end_ns", "preprocessing_end_ns",
    "inference_start_ns", "inference_end_ns", "server_duration_ns",
    "analysis_end_ns", "ui_queued_ns", "ui_published_ns",
)
HEADER = (
    "session", "frame_id", "mode", "joint", "callback_ns", "detection_end_ns",
    "preprocessing_end_ns", "inference_start_ns", "inference_end_ns",
    "server_duration_ns", "request_id", "analysis_end_ns", "ui_queued_ns",
    "ui_published_ns", "outcome", "callback_to_ui_ms",
)
CONFIG_HEADER = HEADER + ("ort_intra_threads", "camera_backpressure")
MODEL_FIELDS = ("scrfd_run_ns", "minifas_run_ns", "edgeface_run_ns")
MODEL_HEADER = CONFIG_HEADER + MODEL_FIELDS
BACKPRESSURE = ("KEEP_ONLY_LATEST", "BLOCK_PRODUCER_2")
COMPARISONS = {
    "process": ("mode", ("LOCAL", "REMOTE")),
    "threads": ("ort_intra_threads", (1, 2)),
    "backpressure": ("camera_backpressure", BACKPRESSURE),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def positive(value, label):
    require(type(value) in (int, float) and math.isfinite(value) and value > 0,
            f"{label}: expected a positive finite number")
    return value


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_rows(path):
    raw = path.read_bytes()
    require(len(raw) <= 8 * 1024 * 1024, f"{path}: CSV exceeds 8 MiB")
    reader = csv.DictReader(io.StringIO(raw.decode("utf-8-sig"), newline=""))
    fields = tuple(reader.fieldnames or ())
    require(fields in (HEADER, CONFIG_HEADER, MODEL_HEADER), f"{path}: unexpected CSV schema")
    configured = fields != HEADER
    measured = fields == MODEL_HEADER
    rows = []
    for line, source in enumerate(reader, 2):
        label = f"{path.name}:{line}"
        require(None not in source and all(v is not None for v in source.values()), f"{label}: malformed row")
        row = dict(source)
        if configured:
            require(row['ort_intra_threads'] in ('1', '2') and row['camera_backpressure'] in
                BACKPRESSURE, f"{label}: invalid experiment settings")
            row['ort_intra_threads'] = int(row['ort_intra_threads'])
        else:
            row['ort_intra_threads'] = None
            row['camera_backpressure'] = None
        for key in (*NS_FIELDS, "frame_id", "request_id", *(MODEL_FIELDS if measured else ())):
            require(row[key].isascii() and row[key].isdigit(), f"{label}: invalid {key}")
            row[key] = int(row[key])
        require(row["session"] and row["frame_id"] > 0 and row["callback_ns"] > 0, f"{label}: missing identity/time")
        require(row["mode"] in ("LOCAL", "REMOTE") and row["joint"] in ("true", "false"), f"{label}: invalid configuration")
        require(row["outcome"] in ("displayed", "discarded", "error"), f"{label}: invalid outcome")
        timeline = [row[k] for k in ("callback_ns", "detection_end_ns", "preprocessing_end_ns",
                    "inference_start_ns", "inference_end_ns", "analysis_end_ns", "ui_queued_ns", "ui_published_ns") if row[k]]
        require(timeline == sorted(timeline), f"{label}: timestamps out of order")
        require(row["analysis_end_ns"] >= row["callback_ns"], f"{label}: missing analysis end")
        begin, end = row["inference_start_ns"], row["inference_end_ns"]
        require(bool(begin) == bool(end), f"{label}: incomplete inference interval")
        require(row["server_duration_ns"] <= end - begin, f"{label}: server duration exceeds call")
        if measured:
            scrfd, live, feature = (row[key] for key in MODEL_FIELDS)
            require(not row["detection_end_ns"] or 0 < scrfd <= row["detection_end_ns"] - row["callback_ns"],
                    f"{label}: invalid SCRFD timing")
            require((not feature or live > 0) and (not live or row["joint"] == "true") and live + feature <= end - begin,
                    f"{label}: invalid downstream model timing")
        if row["mode"] == "LOCAL":
            require(row["server_duration_ns"] == row["request_id"] == 0, f"{label}: local row contains IPC data")
        if row["mode"] == "REMOTE" and row["joint"] == "true" and end:
            require(row["request_id"] > 0, f"{label}: missing IPC request")
        if row["outcome"] == "displayed":
            require(row["detection_end_ns"] > 0 and row["ui_queued_ns"] > 0 and row["ui_published_ns"] > 0,
                    f"{label}: displayed row lacks detection/UI timing")
            latency = (row["ui_published_ns"] - row["callback_ns"]) / 1e6
            try:
                exported = float(row["callback_to_ui_ms"])
            except ValueError:
                raise ValueError(f"{label}: invalid exported latency") from None
            require(math.isfinite(exported) and math.isclose(exported, latency, rel_tol=1e-9, abs_tol=1e-6),
                    f"{label}: exported latency differs from timestamps")
        else:
            require(row["callback_to_ui_ms"] == "", f"{label}: failed/discarded row contains latency")
        rows.append(row)
    require(rows, f"{path}: no samples")
    require(len({(r['session'], r['frame_id']) for r in rows}) == len(rows), f"{path}: duplicate frame")
    require(len({(r['session'], r['mode'], r['joint'], r['ort_intra_threads'], r['camera_backpressure']) for r in rows}) == 1, f"{path}: mixed session/configuration")
    require([r["frame_id"] for r in rows] == sorted(r["frame_id"] for r in rows), f"{path}: unordered frame IDs")
    callbacks = [r["callback_ns"] for r in rows]
    require(all(a < b for a, b in zip(callbacks, callbacks[1:])), f"{path}: non-increasing callbacks")
    requests = [r["request_id"] for r in rows if r["request_id"]]
    require(len(requests) == len(set(requests)), f"{path}: duplicate IPC request")
    return rows


def distribution(values):
    if not values:
        return {"count": 0, "mean_ms": None, "p50_ms": None, "p95_ms": None}
    ordered = sorted(values)
    return {"count": len(values), "mean_ms": statistics.mean(values),
            "p50_ms": ordered[math.ceil(len(values) * .5) - 1],
            "p95_ms": ordered[math.ceil(len(values) * .95) - 1]}


def summarize(rows, start, end):
    # Cohort selected by callback start. A tail frame may complete after end;
    # keep its latency but exclude it from completions inside the fixed window.
    cohort = [r for r in rows if start <= r["callback_ns"] < end]
    require(cohort, "no samples in measurement window")
    displayed = [r for r in cohort if r["outcome"] == "displayed"]
    def durations(a, b):
        return [(r[b] - r[a]) / 1e6 for r in displayed if r[a] and r[b]]
    duration = (end - start) / 1e9
    analyzed = sum(bool(r["detection_end_ns"]) and r["analysis_end_ns"] <= end for r in cohort)
    published = sum(r["ui_published_ns"] <= end for r in displayed)
    server = [r["server_duration_ns"] / 1e6 for r in displayed if r["request_id"] and r["server_duration_ns"]]
    call = durations("inference_start_ns", "inference_end_ns")
    overhead = [(r["inference_end_ns"] - r["inference_start_ns"] - r["server_duration_ns"]) / 1e6
                for r in displayed if r["request_id"] and r["inference_start_ns"]]
    gaps = [(b["callback_ns"] - a["callback_ns"]) / 1e6 for a, b in zip(cohort, cohort[1:])]
    models = None
    if MODEL_FIELDS[0] in rows[0]:
        models = {
            name: distribution([row[field] / 1e6 for row in cohort if row[field]])
            for name, field in zip(("scrfd", "minifas", "edgeface"), MODEL_FIELDS)
        }
    return {"session": rows[0]["session"], "mode": rows[0]["mode"], "joint": rows[0]["joint"] == "true",
            "model_timings": models,
            "recorded_configuration": {"ort_intra_threads": rows[0].get('ort_intra_threads'),
                "camera_backpressure": rows[0].get('camera_backpressure')},
            "start_ns": start, "end_ns": end, "duration_s": duration,
            "samples": len(cohort), "displayed": len(displayed),
            "discarded": sum(r["outcome"] == "discarded" for r in cohort),
            "errors": sum(r["outcome"] == "error" for r in cohort),
            "tail_completions": sum(r["analysis_end_ns"] > end for r in cohort),
            "analyzed_fps": analyzed / duration, "published_fps": published / duration,
            "max_callback_gap_ms": max(gaps, default=0),
            "callback_to_ui": distribution(durations("callback_ns", "ui_published_ns")),
            "detection": distribution(durations("callback_ns", "detection_end_ns")),
            "preprocessing": distribution(durations("detection_end_ns", "preprocessing_end_ns")),
            "inference_call": distribution(call), "server": distribution(server),
            "ipc_residual": distribution(overhead),
            "ui_queue": distribution(durations("ui_queued_ns", "ui_published_ns"))}


def nonempty(value, label):
    require(isinstance(value, str) and bool(value.strip()) and value != "TODO", f"{label}: required metadata missing")


def sha(value, label):
    require(isinstance(value, str) and len(value) == 64 and all(c in "0123456789abcdef" for c in value), f"{label}: invalid SHA-256")


def analyze_manifest(path):
    manifest = json.loads(path.read_text(encoding="utf-8-sig"))
    require(isinstance(manifest, dict), "manifest must be a JSON object")
    require(manifest.get("schema") == "zhaomian-paired-experiment-v1", "unsupported manifest schema")
    comparison = manifest.get("comparison", "process")
    require(isinstance(comparison, str) and comparison in COMPARISONS, "unsupported comparison")
    variable_key, levels = COMPARISONS[comparison]
    for key in ("experiment_id", "recorded_at", "operator_notes"):
        nonempty(manifest.get(key), key)
    device = manifest["device"]
    require(isinstance(device, dict), "device must be an object")
    for key in ("serial", "model", "abi", "build_fingerprint"):
        nonempty(device.get(key), f"device.{key}")
    require(type(device.get("sdk")) is int and device["sdk"] >= 26, "invalid device SDK")
    require(device.get("kind") in ("emulator", "physical"), "invalid device kind")
    common = manifest["common"]
    require(isinstance(common, dict), "common must be an object")
    for key in ("app_version", "onnx_runtime", "execution_provider", "camera_source", "camera_resolution", "input_id", "host_load", "thermal_conditions"):
        nonempty(common.get(key), f"common.{key}")
    sha(common.get("apk_sha256"), "common.apk_sha256")
    require(isinstance(common.get("model_sha256"), dict), "model_sha256 must be an object")
    for name in ("det_500m.onnx", "minifasnet_v2.onnx", "edgeface_xxs.onnx"):
        sha(common.get("model_sha256", {}).get(name), f"model.{name}")
    require(common.get("joint") is True, "paired experiment requires joint inference enabled")
    require(common.get("workload") in ("no-face", "live-face"), "workload must be explicitly no-face or live-face")
    require(common.get("detector_input") == [640, 640], "this protocol requires current 640x640 detector")
    if comparison != "process":
        require(common.get("mode") in ("LOCAL", "REMOTE"), "fixed common.mode is required")
    if comparison == "threads":
        require(common.get("ort_intra_threads") is None, "thread count varies by run")
    else:
        require(type(common.get("ort_intra_threads")) is int and common["ort_intra_threads"] in (1, 2),
                "invalid fixed ORT thread count")
    if comparison == "backpressure":
        require(common.get("backpressure") is None, "backpressure varies by run")
    else:
        require(common.get("backpressure") in BACKPRESSURE, "invalid fixed camera backpressure")
    require(type(common.get("max_in_flight")) is int and common["max_in_flight"] == 1, "unexpected queue policy")
    policy = common["liveness_policy"]
    require(isinstance(policy, dict), "liveness_policy must be an object")
    threshold = positive(policy.get("threshold"), "liveness threshold")
    require(threshold <= 1, "liveness threshold exceeds 1")
    for key in ("consecutive_frames", "max_gap_ms"):
        require(type(policy.get(key)) is int and policy[key] > 0, f"invalid policy.{key}")
    require(type(policy.get("iou")) in (int, float) and 0 < policy["iou"] <= 1, "invalid policy IoU")
    protocol = manifest["protocol"]
    require(isinstance(protocol, dict), "protocol must be an object")
    warmup = positive(protocol.get("warmup_s"), "warmup_s")
    duration = positive(protocol.get("measurement_s"), "measurement_s")
    minimum = protocol.get("minimum_displayed_frames")
    repeats = protocol.get("paired_rounds")
    require(type(minimum) is int and minimum >= 20, "at least 20 displayed frames required per round")
    require(type(repeats) is int and repeats >= 3, "at least three paired rounds required")
    runs = manifest["runs"]
    require(isinstance(runs, list) and len(runs) == repeats * 2, "incomplete paired runs")
    summaries, seen_sessions, seen_hashes = [], set(), set()
    for index, run in enumerate(runs):
        require(isinstance(run, dict), "each run must be an object")
        pair = run.get("pair")
        require(type(pair) is int and 1 <= pair <= repeats, "invalid pair number")
        expected_pair = index // 2 + 1
        level = run.get(variable_key)
        expected_level = levels[index % 2 if expected_pair % 2 else 1 - index % 2]
        require(pair == expected_pair and type(level) is type(expected_level) and level == expected_level,
                f"use counterbalanced pair order for {comparison}: {levels[0]}/{levels[1]}, {levels[1]}/{levels[0]}, ...")
        mode = level if comparison == "process" else common["mode"]
        threads = level if comparison == "threads" else common["ort_intra_threads"]
        backpressure = level if comparison == "backpressure" else common["backpressure"]
        require(run.get("mode", mode) == mode, "run mode differs from comparison")
        sha(run.get("csv_sha256"), "run.csv_sha256")
        csv_path = path.parent / run["csv"]
        actual_hash = digest(csv_path)
        require(actual_hash == run["csv_sha256"], f"{csv_path}: CSV checksum mismatch")
        require(actual_hash not in seen_hashes, "a CSV cannot be reused in multiple rounds")
        rows = read_rows(csv_path)
        first = rows[0]
        require(first["session"] == run.get("session"), "CSV session differs from manifest")
        require(first["session"] not in seen_sessions, "each round needs a fresh camera session")
        require(first["frame_id"] == 1, "session beginning missing: rolling window cannot establish warmup origin")
        require(first["mode"] == mode and first["joint"] == "true", "CSV configuration differs from manifest")
        require(comparison == "process" or first['ort_intra_threads'] is not None,
                "thread/backpressure comparison requires recorded configuration")
        if first['ort_intra_threads'] is not None:
            require(first['ort_intra_threads'] == threads and first['camera_backpressure'] == backpressure,
                    'Recorded settings differ from manifest')
        if MODEL_FIELDS[0] in first:
            require(rows[-1]["frame_id"] == len(rows), "capture has missing frame records")
        start = first["callback_ns"] + round(warmup * 1e9)
        end = start + round(duration * 1e9)
        require(rows[-1]["callback_ns"] >= end, "recording ends before the fixed measurement window")
        summary = summarize(rows, start, end)
        require(summary["displayed"] >= minimum, "insufficient displayed frames in measurement window")
        # Keep errors and discards visible; do not silently remove a slow round.
        summary.update(pair=pair, level=level, csv=run["csv"], csv_sha256=actual_hash,
                       warmup_samples=sum(r["callback_ns"] < start for r in rows))
        summaries.append(summary)
        seen_hashes.add(actual_hash)
        seen_sessions.add(first["session"])
    deltas = []
    for pair in range(1, repeats + 1):
        a, b = (next(r for r in summaries if r["pair"] == pair and r["level"] == level) for level in levels)
        suffix = "remote_minus_local" if comparison == "process" else "b_minus_a"
        deltas.append({"pair": pair,
                       f"mean_ms_{suffix}": b["callback_to_ui"]["mean_ms"] - a["callback_to_ui"]["mean_ms"],
                       f"p95_ms_{suffix}": b["callback_to_ui"]["p95_ms"] - a["callback_to_ui"]["p95_ms"],
                       f"published_fps_{suffix}": b["published_fps"] - a["published_fps"]})
    return {"schema": "zhaomian-experiment-report-v1", "kind": "paired-fixed-window",
            "comparison": comparison, "levels": levels,
            "manifest_sha256": digest(path), "metadata": manifest,
            "runs": summaries, "paired_deltas": deltas,
            "limits": ["Metadata is operator-declared; only CSV identity, hash and timing are verified.",
                       "Descriptive paired results, not statistical significance or causality.",
                       "Callback-to-UI state submission is not camera-to-screen latency.",
                       "No-face workload does not execute MiniFASNet or EdgeFace.",
                       "IPC residual includes serialization, dispatch, waiting and response handling; not pure Binder time.",
                       "No CPU, memory, thermal, spoof-resistance or recognition-accuracy measurements."]}


def markdown(report):
    lines = ["# 照面实验数据汇总", "", "诊断数据：不用于单／双进程优劣比较。" if report["kind"] == "diagnostic" else
             "固定窗口、交替顺序的配对实验；结果为描述性统计，元数据由操作者声明。", "",
             "| 轮次 | 配置 | 有效/丢弃/错误 | 均值 ms | P50 ms | P95 ms | 分析 FPS | 提交 FPS |",
             "|---|---|---|---|---|---|---|---|"]
    def fmt(value):
        return "—" if value is None else f"{value:.3f}"
    for run in report["runs"]:
        latency = run["callback_to_ui"]
        lines.append(f"| {run.get('pair', '诊断')} | {run.get('level', run['mode'])} | {run['displayed']}/{run['discarded']}/{run['errors']} | "
                     f"{fmt(latency['mean_ms'])} | {fmt(latency['p50_ms'])} | {fmt(latency['p95_ms'])} | "
                     f"{fmt(run['analyzed_fps'])} | {fmt(run['published_fps'])} |")
    if any(run.get("model_timings") is not None for run in report["runs"]):
        lines += ["", "| 轮次 | 配置 | 模型 | 完成帧 | 均值 ms | P50 ms | P95 ms |",
                  "|---|---|---|---|---|---|---|"]
        for run in report["runs"]:
            for name, timing in (run.get("model_timings") or {}).items():
                lines.append(f"| {run.get('pair', '诊断')} | {run.get('level', run['mode'])} | {name} | "
                             f"{timing['count']} | {fmt(timing['mean_ms'])} | {fmt(timing['p50_ms'])} | {fmt(timing['p95_ms'])} |")
    if report.get("paired_deltas"):
        a, b = report["levels"]
        suffix = "remote_minus_local" if report["comparison"] == "process" else "b_minus_a"
        lines += ["", f"配对差值为 {b} − {a}。每轮 P95 单独计算。", "",
                  "| 配对 | 均值差 ms | P95 差 ms | 提交 FPS 差 |", "|---|---|---|---|"]
        for pair in report["paired_deltas"]:
            lines.append(f"| {pair['pair']} | {fmt(pair[f'mean_ms_{suffix}'])} | "
                         f"{fmt(pair[f'p95_ms_{suffix}'])} | {fmt(pair[f'published_fps_{suffix}'])} |")
    lines += ["", "回调→UI 表示状态提交，并非实际屏幕显示。FPS 按固定窗口内完成数计算；窗口末尾尚未完成帧仍保留延迟，单列尾帧数。",
              "IPC 剩余时间包含序列化、调度、等待和回调处理，不能称为纯 Binder 开销。",
              "无人脸画面仅验证检测和空请求路径，不能代表完整三模型性能。", ""]
    return "\n".join(lines)


def write_report(report, output):
    output.mkdir(parents=True, exist_ok=True)
    (output / "summary.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (output / "summary.md").write_text(markdown(report), encoding="utf-8")
    with (output / "rounds.csv").open("w", encoding="utf-8-sig", newline="") as stream:
        columns = ["pair", "mode", "level", "session", "samples", "displayed", "discarded", "errors", "tail_completions",
                   "duration_s", "analyzed_fps", "published_fps", "mean_ms", "p50_ms", "p95_ms"]
        writer = csv.DictWriter(stream, fieldnames=columns)
        writer.writeheader()
        for run in report["runs"]:
            row = {k: run.get(k, "") for k in columns}
            row.update({k: run["callback_to_ui"][k] for k in ("mean_ms", "p50_ms", "p95_ms")})
            writer.writerow(row)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--manifest", type=Path)
    source.add_argument("--diagnostic", type=Path, help="validate one CSV without a comparison verdict")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.manifest:
            report = analyze_manifest(args.manifest)
        else:
            rows = read_rows(args.diagnostic)
            start = rows[0]["callback_ns"]
            end = max(r["analysis_end_ns"] for r in rows)
            require(end > start, "zero measurement duration")
            report = {"schema": "zhaomian-experiment-report-v1", "kind": "diagnostic",
                      "csv_sha256": digest(args.diagnostic), "runs": [summarize(rows, start, end)],
                      "limits": ["No controlled metadata, warmup or repetitions: diagnostic only."]}
        write_report(report, args.output)
        print(json.dumps({"kind": report["kind"], "runs": len(report["runs"]), "output": str(args.output)}, ensure_ascii=False))
        return 0
    except (ValueError, OSError, KeyError, TypeError, UnicodeError, OverflowError) as error:
        # Never leave an old successful report looking like this invocation's
        # result. Keep the round CSV for inspection but invalidate both summaries.
        try:
            args.output.mkdir(parents=True, exist_ok=True)
            (args.output / "summary.json").write_text(json.dumps({"kind": "validation-failed", "error": str(error)},
                ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            (args.output / "summary.md").write_text("# 实验数据校验失败\n\n本次未生成有效统计结论。已有 rounds.csv 如存在，为旧结果。\n", encoding="utf-8")
        except OSError:
            pass  # Preserve the original validation error if the output is unwritable.
        print(f"Experiment validation failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
