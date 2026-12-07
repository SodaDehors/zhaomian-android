#!/usr/bin/env python3
"""Prepare ONNX Runtime 1.22.0 when its CocoaPods download host is unavailable."""

from pathlib import Path
import hashlib
import json
import shutil
import struct
import subprocess
import urllib.request
import zipfile
import zlib

IOS = Path(__file__).resolve().parent
ROOT = IOS / ".build"
VERSION = "1.22.0"
COMMIT = "f217402897f40ebba457e2421bc0a4702771968e"
FRAMEWORK_SHA256 = "8a64917aecbb87ad49ca78f8a1e442f713ea633d8475e576369802fb2af6e767"
PACKAGE = (
    "https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/"
    f"{VERSION}/microsoft.ml.onnxruntime.{VERSION}.nupkg"
)


def fetch_range(value):
    request = urllib.request.Request(
        PACKAGE, headers={"Range": f"bytes={value}", "User-Agent": "Zhaomian-local-build"}
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        if response.status != 206:
            raise RuntimeError("NuGet server must support byte ranges")
        content_range = response.headers["Content-Range"]
        data = response.read()
    return data, content_range


def package_member(info):
    header, _ = fetch_range(f"{info.header_offset}-{info.header_offset + 29}")
    name_length, extra_length = struct.unpack_from("<HH", header, 26)
    start = info.header_offset + 30 + name_length + extra_length
    data, _ = fetch_range(f"{start}-{start + info.compress_size - 1}")
    if info.compress_type == zipfile.ZIP_DEFLATED:
        data = zlib.decompress(data, -15)
    elif info.compress_type != zipfile.ZIP_STORED:
        raise RuntimeError("Unsupported ZIP compression")
    if len(data) != info.file_size or zlib.crc32(data) != info.CRC:
        raise RuntimeError(f"NuGet ZIP member failed integrity check: {info.filename}")
    return data


def prepare_framework():
    archive_path = ROOT / f"onnxruntime-ios-{VERSION}.zip"
    if not archive_path.exists():
        print("Downloading the iOS framework from Microsoft's NuGet package...", flush=True)
        tail, content_range = fetch_range("-131072")
        total = int(content_range.split("/")[-1])
        index = ROOT / "nuget-index.zip"
        with index.open("wb") as output:
            output.seek(total - len(tail))
            output.write(tail)
        with zipfile.ZipFile(index) as package:
            info = package.getinfo("runtimes/ios/native/onnxruntime.xcframework.zip")
            archive_path.write_bytes(package_member(info))
    if hashlib.sha256(archive_path.read_bytes()).hexdigest() != FRAMEWORK_SHA256:
        raise RuntimeError("The iOS framework archive does not match the verified 1.22.0 package")
    with zipfile.ZipFile(archive_path) as archive:
        for name in archive.namelist():
            if not name.startswith("onnxruntime.xcframework/") or ".." in Path(name).parts:
                raise RuntimeError("Unexpected archive path")
        archive.extractall(ROOT / "onnxruntime-c")


def prepare_source():
    source = ROOT / "onnxruntime-source"
    if not (source / ".git").exists():
        subprocess.run(["git", "init", str(source)], check=True)
    head = subprocess.run(
        ["git", "-C", str(source), "rev-parse", "HEAD"],
        capture_output=True, text=True,
    )
    if head.returncode != 0 or head.stdout.strip() != COMMIT:
        ssh = "ssh -o BatchMode=yes -o ConnectTimeout=15 -o StrictHostKeyChecking=yes"
        # Every source must serve the exact commit recorded in Microsoft's NuGet metadata.
        for repository in ("microsoft/onnxruntime", "raymondxyang/onnxruntime"):
            result = subprocess.run([
                "git", "-C", str(source), "-c", f"core.sshCommand={ssh}",
                "fetch", "--depth=1", "--filter=blob:none",
                f"ssh://git@ssh.github.com:443/{repository}.git", COMMIT,
            ])
            if result.returncode == 0:
                break
        else:
            raise RuntimeError("Could not obtain the pinned ONNX Runtime source commit")
        subprocess.run([
            "git", "-C", str(source), "sparse-checkout", "set", "objectivec",
            "include/onnxruntime/core/session",
        ], check=True)
        subprocess.run([
            "git", "-C", str(source), "-c", f"core.sshCommand={ssh}",
            "checkout", "--detach", "FETCH_HEAD",
        ], check=True)
    actual = subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip()
    if actual != COMMIT:
        raise RuntimeError("ONNX Runtime source commit mismatch")
    return source


def main():
    ROOT.mkdir(exist_ok=True)
    prepare_framework()
    source = prepare_source()
    shutil.copytree(source / "objectivec", ROOT / "onnxruntime-objc/objectivec", dirs_exist_ok=True)
    headers = ROOT / "onnxruntime-c/onnxruntime.xcframework/ios-arm64/onnxruntime.framework/Headers"
    shutil.copytree(headers, ROOT / "onnxruntime-c/Headers", dirs_exist_ok=True)
    for name in ("onnxruntime-c", "onnxruntime-objc"):
        spec = IOS / "runtime-podspecs" / f"{name}.podspec.json"
        if json.loads(spec.read_text())["version"] != VERSION:
            raise RuntimeError("Podspec version mismatch")
        shutil.copy2(spec, ROOT / name / spec.name)
        shutil.copy2(source / "LICENSE", ROOT / name / "LICENSE")
    print("Local ONNX Runtime 1.22.0 is ready.")
    print("Next: ZHAOMIAN_ORT_LOCAL_ROOT=.build pod install --no-repo-update")


if __name__ == "__main__":
    main()
