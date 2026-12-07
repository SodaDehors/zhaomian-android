"""Compare SCRFD 640/320 on scaled crops of a pinned public-domain fixture."""
import argparse
import hashlib
import io
import json
import math
from pathlib import Path
import subprocess
import uuid
import zipfile


SHA256 = "88431cd9653ccd539741b555fb0a46b61558b301d4110412b5bc28b5e3ea6cb5"
CROP = (145, 32, 306, 190)
BOX = (179, 69, 272, 178)
POINTS = ((203, 101), (246, 102), (222, 125), (204, 145), (244, 145))
WIDTHS = (12, 16, 20, 24, 32, 48, 72, 96)


def make_fixture(path, output):
    from PIL import Image, ImageOps

    source = path.read_bytes()
    if hashlib.sha256(source).hexdigest() != SHA256:
        raise ValueError("Fixture SHA-256 does not match the pinned source")
    names = []
    with Image.open(io.BytesIO(source)) as original, zipfile.ZipFile(output, "w", zipfile.ZIP_STORED) as bundle:
        crop = original.convert("RGB").crop(CROP)
        for target in WIDTHS:
            width = round(crop.width * target / (BOX[2] - BOX[0]))
            height = round(crop.height * width / crop.width)
            scaled = crop.resize((width, height), Image.Resampling.LANCZOS)
            sx, sy = width / crop.width, height / crop.height
            for mirrored in (False, True):
                left, top = (45, 75) if mirrored else ((640 - width) // 2, (480 - height) // 2)
                canvas = Image.new("RGB", (640, 480), (118, 118, 118))
                canvas.paste(ImageOps.mirror(scaled) if mirrored else scaled, (left, top))

                def location(x, y):
                    offset = (x - CROP[0]) * sx
                    return [left + (width - offset if mirrored else offset), top + (y - CROP[1]) * sy]

                a, b = location(*BOX[:2]), location(*BOX[2:])
                landmarks = [location(*point) for point in POINTS]
                if mirrored:
                    landmarks = [landmarks[i] for i in (1, 0, 2, 4, 3)]
                name = f"case-{len(names):02}.png"
                encoded = io.BytesIO()
                canvas.save(encoded, format="PNG")
                bundle.writestr(name, encoded.getvalue())
                names.append({"name": name, "nominal_face_width": target, "mirrored": mirrored,
                              "box": [min(a[0], b[0]), a[1], max(a[0], b[0]), b[1]], "points": landmarks})
    return names


def overlap(first, second):
    intersection = (max(0, min(first[2], second[2]) - max(first[0], second[0]))
                    * max(0, min(first[3], second[3]) - max(first[1], second[1])))
    area = lambda box: (box[2] - box[0]) * (box[3] - box[1])
    return intersection / (area(first) + area(second) - intersection)


def score(annotations, measured):
    if [row["name"] for row in annotations] != [row["name"] for row in measured]:
        raise ValueError("Fixture and device cases differ")
    result = []
    for annotation, row in zip(annotations, measured):
        item = dict(annotation)
        face_width = annotation["box"][2] - annotation["box"][0]
        for side in (640, 320):
            faces = row[f"faces{side}"]
            matches = [(overlap(annotation["box"], face["box"]), face) for face in faces]
            iou, match = max(matches, key=lambda pair: pair[0], default=(0, None))
            detail = {"detections": len(faces), "iou": iou, "hit": iou >= .5}
            if match and detail["hit"]:
                if len(match["points"]) != 5:
                    raise ValueError("Expected five detector landmarks")
                distances = [math.dist(a, b) for a, b in zip(annotation["points"], match["points"])]
                detail["mean_landmark_error_px"] = sum(distances) / 5
                detail["mean_landmark_error_face_width"] = detail["mean_landmark_error_px"] / face_width
            item[str(side)] = detail
        downstream = row.get("downstream")
        if downstream and item["640"]["hit"] and item["320"]["hit"]:
            if (not all(0 <= downstream[key] <= 1 for key in ("live640", "live320"))
                    or not -1 <= downstream["embedding_cosine"] <= 1):
                raise ValueError("Invalid downstream measurement")
            item["downstream"] = dict(downstream, live_delta=abs(downstream["live640"] - downstream["live320"]))
        result.append(item)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--adb", type=Path, default=Path("D:/DevTools/AndroidSDK/platform-tools/adb.exe"))
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    summary = {"status": "failed"}
    try:
        fixture = args.output / "face-scale-fixtures.zip"
        annotations = make_fixture(args.source, fixture)
        (args.output / "annotations.json").write_text(json.dumps(annotations, indent=2) + "\n", encoding="utf-8")
        adb = [str(args.adb), "-s", args.serial]
        token = uuid.uuid4().hex
        path = f"cache/face-scale-{token}.zip"
        staging = f"/data/local/tmp/face-scale-{token}.zip"
        subprocess.run(adb + ["push", str(fixture), staging], capture_output=True, check=True, timeout=30)
        try:
            subprocess.run(adb + ["shell", f"cat {staging} | run-as com.zhaomian.oslab tee {path} >/dev/null"],
                           capture_output=True, check=True, timeout=30)
        finally:
            subprocess.run(adb + ["shell", "rm", "-f", staging], capture_output=True, check=True, timeout=30)
        checksum = subprocess.run(adb + ["shell", "run-as", "com.zhaomian.oslab", "sha256sum", path],
                                  capture_output=True, check=True, text=True, timeout=30).stdout.split()
        if not checksum or checksum[0] != hashlib.sha256(fixture.read_bytes()).hexdigest():
            raise ValueError("Fixture contents differ after transfer to Android")
        command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "face-scale", "-e", "fixture-id", token,
                         "com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation"]
        run = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", timeout=120)
        raw = run.stdout + "\n" + run.stderr
        (args.output / "instrumentation.txt").write_text(raw, encoding="utf-8")
        report = json.loads(raw)
        if run.returncode or report["suite"] != "face-scale-v1" or report["failed"] != 0:
            raise ValueError(report.get("error", "Unexpected Android report"))
        items = score(annotations, report["cases"])
        summary = {"status": "verified", "fixture_sha256": SHA256,
                   "hits": {side: sum(row[side]["hit"] for row in items) for side in ("640", "320")},
                   "downstream_count": sum("downstream" in row for row in items), "cases": items}
    except (OSError, ImportError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        summary["error"] = str(error)
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({key: value for key, value in summary.items() if key != "cases"}))
    return 0 if summary["status"] == "verified" else 1


if __name__ == "__main__":
    raise SystemExit(main())
