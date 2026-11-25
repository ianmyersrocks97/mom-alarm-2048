#!/usr/bin/env python3
"""Convert the four intense ADHD alarm sounds to 16-bit linear-PCM WAV (accepted by AlarmKit's AlertSound.named and UNNotificationSound)
into ios/Sounds/, and write ios/Sounds/sounds-manifest.json (id, file, sha256, duration, asset version) that the app validates before arming.
Needs ffmpeg on PATH.  Usage: python convert-sounds.py [--src C:/adhd-work/sounds]
A missing source is an ERROR (exit 2). Nothing is ever substituted."""
import argparse, hashlib, json, pathlib, shutil, subprocess, sys, wave

SOUNDS = [  # id, source stem, title, character (plan B2)
    ("air_horn", "adhd_air_horn", "Air Horn", "Short, repeated horn blasts"),
    ("train_horn", "adhd_train_horn", "Train Horn", "Sustained dissonant horn chord with breaks"),
    ("industrial_buzzer", "adhd_industrial_buzzer", "Industrial Buzzer", "Harsh rhythmic buzzer"),
    ("crash_alarm", "adhd_crash_alarm", "Crash Alarm", "Metallic crash followed by a repeating harsh pulse"),
]
MAX_SECONDS = 30  # UserNotifications limit for the pre-iOS-26 fallback; keeps one file valid for both paths
VERSION = 1

ap = argparse.ArgumentParser()
ap.add_argument("--src", default="C:/adhd-work/sounds")
a = ap.parse_args()
src, out = pathlib.Path(a.src), pathlib.Path(__file__).resolve().parent / "Sounds"
if not shutil.which("ffmpeg"):
    sys.exit("ffmpeg not found on PATH")

def find(stem):
    for ext in (".wav", ".mp3", ".ogg", ".m4a", ".flac"):
        if (src / (stem + ext)).is_file():
            return src / (stem + ext)

missing = [s for _, s, _, _ in SOUNDS if not find(s)]
if missing:
    sys.exit(f"missing source sounds in {src}: {missing}")

out.mkdir(exist_ok=True)
entries = []
for sid, stem, title, blurb in SOUNDS:
    dst = out / f"{stem}.wav"
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", str(find(stem)), "-ar", "44100", "-c:a", "pcm_s16le", str(dst)], check=True)
    with wave.open(str(dst)) as w:
        ms = round(1000 * w.getnframes() / w.getframerate())
        assert w.getsampwidth() == 2, "not 16-bit PCM"
    if not 200 <= ms <= MAX_SECONDS * 1000:
        sys.exit(f"{dst.name}: {ms} ms is outside 0.2 s..{MAX_SECONDS} s")
    entries.append({"id": sid, "title": title, "blurb": blurb, "file": dst.name, "version": VERSION,
                    "sha256": hashlib.sha256(dst.read_bytes()).hexdigest(), "durationMs": ms})
    print(f"{dst.name}: {ms} ms, {dst.stat().st_size} bytes")

(out / "sounds-manifest.json").write_text(json.dumps({"version": VERSION, "sounds": entries}, indent=2) + "\n", encoding="utf-8")
print("wrote sounds-manifest.json")
