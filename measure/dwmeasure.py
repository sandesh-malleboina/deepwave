#!/usr/bin/env python3
"""Analysis of DeepWave measurement recordings.

A recording is the phone's microphone capturing one playback of a test sequence (the grammar is
in the app's TestPlayer / Measurer). Two recordings of the same sequence, made with the earbud
in the same position, are compared: everything that is the same in both (earbud response,
microphone, coupling) cancels, and what is left is what the processing under test did.

  dwmeasure.py analyze REF.wav TEST.wav --out DIR [--label NAME]
  dwmeasure.py selftest
"""
import argparse
import json
import os
import sys

import numpy as np
from scipy import signal
from scipy.io import wavfile

RATE = 48000
LEAD = 0.7          # silence the app plays before the sequence
VOL_GAP = 1.2       # silence the app plays around a volume change

SEQ_FULL = (
    "v:55;t:1000:0.3:-20;s:0.4;"
    "w:20:2000:6:-36;s:0.3;w:20:2000:6:-24;s:0.3;w:20:2000:6:-12;s:0.3;"
    "t:50:0.7:-42;t:50:0.7:-36;t:50:0.7:-30;t:50:0.7:-24;t:50:0.7:-18;t:50:0.7:-12;t:50:0.7:-6;s:0.3;"
    "t:100:0.7:-42;t:100:0.7:-36;t:100:0.7:-30;t:100:0.7:-24;t:100:0.7:-18;t:100:0.7:-12;t:100:0.7:-6;s:0.3;"
    "t:60:1.5:-36;t:60:1.5:-12;t:60:1.5:-36;s:0.3;"
    "m:60:1000:1.5:-36:-30;m:60:1000:1.5:-10:-30;m:60:1000:1.5:-36:-30;s:0.3;"
    "v:85;t:1000:0.3:-20;s:0.4;"
    "w:20:2000:6:-36;s:0.3;w:20:2000:6:-18;s:0.3;"
    "t:50:0.7:-36;t:50:0.7:-24;t:50:0.7:-12;s:0.3"
)


SEQ_TUNE = (
    "v:55;t:1000:0.3:-20;s:0.4;w:20:2000:6:-36;s:0.3;w:20:2000:6:-12;s:0.3;"
    "t:50:0.7:-42;t:50:0.7:-30;t:50:0.7:-18;t:50:0.7:-6;s:0.3;"
    "t:60:1.5:-36;t:60:1.5:-12;t:60:1.5:-36;s:0.3"
)
SEQS = {"full": SEQ_FULL, "tune": SEQ_TUNE}


# ---------------------------------------------------------------- sequence

def parse(seq):
    """Segments with start time (s) on the playback timeline, and the volume part they are in."""
    out = []
    t = LEAD
    part = -1
    vol = None
    for raw in seq.split(";"):
        s = raw.strip()
        if not s:
            continue
        f = s.split(":")
        k = f[0]
        if k == "v":
            part += 1
            vol = float(f[1])
            t += VOL_GAP
            continue
        if k == "s":
            d = float(f[1])
            seg = dict(kind="s", dur=d)
        elif k == "t":
            seg = dict(kind="t", hz=float(f[1]), dur=float(f[2]), db=float(f[3]))
        elif k == "w":
            seg = dict(kind="w", f0=float(f[1]), f1=float(f[2]), dur=float(f[3]), db=float(f[4]))
        elif k == "m":
            seg = dict(kind="m", ha=float(f[1]), hb=float(f[2]), dur=float(f[3]),
                       dba=float(f[4]), dbb=float(f[5]))
        else:
            raise ValueError(s)
        seg.update(start=t, part=max(part, 0), vol=vol)
        out.append(seg)
        t += seg["dur"]
    return out


