"""Compare Android image preprocessing and model adapters with desktop references."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys


spec = importlib.util.spec_from_file_location("benchmark", Path(__file__).with_name("Test-ThreadBenchmark.py"))
benchmark = importlib.util.module_from_spec(spec)
spec.loader.exec_module(benchmark)


def image(np, width, height):
    y, x = np.indices((height, width))
    return np.stack((3*x + 5*y + 11, 7*x + 11*y + 53, 13*x + 17*y + 101), axis=-1).astype(np.uint8)


def digest(array):
    return hashlib.sha256(array.tobytes()).hexdigest()


def decode_faces(np, outputs, rotation):
    candidates = []
    for level, stride in enumerate((8, 16, 32)):
        scores = outputs[level].reshape(-1)
        boxes = outputs[level + 3].reshape(-1, 4)
        points = outputs[level + 6].reshape(-1, 5, 2)
        grid_size = 640 // stride
        for anchor in np.flatnonzero(scores >= .5):
            row, col = divmod(int(anchor) // 2, grid_size)
            center = np.array([col * stride, row * stride], dtype=np.float32)
            left_top = center - boxes[anchor, :2] * stride
            right_bottom = center + boxes[anchor, 2:] * stride
            landmarks = center + points[anchor] * stride
            if np.all(left_top < right_bottom) and np.isfinite(landmarks).all():
                candidates.append((float(scores[anchor]), left_top, right_bottom, landmarks))
    kept = []
    for score, a, b, points in sorted(candidates, key=lambda face: -face[0]):
        area = np.prod(b - a)
        overlaps = []
        for _, c, d, _ in kept:
            intersection = np.prod(np.maximum(0, np.minimum(b, d) - np.maximum(a, c)))
            overlaps.append(intersection / (area + np.prod(d - c) - intersection))
        if not any(overlap > .4 for overlap in overlaps):
            kept.append((score, a, b, points))
    faces = []
    for score, a, b, points in kept:
        if rotation == 90:
            a, b = [a[1], 352 - b[0]], [b[1], 352 - a[0]]
            points = np.column_stack((points[:, 1], 352 - points[:, 0]))
        else:
            a, b, points = a + [0, 32], b + [0, 32], points + [0, 32]
        faces.append([score, *a, *b, *points.ravel()])
    return np.asarray(faces).reshape(-1, 15)


def references(assets, np, ort):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    sessions = {}
    for asset, (expected_hash, _) in benchmark.ASSETS.items():
        model = (assets / asset).read_bytes()
        if hashlib.sha256(model).hexdigest() != expected_hash:
            raise ValueError(f"Model hash differs: {asset}")
        sessions[Path(asset).stem] = ort.InferenceSession(model, sess_options=options, providers=["CPUExecutionProvider"])

    def infer(name, rgb, normalize):
        session = sessions[name]
        tensor = normalize(rgb.astype("<f4")).transpose(2, 0, 1)[None].copy()
        return tensor, session.run(None, {session.get_inputs()[0].name: tensor})

    result = {}
    crop = image(np, 640, 480)[32:352]
    for rotation in (0, 90):
        rotated = np.rot90(crop, -(rotation // 90))
        padded = np.zeros((640, 640, 3), np.uint8)
        padded[:rotated.shape[0], :rotated.shape[1]] = rotated
        tensor, outputs = infer("det_500m", padded, lambda rgb: (rgb - 127.5) / 128)
        points = [0, 0, 640, 320, 120, 40] if rotation == 0 else [320, 0, 0, 640, 280, 120]
        result[f"scrfd-{rotation}"] = (digest(tensor), {"points": points, "faces": decode_faces(np, outputs, rotation)})

    portrait = image(np, 160, 144)
    for name, x, y in (("minifas-18", 0, 0), ("minifas-100", 60, 58)):
        cropped = portrait[y:y+80, x:x+80]
        _, outputs = infer("minifasnet_v2", cropped, lambda rgb: rgb[:, :, ::-1])
        logits = outputs[0].reshape(-1)
        scores = np.exp((logits - logits.max()).astype(np.float64))
        result[name] = (digest(cropped), {"output": scores / scores.sum()})
    for dx, dy in ((16, 8), (32, 24)):
        aligned = portrait[dy:dy+112, dx:dx+112]
        _, outputs = infer("edgeface_xxs", aligned, lambda rgb: (rgb/255 - .5) / .5)
        embedding = outputs[0].reshape(-1)
        result[f"edgeface-{dx}"] = (digest(aligned), {"output": embedding / np.linalg.norm(embedding)})
    return result


def validate(device, expected, np):
    names = [case["case"] for case in device["cases"]]
    if names != list(expected):
        raise ValueError("Incomplete, reordered or duplicate Android image cases")
    checks = []
    for case in device["cases"]:
        name = case["case"]
        expected_hash, values = expected[name]
        if case["input_sha256"] != expected_hash:
            raise ValueError(f"Prepared input differs: {name}")
        comparison = {}
        for field, reference in values.items():
            reference = np.asarray(reference, dtype=np.float64)
            actual = np.asarray(case[field], dtype=np.float64)
            if field == "faces":
                actual = actual.reshape(-1, 15)
            if actual.shape != reference.shape or not np.isfinite(actual).all():
                raise ValueError(f"Invalid output shape or values: {name}/{field}")
            delta = np.abs(actual - reference)
            tolerance = 1e-4 + 1e-4 * np.abs(reference)
            if np.any(delta > tolerance):
                raise ValueError(f"Reference tolerance exceeded: {name}/{field}")
            comparison[field] = {"elements": actual.size, "max_abs_error": float(delta.max(initial=0))}
        checks.append({"case": name, "input_sha256": expected_hash, "outputs": comparison})
    return checks


def main(args):
    args.output.mkdir(parents=True, exist_ok=False)
    if args.desktop_runtime:
        sys.path.insert(0, str(args.desktop_runtime.resolve()))
    report = {"schema": "zhaomian-fixed-images-v1", "status": "failed"}
    try:
        import numpy as np
        import onnxruntime as ort

        command = [str(args.adb), "-s", args.serial, "shell", "am", "instrument", "-w",
                   "-e", "suite", "fixed-image", "com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation"]
        run = subprocess.run(command, capture_output=True, encoding="utf-8", errors="replace", timeout=120)
        raw = run.stdout + "\n" + run.stderr
        (args.output / "instrumentation.txt").write_text(raw, encoding="utf-8")
        device = benchmark.parse_output(raw, run.returncode)
        if device["suite"] != "fixed-image-v1" or device["failed"] != 0:
            raise ValueError(device.get("error", "Unexpected fixed-image report"))
        if device["ort_version"] != ort.__version__ or ort.__version__ != "1.22.0":
            raise ValueError("Expected ONNX Runtime 1.22.0 on both platforms")
        report["checks"] = validate(device, references(args.assets, np, ort), np)
        report["status"] = "verified"
    except (ImportError, KeyError, OSError, TypeError, ValueError, subprocess.SubprocessError) as error:
        report["error"] = str(error)
    (args.output / "summary.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False))
    return 0 if report["status"] == "verified" else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    parser.add_argument("--assets", type=Path, default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    parser.add_argument("--desktop-runtime", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    raise SystemExit(main(parser.parse_args()))
