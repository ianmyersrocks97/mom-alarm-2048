"""Synthesize the 4 original ADHD alarm sounds (numpy + ffmpeg).

Usage: python tools/gen_sounds.py [--raw app/src/main/res/raw] [--out C:/adhd-work/sounds]
Each sound is mono 44.1 kHz, 4-8 s, silent at both ends (so the loop seam is click-free),
peak-normalized to -1 dBFS. .ogg -> res/raw, .mp3 + .ogg -> out dir (shared with the web lane).
"""
import argparse, os, subprocess, tempfile, wave
import numpy as np

SR = 44100
PEAK = 10 ** (-1 / 20)  # -1 dBFS
rng = np.random.default_rng(2048)


def t_(n):
    return np.arange(int(n * SR)) / SR


def env(n, a=0.02, r=0.06):
    """Linear attack/release gate of length n seconds (full level in between)."""
    x = np.ones(int(n * SR))
    ia, ir = int(a * SR), int(r * SR)
    x[:ia] = np.linspace(0, 1, ia)
    x[-ir:] = np.minimum(x[-ir:], np.linspace(1, 0, ir))
    return x


def saw_stack(freqs, n, detune=0.004, harmonics=14, vib=0.0, vib_hz=5.5):
    """Band-limited sawtooth-ish tones summed (horn body)."""
    t = t_(n)
    out = np.zeros_like(t)
    for f in freqs:
        for d in (1 - detune, 1 + detune):
            ph = 2 * np.pi * f * d * t
            if vib:
                ph = ph + vib * np.sin(2 * np.pi * vib_hz * t)
            for h in range(1, harmonics + 1):
                if f * d * h > 9000:
                    break
                out += np.sin(h * ph + h) / h ** 0.8
    return out


def lowpass(x, fc):
    """One-pole smoothing via FFT brickwall-ish (offline, fine for 8 s)."""
    X = np.fft.rfft(x)
    f = np.fft.rfftfreq(len(x), 1 / SR)
    X *= 1 / (1 + (f / fc) ** 4)
    return np.fft.irfft(X, len(x))


def place(parts, total):
    """parts = [(start_s, signal)] -> one buffer of `total` seconds."""
    buf = np.zeros(int(total * SR))
    for s, sig in parts:
        i = int(s * SR)
        buf[i:i + len(sig)] += sig[: len(buf) - i]
    return buf


def air_horn():
    # bright, buzzy, slightly sharp: three blasts (short, short, long), pitch sag at the tail
    def blast(n):
        t = t_(n)
        sag = 1 - 0.015 * np.clip((t - (n - 0.25)) / 0.25, 0, 1)  # pitch droop on release
        base = saw_stack([466, 622], n, detune=0.006, harmonics=18)
        buzz = np.sign(np.sin(2 * np.pi * 466 * sag * t)) * 0.25  # raspy square layer
        x = lowpass(base + buzz * 3, 5200) * env(n, 0.012, 0.09)
        return x * (1 + 0.05 * np.sin(2 * np.pi * 31 * t))  # throat flutter
    return place([(0.15, blast(0.9)), (1.25, blast(0.9)), (2.35, blast(2.6))], 5.6)


def train_horn():
    # five-chime-style minor-ish chord, slow swell, two long blasts, low rumble
    def blast(n):
        x = saw_stack([196, 247, 294, 370], n, detune=0.002, harmonics=10, vib=0.0015)
        x = lowpass(x, 2400)
        sw = np.minimum(1, t_(n) / 0.25)  # slow swell
        return x * sw * env(n, 0.005, 0.18)
    return place([(0.2, blast(2.6)), (3.3, blast(3.5))], 7.4)


def industrial_buzzer():
    # 100 Hz raspy square pulsing on/off at ~2.5 Hz, plus a cutting 1 kHz overtone
    n = 6.0
    t = t_(n)
    sq = np.sign(np.sin(2 * np.pi * 100 * t))
    body = lowpass(sq, 2800) + 0.45 * np.sign(np.sin(2 * np.pi * 1000 * t + 0.4)) * 0.4
    gate = (np.sin(2 * np.pi * 2.5 * t) > -0.2).astype(float)
    k = int(0.004 * SR)  # 4 ms smoothing so gate edges do not click
    gate = np.convolve(gate, np.ones(k) / k, mode="same")
    x = body * gate
    x[: int(0.1 * SR)] *= np.linspace(0, 1, int(0.1 * SR))
    x[-int(0.2 * SR):] *= np.linspace(1, 0, int(0.2 * SR))
    return x


def crash_alarm():
    # noise-burst "crash" + two-tone panic siren (880/660 Hz, 6 Hz warble) per cycle, x2
    def cycle():
        n = 3.0
        t = t_(n)
        noise = lowpass(rng.standard_normal(len(t)), 7000)
        crash = noise * np.exp(-t * 7) * 2.2 * (t < 0.9)
        # a cracked-metal ping layer under the crash
        ping = sum(np.sin(2 * np.pi * f * t) * np.exp(-t * 9) for f in (1370, 2210, 3170)) * 0.5
        tone = np.where(np.sin(2 * np.pi * 3 * t) > 0, 880.0, 660.0)
        ph = 2 * np.pi * np.cumsum(tone) / SR
        sir = (np.sin(ph) + 0.5 * np.sin(2 * ph) + 0.3 * np.sin(3 * ph)) * (t > 0.12)
        sir = sir * np.minimum(1, (t - 0.12).clip(0) / 0.02) * 0.55
        return (crash + ping + sir) * env(n, 0.002, 0.25)
    return place([(0.1, cycle()), (3.1, cycle())], 6.4)


SOUNDS = {
    "adhd_air_horn": air_horn,
    "adhd_train_horn": train_horn,
    "adhd_industrial_buzzer": industrial_buzzer,
    "adhd_crash_alarm": crash_alarm,
}


# hard-edged square waves overshoot after lossy encode, so they get extra headroom (dB)
HEADROOM = {"adhd_industrial_buzzer": 1.0}


def normalize(x, extra_db=0.0):
    x = x - x.mean()
    return x * (PEAK * 10 ** (-extra_db / 20) / np.abs(x).max())


def write_wav(path, x):
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes((np.round(x * 32767)).astype("<i2").tobytes())


def ff(*a):
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", *a], check=True)


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw", default=os.path.join(here, "..", "app", "src", "main", "res", "raw"))
    ap.add_argument("--out", default="C:/adhd-work/sounds")
    a = ap.parse_args()
    os.makedirs(a.raw, exist_ok=True); os.makedirs(a.out, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        for name, fn in SOUNDS.items():
            x = normalize(fn(), HEADROOM.get(name, 0.0))
            wav = os.path.join(tmp, name + ".wav")
            write_wav(wav, x)
            ff("-i", wav, "-c:a", "libvorbis", "-q:a", "5", os.path.join(a.raw, name + ".ogg"))
            ff("-i", wav, "-c:a", "libvorbis", "-q:a", "5", os.path.join(a.out, name + ".ogg"))
            ff("-i", wav, "-c:a", "libmp3lame", "-q:a", "3", os.path.join(a.out, name + ".mp3"))
            print(f"{name}: {len(x)/SR:.2f}s peak={20*np.log10(np.abs(x).max()):.2f} dBFS")


if __name__ == "__main__":
    main()
