"""Collect one Android graph benchmark and compare all model outputs on desktop."""
import argparse
import hashlib
import importlib.util
import io
import json
import math
from pathlib import Path
import struct
import subprocess
import sys


spec = importlib.util.spec_from_file_location("benchmark", Path(__file__).with_name("Test-ThreadBenchmark.py"))
benchmark = importlib.util.module_from_spec(spec)
spec.loader.exec_module(benchmark)


def read_outputs(raw, np):
    stream = io.BytesIO(raw)

    def read(size):
        value = stream.read(size)
        if len(value) != size:
            raise ValueError("Truncated Android model outputs")
        return value

    def integer():
        return struct.unpack(">i", read(4))[0]

    def text():
        size = integer()
        if not 1 <= size <= 1024:
            raise ValueError("Invalid model or output name length")
        return read(size).decode("utf-8")

    assets = {}
    for expected, (_, side) in benchmark.ASSETS.items():
        asset, count = text(), integer()
        if asset != expected or count != (9 if side == 640 else 1):
            raise ValueError("Unexpected Android model output inventory")
        outputs = {}
        for _ in range(count):
            name, rank = text(), integer()
            if name in outputs or not 1 <= rank <= 8:
                raise ValueError("Invalid Android output descriptor")
            shape = struct.unpack(f">{rank}q", read(rank * 8))
            size = integer()
            if min(shape) < 1 or size != math.prod(shape) or not 1 <= size <= 2_000_000:
                raise ValueError("Invalid Android output shape or length")
            outputs[name] = np.frombuffer(read(size * 4), dtype=">f4").reshape(shape)
        assets[asset] = outputs
    if stream.read(1):
        raise ValueError("Unexpected data after Android model outputs")
    return assets


def compare_desktop(args, device, android, np, ort):
    if ort.__version__ != "1.22.0" or device["ort_version"] != ort.__version__:
        raise ValueError("Desktop and Android must use ONNX Runtime 1.22.0")
    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    summaries = []
    for asset, (digest, side) in benchmark.ASSETS.items():
        model = (args.assets / asset).read_bytes()
        if hashlib.sha256(model).hexdigest() != digest:
            raise ValueError(f"Unexpected desktop model hash: {asset}")
        pixels = (np.arange(3 * side * side, dtype=np.int32) * 37 + 17) % 256
        tensor = pixels.astype("<f4")
        if side != 80:
            tensor = (tensor - np.float32(127.5)) / np.float32(128)
        tensor = tensor.reshape(1, 3, side, side)
        device_inputs = {r["input_sha256_le_f32"] for r in device["runs"] if r["asset"] == asset}
        if device_inputs != {hashlib.sha256(tensor.tobytes()).hexdigest()}:
            raise ValueError(f"Desktop and Android inputs differ: {asset}")
        session = ort.InferenceSession(model, sess_options=options, providers=["CPUExecutionProvider"])
        input_ = session.get_inputs()[0].name
        names = [output.name for output in session.get_outputs()]
        if set(names) != set(android[asset]):
            raise ValueError(f"Output names differ: {asset}")
        outputs = []
        for name, expected in zip(names, session.run(names, {input_: tensor})):
            actual = android[asset][name]
            if expected.shape != actual.shape or expected.dtype != np.float32:
                raise ValueError(f"Output shape or type differs: {asset}/{name}")
            if not np.isfinite(expected).all() or not np.isfinite(actual).all():
                raise ValueError(f"Non-finite output: {asset}/{name}")
            delta = np.abs(actual.astype(np.float64) - expected)
            ratio = delta / (1e-4 + 1e-4 * np.abs(expected.astype(np.float64)))
            outputs.append({
                "name": name, "shape": list(actual.shape), "elements": actual.size,
                "max_absolute_error": float(delta.max()),
                "max_tolerance_ratio": float(ratio.max()),
                "within_tolerance": bool((ratio <= 1).all()),
            })
        summaries.append({"asset": asset, "outputs": outputs})
    return summaries


def main(args):
    args.output.mkdir(parents=True, exist_ok=False)
    if args.desktop_runtime:
        sys.path.insert(0, str(args.desktop_runtime.resolve()))
    adb = [str(args.adb), "-s", args.serial]
    summary = {"schema": "zhaomian-model-reference-v1", "status": "failed"}
    try:
        import numpy as np
        import onnxruntime as ort

        command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "graph-benchmark",
                         "com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation"]
        result = subprocess.run(command, capture_output=True, encoding="utf-8", errors="replace", timeout=300)
        raw = result.stdout + "\n" + result.stderr
        (args.output / "instrumentation.txt").write_text(raw, encoding="utf-8")
        device = benchmark.parse_output(raw, result.returncode)
        (args.output / "android.json").write_text(json.dumps(device, indent=2) + "\n", encoding="utf-8")
        timings = benchmark.validate(device, optimization=True)
        summary["graph_optimization"] = timings["runs"]
        data = subprocess.run(
            adb + ["exec-out", "run-as", "com.zhaomian.oslab", "cat", "files/model-reference-v1.bin"],
            check=True, capture_output=True, timeout=30,
        ).stdout
        if hashlib.sha256(data).hexdigest() != device["reference_sha256"]:
            raise ValueError("Android output bytes differ from the instrumentation report")
        (args.output / "android-outputs.bin").write_bytes(data)
        summary["ort_version"] = ort.__version__
        summary["desktop_parity"] = compare_desktop(args, device, read_outputs(data, np), np, ort)
        if not all(output["within_tolerance"] for entry in summary["desktop_parity"] for output in entry["outputs"]):
            raise ValueError("Desktop/Android output exceeded the elementwise tolerance")
        summary["status"] = "verified"
    except (ImportError, OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        summary["error"] = str(error)
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(f"Model reference and graph benchmark: {summary['status']}. {summary.get('error', '')}".rstrip())
    return 0 if summary["status"] == "verified" else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    parser.add_argument("--assets", type=Path, default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    parser.add_argument("--desktop-runtime", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    raise SystemExit(main(parser.parse_args()))
