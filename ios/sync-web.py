#!/usr/bin/env python3
"""Copy the SAME mini-computer + 2048 board web assets the Android app embeds into ios/Web (git-ignored, bundled as a folder reference).
Run before every Xcode build:  python3 ios/sync-web.py   (optional: --src <dir containing index.html>)"""
import argparse, hashlib, pathlib, shutil, sys

here = pathlib.Path(__file__).resolve().parent
ap = argparse.ArgumentParser()
ap.add_argument("--src", default=str(here.parent / "app/src/main/assets/web"))
a = ap.parse_args()
src, dst = pathlib.Path(a.src), here / "Web"

need = ["index.html", "app.js", "board.js", "computer.js", "style.css", "model/console.glb", "vendor/three.module.min.js"]
missing = [n for n in need if not (src / n).is_file()]
if missing:
    sys.exit(f"web source {src} is missing: {missing}")

if dst.exists():
    shutil.rmtree(dst)
shutil.copytree(src, dst)

h = hashlib.sha256()
n = 0
for f in sorted(p for p in dst.rglob("*") if p.is_file()):
    h.update(f.relative_to(dst).as_posix().encode()); h.update(f.read_bytes()); n += 1
print(f"synced {n} files from {src} -> {dst}  sha256={h.hexdigest()[:16]}")