def fade(o):
    n = min(RATE // 200, len(o) // 2)
    if n > 0:
        g = np.arange(n) / n
        o[:n] *= g
        o[-n:] *= g[::-1]
    return o


def render_segment(seg):
    n = int(seg["dur"] * RATE)
    i = np.arange(n)
    if seg["kind"] == "s":
        return np.zeros(n)
    if seg["kind"] == "t":
        return fade(10 ** (seg["db"] / 20) * np.sin(2 * np.pi * seg["hz"] * i / RATE))
    if seg["kind"] == "w":
        k = np.log(seg["f1"] / seg["f0"])
        t = i / RATE
        ph = 2 * np.pi * seg["f0"] * seg["dur"] / k * (np.exp(t / seg["dur"] * k) - 1)
        return fade(10 ** (seg["db"] / 20) * np.sin(ph))
    if seg["kind"] == "m":
        return fade(10 ** (seg["dba"] / 20) * np.sin(2 * np.pi * seg["ha"] * i / RATE)
                    + 10 ** (seg["dbb"] / 20) * np.sin(2 * np.pi * seg["hb"] * i / RATE))
    raise ValueError(seg)


def render(seq):
    segs = parse(seq)
    total = int((segs[-1]["start"] + segs[-1]["dur"] + 0.8) * RATE)
    x = np.zeros(total)
    for s in segs:
        a = int(round(s["start"] * RATE))
        y = render_segment(s)
        x[a:a + len(y)] = y
    return x


# ---------------------------------------------------------------- measurement primitives

def load(path):
    rate, d = wavfile.read(path)
    if d.ndim > 1:
        d = d[:, 0]
    d = d.astype(np.float64) / (32768.0 if d.dtype == np.int16 else 1.0)
    if rate != RATE:
        d = signal.resample_poly(d, RATE, rate)
    return d


def find_markers(x, expected):
    """Onset times (s) of the 1 kHz marker bursts.

    expected: playback-timeline start of each marker. Sweeps also pass through 1 kHz, so a
    burst only counts when it sits where a marker is due.
    """
    sos = signal.butter(4, [900, 1100], btype="band", fs=RATE, output="sos")
    env = np.abs(signal.hilbert(signal.sosfiltfilt(sos, x)))
    win = int(0.02 * RATE)
    env = np.convolve(env, np.ones(win) / win, mode="same")
    found = []
    latency = None
    for k, exp in enumerate(expected):
        if latency is None:
            lo, hi = exp - 0.2, exp + 2.5
        else:
            lo, hi = exp + latency - 0.8, exp + latency + 1.2
        a, b = max(int(lo * RATE), 0), min(int(hi * RATE), len(env))
        if b - a < RATE // 10:
            break
        seg = env[a:b]
        thr = 0.5 * np.max(seg)
        above = seg > thr
        best = None
        i = 0
        while i < len(above):
            if above[i]:
                j = i
                while j < len(above) and above[j]:
                    j += 1
                if int(0.15 * RATE) <= j - i <= int(0.45 * RATE) and best is None:
                    best = (a + i) / RATE
                i = j
            else:
                i += 1
        if best is None:
            break
        # the half-height crossing of a 5 ms fade sits a few ms after the true start
        found.append(best)
        latency = best - exp
    return found


def tone_levels(x, hz, harmonics=5):
    """Amplitude (dB re full scale sine) of the fundamental and harmonics by least squares."""
    n = len(x)
    t = np.arange(n) / RATE
    w = np.hanning(n)
    out = []
    for h in range(1, harmonics + 1):
        f = hz * h
        if f > RATE / 2 - 100:
            out.append(-200.0)
            continue
        c = np.sum(x * w * np.exp(-2j * np.pi * f * t)) / np.sum(w) * 2
        out.append(20 * np.log10(abs(c) + 1e-12))
    return out


def sweep_response(x, seg, t_start):
    """Deconvolve one sweep: returns freqs, magnitude dB of the linear part, and of H2, H3."""
    ref = render_segment(seg)
    pad = int(0.6 * RATE)
    a = int(round(t_start * RATE)) - pad // 2
    b = a + len(ref) + pad
    a0 = max(a, 0)
    y = np.zeros(b - a)
    seg_x = x[a0:min(b, len(x))]
    y[a0 - a:a0 - a + len(seg_x)] = seg_x
    n = 1 << int(np.ceil(np.log2(len(y) + len(ref))))
    X = np.fft.rfft(ref, n)
    Y = np.fft.rfft(y, n)
    eps = 1e-3 * np.max(np.abs(X)) ** 2
    ir = np.fft.irfft(Y * np.conj(X) / (np.abs(X) ** 2 + eps), n)
    # the main arrival sits near pad/2
    lo, hi = 0, pad
    peak = lo + int(np.argmax(np.abs(ir[lo:hi])))
    k = np.log(seg["f1"] / seg["f0"])
    res = {}
    for order in (1, 2, 3):
        shift = int(round(seg["dur"] * np.log(order) / k * RATE))
        centre = peak - shift
        pre, post = int(0.03 * RATE), int(0.30 * RATE)
        idx = (np.arange(centre - pre, centre + post)) % n
        w = np.ones(pre + post)
        r = int(0.02 * RATE)
        w[:r] = np.hanning(2 * r)[:r]
        tail = int(0.15 * RATE)
        w[-tail:] = np.hanning(2 * tail)[tail:]
        h = ir[idx] * w
        nf = 1 << 16
        H = np.fft.rfft(h, nf)
        res[order] = 20 * np.log10(np.abs(H) + 1e-12)
    freqs = np.fft.rfftfreq(1 << 16, 1 / RATE)
    return freqs, res[1], res[2], res[3]


def smooth_log(freqs, db, centres, frac=6):
    """Fractional-octave smoothing, sampled at the given centre frequencies."""
    out = []
    p = 10 ** (db / 10)
    for c in centres:
        lo, hi = c * 2 ** (-0.5 / frac), c * 2 ** (0.5 / frac)
        m = (freqs >= lo) & (freqs <= hi)
        if not np.any(m):
            m = np.argmin(np.abs(freqs - c))
            out.append(float(db[m]))
        else:
            out.append(float(10 * np.log10(np.mean(p[m]))))
    return np.array(out)


def envelope(x, hz, bw=12.0):
    """Amplitude (linear) of the component at hz over time."""
    t = np.arange(len(x)) / RATE
    z = x * np.exp(-2j * np.pi * hz * t)
    sos = signal.butter(4, bw, fs=RATE, output="sos")
    return 2 * np.abs(signal.sosfiltfilt(sos, z.real) + 1j * signal.sosfiltfilt(sos, z.imag))


CENTRES = np.array([20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630,
                    800, 1000, 1250, 1600])


def measure(x, seq=SEQ_FULL):
    """All raw numbers from one recording."""
    segs = parse(seq)
    parts = max(s["part"] for s in segs) + 1
    first = {}
    for s in segs:
        if s["kind"] == "t" and s["hz"] == 1000 and s["part"] not in first:
            first[s["part"]] = s["start"]
    marks = find_markers(x, [first[p] for p in range(parts)])
    if len(marks) < parts:
        raise RuntimeError("found %d of %d markers" % (len(marks), parts))
    lat = {p: marks[p] - first[p] for p in range(parts)}
    res = dict(latency=lat, sweeps=[], tones=[], steps=[], twotone=[], noise_db=None)
    quiet = x[int(0.1 * RATE):int(0.5 * RATE)]
    res["noise_db"] = float(20 * np.log10(np.sqrt(np.mean(quiet ** 2)) + 1e-12))
    res["peak_db"] = float(20 * np.log10(np.max(np.abs(x)) + 1e-12))
    prev = None
    for s in segs:
        t0 = s["start"] + lat[s["part"]]
        if s["kind"] == "w":
            f, h1, h2, h3 = sweep_response(x, s, t0)
            res["sweeps"].append(dict(vol=s["vol"], db=s["db"],
                                      h1=smooth_log(f, h1, CENTRES).tolist(),
                                      h2=smooth_log(f, h2, CENTRES).tolist(),
                                      h3=smooth_log(f, h3, CENTRES).tolist()))
        elif s["kind"] == "t" and s["hz"] != 1000:
            a = int((t0 + 0.2 * s["dur"]) * RATE)
            b = int((t0 + 0.9 * s["dur"]) * RATE)
            lv = tone_levels(x[a:b], s["hz"])
            entry = dict(vol=s["vol"], hz=s["hz"], db=s["db"], dur=s["dur"], levels=lv)
            if s["dur"] >= 1.4:
                a = int((t0 - 0.1) * RATE)
                b = int((t0 + s["dur"] + 0.1) * RATE)
                env = envelope(x[max(a, 0):b], s["hz"])
                step = RATE // 100
                entry["env_db"] = (20 * np.log10(env[::step] + 1e-9)).tolist()
                res["steps"].append(entry)
            else:
                res["tones"].append(entry)
        elif s["kind"] == "m":
            a = int((t0 + 0.2 * s["dur"]) * RATE)
            b = int((t0 + 0.9 * s["dur"]) * RATE)
            la = tone_levels(x[a:b], s["ha"], 1)[0]
            lb = tone_levels(x[a:b], s["hb"], 1)[0]
            res["twotone"].append(dict(vol=s["vol"], ha=s["ha"], hb=s["hb"], dba=s["dba"],
                                       dbb=s["dbb"], la=la, lb=lb))
        prev = s
    return res


def compare(ref, test):
    """Differences test minus ref, in dB."""
    out = dict(sweeps=[], tones=[], steps=[], twotone=[])
    for a, b in zip(ref["sweeps"], test["sweeps"]):
        out["sweeps"].append(dict(
            vol=a["vol"], db=a["db"],
            gain=(np.array(b["h1"]) - np.array(a["h1"])).tolist(),
            h2_ref=(np.array(a["h2"]) - np.array(a["h1"])).tolist(),
            h2_test=(np.array(b["h2"]) - np.array(b["h1"])).tolist(),
            h3_ref=(np.array(a["h3"]) - np.array(a["h1"])).tolist(),
            h3_test=(np.array(b["h3"]) - np.array(b["h1"])).tolist()))
    for a, b in zip(ref["tones"], test["tones"]):
        out["tones"].append(dict(
            vol=a["vol"], hz=a["hz"], db=a["db"],
            gain=b["levels"][0] - a["levels"][0],
            h2_ref=a["levels"][1] - a["levels"][0], h2_test=b["levels"][1] - b["levels"][0],
            h3_ref=a["levels"][2] - a["levels"][0], h3_test=b["levels"][2] - b["levels"][0],
            snr_ref=a["levels"][0] - ref["noise_db"]))
    for a, b in zip(ref["steps"], test["steps"]):
        n = min(len(a["env_db"]), len(b["env_db"]))
        out["steps"].append(dict(vol=a["vol"], hz=a["hz"], db=a["db"],
                                 gain_t=(np.array(b["env_db"][:n]) - np.array(a["env_db"][:n])).tolist()))
    for a, b in zip(ref["twotone"], test["twotone"]):
        out["twotone"].append(dict(vol=a["vol"], dba=a["dba"],
                                   bass_gain=b["la"] - a["la"], mid_gain=b["lb"] - a["lb"]))
    return out


def report(cmp, label="test"):
    lines = []
    lines.append("== %s minus reference ==" % label)
    lines.append("Sweep gain (dB) by frequency, one row per playback level:")
    lines.append("  vol  level | " + " ".join("%5g" % c for c in CENTRES[:14]))
    for s in cmp["sweeps"]:
        lines.append("  %3g%% %4gdB | " % (s["vol"], s["db"]) + " ".join("%5.1f" % g for g in s["gain"][:14]))
    lines.append("Second harmonic relative to fundamental (dB), reference -> test, sweep at the loudest level per volume:")
    for s in cmp["sweeps"]:
        lines.append("  %3g%% %4gdB | " % (s["vol"], s["db"]) + " ".join(
            "%4.0f>%-4.0f" % (a, b) for a, b in zip(s["h2_ref"][2:9], s["h2_test"][2:9]))
            + "   (31.5..125 Hz)")
    lines.append("Steady tones: gain by input level (and 2nd/3rd harmonic, reference -> test):")
    for t in cmp["tones"]:
        lines.append("  %3g%% %4g Hz %4g dBFS: gain %+5.1f dB   H2 %4.0f>%-4.0f H3 %4.0f>%-4.0f  (ref SNR %3.0f dB)" % (
            t["vol"], t["hz"], t["db"], t["gain"], t["h2_ref"], t["h2_test"], t["h3_ref"],
            t["h3_test"], t["snr_ref"]))
    lines.append("Level jumps at 60 Hz: gain over time (dB), sampled every 100 ms:")
    for s in cmp["steps"]:
        g = s["gain_t"][10:-10:10]
        lines.append("  %3g%% %4g dBFS: " % (s["vol"], s["db"]) + " ".join("%+5.1f" % v for v in g))
    lines.append("60 Hz + 1 kHz together: does loud bass change the 1 kHz tone?")
    for t in cmp["twotone"]:
        lines.append("  %3g%% bass at %4g dBFS: bass %+5.1f dB, 1 kHz %+5.1f dB" % (
            t["vol"], t["dba"], t["bass_gain"], t["mid_gain"]))
    return "\n".join(lines)


def plot(cmp, path, label):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    fig, ax = plt.subplots(1, 2, figsize=(13, 4.6))
    for s in cmp["sweeps"]:
        ax[0].semilogx(CENTRES, s["gain"], marker="o", ms=3,
                       label="vol %g%%, %g dBFS" % (s["vol"], s["db"]))
    ax[0].set_xlim(20, 1600)
    ax[0].set_xlabel("Hz")
    ax[0].set_ylabel("gain, dB")
    ax[0].set_title("%s: gain by frequency" % label)
    ax[0].grid(True, which="both", alpha=0.3)
    ax[0].legend(fontsize=8)
    for hz in sorted({t["hz"] for t in cmp["tones"]}):
        for vol in sorted({t["vol"] for t in cmp["tones"]}):
            pts = [(t["db"], t["gain"]) for t in cmp["tones"] if t["hz"] == hz and t["vol"] == vol]
            if pts:
                ax[1].plot(*zip(*pts), marker="o", ms=3, label="%g Hz, vol %g%%" % (hz, vol))
    ax[1].set_xlabel("playback level, dBFS")
    ax[1].set_ylabel("gain, dB")
    ax[1].set_title("%s: gain by level" % label)
    ax[1].grid(True, alpha=0.3)
    ax[1].legend(fontsize=8)
    fig.tight_layout()
    fig.savefig(path, dpi=110)
    plt.close(fig)


# ---------------------------------------------------------------- self-test

def _dynamic_bass(x, gain_db=8.0, zero_db=-9.0, fc=110.0):
    """A stand-in processor: bass boost that fades out as the bass band level rises."""
    sos = signal.butter(2, fc, fs=RATE, output="sos")
    low = signal.sosfilt(sos, x)
    env = np.abs(signal.hilbert(low))
    sm = signal.sosfiltfilt(signal.butter(2, 8, fs=RATE, output="sos"), env)
    lvl = 20 * np.log10(np.maximum(sm, 1e-6))
    g = np.clip((zero_db - lvl) / 2.0, 0, gain_db)   # ratio 2 above the knee
    return x + low * (10 ** (g / 20) - 1)


def selftest():
    rng = np.random.default_rng(1)
    x = render(SEQ_FULL)
    # second half plays at a higher volume
    segs = parse(SEQ_FULL)
    part2 = int((min(s["start"] for s in segs if s["part"] == 1) - 0.5) * RATE)
    volgain = np.ones(len(x))
    volgain[part2:] = 10 ** (6 / 20)

    def chain(y):
        y = y * volgain * 0.25
        leak = signal.butter(2, 70, btype="high", fs=RATE, output="sos")   # leaky coupling
        y = signal.sosfilt(leak, y)
        y = np.concatenate([np.zeros(int(0.23 * RATE)), y])                # latency
        return y + rng.normal(0, 10 ** (-70 / 20), len(y))

    ref = measure(chain(x))
    test = measure(chain(_dynamic_bass(x)))
    cmp = compare(ref, test)
    print(report(cmp, "selftest"))
    lat = ref["latency"]
    assert abs(lat[0] - 0.23) < 0.02 and abs(lat[1] - 0.23) < 0.02, lat
    by = {(t["hz"], t["db"], t["vol"]): t["gain"] for t in cmp["tones"]}
    assert by[(50.0, -42.0, 55.0)] > 6.5, by
    assert abs(by[(50.0, -6.0, 55.0)]) < 1.5, by
    assert by[(50.0, -42.0, 55.0)] > by[(50.0, -18.0, 55.0)] > by[(50.0, -6.0, 55.0)] - 0.5
    quiet = cmp["sweeps"][0]
    i50, i1k = list(CENTRES).index(50), list(CENTRES).index(1000)
    assert quiet["gain"][i50] > 6 and abs(quiet["gain"][i1k]) < 0.6, quiet["gain"]
    print("\nselftest passed")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("analyze")
    a.add_argument("ref")
    a.add_argument("test")
    a.add_argument("--out", required=True)
    a.add_argument("--label", default=None)
    a.add_argument("--seq", default=SEQ_FULL)
    sub.add_parser("selftest")
    args = ap.parse_args()
    if args.cmd == "selftest":
        selftest()
        return
    label = args.label or os.path.splitext(os.path.basename(args.test))[0]
    seq = SEQS.get(args.seq, args.seq)
    ref = measure(load(args.ref), seq)
    test = measure(load(args.test), seq)
    cmp = compare(ref, test)
    os.makedirs(args.out, exist_ok=True)
    with open(os.path.join(args.out, label + ".json"), "w") as f:
        json.dump(dict(ref=ref, test=test, cmp=cmp, centres=CENTRES.tolist()), f)
    txt = report(cmp, label)
    txt += "\nreference: peak %.1f dB, noise %.1f dB, latency %s" % (
        ref["peak_db"], ref["noise_db"], {k: round(v, 3) for k, v in ref["latency"].items()})
    txt += "\ntest:      peak %.1f dB, noise %.1f dB, latency %s" % (
        test["peak_db"], test["noise_db"], {k: round(v, 3) for k, v in test["latency"].items()})
    with open(os.path.join(args.out, label + ".txt"), "w") as f:
        f.write(txt + "\n")
    plot(cmp, os.path.join(args.out, label + ".png"), label)
    print(txt)


if __name__ == "__main__":
    main()
