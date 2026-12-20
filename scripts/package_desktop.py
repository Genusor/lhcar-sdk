#!/usr/bin/env python3
"""Build a native LHCar Desktop executable, test it locally, then package it."""
from pathlib import Path
import argparse
import hashlib
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--platform", required=True, choices=["linux-amd64", "windows-amd64"])
args = parser.parse_args()
target, arch = args.platform.split("-")
actual = {"Linux": "linux", "Windows": "windows"}.get(platform.system())
if target != actual or platform.machine().lower() not in ("x86_64", "amd64"):
    raise SystemExit("Run on a matching x86-64 runner; the executable will be smoke tested.")
stage = ROOT / "dist" / "desktop-stage" / args.platform
out = ROOT / "dist" / "desktop"
stage.mkdir(parents=True, exist_ok=True)
out.mkdir(parents=True, exist_ok=True)
exe = stage / ("LHCar-FPV.exe" if target == "windows" else "lhcar-fpv")
env = os.environ.copy()
env.update(CGO_ENABLED="0", GOOS=target, GOARCH=arch)
subprocess.run(["go", "build", "-trimpath", "-ldflags=-s -w", "-o", str(exe), "./cmd/lhcar"],
               cwd=ROOT, env=env, check=True)
subprocess.run([sys.executable, str(ROOT / "scripts" / "desktop_smoke.py"), str(exe)], check=True)
shutil.copyfile(ROOT / "LICENSE", stage / "LICENSE.txt")
shutil.copyfile(ROOT / "docs" / "desktop.md", stage / "README.txt")
name = "LHCar-FPV-" + args.platform
files = [exe, stage / "README.txt", stage / "LICENSE.txt"]
if target == "windows":
    archive = out / (name + ".zip")
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
        for f in files:
            z.write(f, name + "/" + f.name)
else:
    archive = out / (name + ".tar.gz")
    with tarfile.open(archive, "w:gz") as t:
        for f in files:
            info = t.gettarinfo(str(f), name + "/" + f.name)
            info.mode = 0o755 if f == exe else 0o644
            with f.open("rb") as stream:
                t.addfile(info, stream)
digest = hashlib.sha256(archive.read_bytes()).hexdigest()
(out / (archive.name + ".sha256")).write_text(f"{digest}  {archive.name}\n", encoding="utf-8")
print("Packaged:", archive)
