#!/usr/bin/env python3
"""DeepWave engine design, fitted to the BassWave measurements.

The numbers here are the single source of truth; the app's BassEngine.java carries the same
table and formulas. Run it to compare the simulated engine with the measured earbud:

  design.py                 compare with out/bw_max.json (BassWave at "Strong")
  design.py --fit           re-fit the per-bin table first
"""
import json
import sys

import numpy as np

import dpsim
import dwmeasure as m

# BassWave "Strong" minus off, quiet playback: gain by frequency (dB). From the recordings.
SHELF_POINTS = [(20, 10.0), (31.5, 10.0), (40, 9.3), (50, 8.2), (63, 6.4), (80, 4.6),
                (100, 3.5), (125, 2.3), (160, 1.3), (200, 0.3), (230, 0.0)]

FRAME_MS = 80.0             # 4096-sample blocks at 48 kHz: 11.7 Hz per bin, 43 ms delay
BAND_EDGES = [41.0, 64.5, 88.0, 135.0, 205.0]    # compressor bands across the shelf
BAND_REF_HZ = [31.5, 50.0, 75.0, 105.0, 160.0]   # frequency whose boost stands for the band
# dB of boost given up per dB of level, at strength 10, for a band boosted like 50 Hz (8.2 dB).
# Every band gives up the same fraction of its own boost, so the shelf keeps its shape.
SLOPE_AT_50HZ = 0.250
KNEE_DB = 8.0
# Level (dBFS peak, as heard at maximum volume) above which the boost starts to shrink.
ONSET_ABS_DB = -47.0
# The engine smooths the linear envelope, the earbud something closer to dB, so these are not
# the earbud's own time constants: they are the values that reproduce its measured step response.
ATTACK_MS = 900.0
RELEASE_MS = 380.0

# What the engine is given per FFT bin (11.72 Hz grid) so that, after the analysis window has
# smeared it, the response matches SHELF_POINTS. Produced by fit_shelf() (static error: worst
# 0.33 dB at 48 kHz, 0.40 dB at 44.1 kHz) and copied into the app's BassEngine.TABLE_DB.
_TABLE_DB = [10.51, 10.08, 9.48, 8.53, 7.10, 5.62, 4.51, 3.77, 3.21, 2.68, 2.19, 1.81, 1.50,
             1.19, 0.89, 0.60, 0.36, 0.18, 0.08, 0.01, 0.0, 0.0, 0.0]
ENGINE_POINTS = [(j * 11.71875, g) for j, g in enumerate(_TABLE_DB)]
VOL_DB_PER_STEP = 2.6       # measured on the Buds 3 between 55 % and 85 % volume
HEADROOM_EXTRA_DB = 3.5      # per 10 of strength, on top of the steady-state need (peaks.py)
HEADROOM_EXTRA_FAR_DB = 2.0  # further allowance per 10 of strength above 10
# Strengths above 10 go beyond anything BassWave offers: the same curves multiplied up.
MAX_STRENGTH = 30.0
MAX_SLOPE = 0.9             # a band never gives up more than this per dB (ratio 10)
LIMITER = dict(attack_ms=1.0, release_ms=100.0, ratio=10.0, threshold=-3.5, post_gain=0.0)


def time_constants(k):
    """Above BassWave's range the engine reacts faster and recovers slower, in proportion, so
    that the extra boost does not overshoot more between bass notes than it does at 10."""
    if k <= 1.0:
        return ATTACK_MS, RELEASE_MS
    return ATTACK_MS / k, RELEASE_MS * k


def shelf_db(hz):
    f = [p[0] for p in SHELF_POINTS]
    g = [p[1] for p in SHELF_POINTS]
    return float(np.interp(np.log(max(hz, f[0])), np.log(f), g))


def engine_db(hz):
    """Per-bin gain handed to the engine (linear interpolation over frequency)."""
    pts = ENGINE_POINTS if ENGINE_POINTS is not None else [(0.0, SHELF_POINTS[0][1])] + SHELF_POINTS
    return float(np.interp(hz, [p[0] for p in pts], [p[1] for p in pts]))


def static_response(freqs, strength=10.0, fs=48000):
    """Gain of the engine for quiet steady tones (no compression), by frequency."""
    c = config(strength, 0.0, fs)
    out = []
    for f in freqs:
        dp = dpsim.DP(fs=fs, frame_ms=c["frame_ms"], pre_eq=c["pre_eq"])
        n = int(fs * 1.2)
        x = 1e-3 * np.sin(2 * np.pi * f * np.arange(n) / fs)
        y = dp.process(x)
        a, b = int(0.4 * fs), int(1.0 * fs)
        out.append(20 * np.log10(np.std(y[a:b]) / np.std(x[a:b])))
    return np.array(out)


def fit_shelf(rounds=10, fs=48000):
    """Adjust ENGINE_POINTS until the engine's quiet response follows SHELF_POINTS.

    Probed at every half bin, and the correction is smoothed across neighbouring bins, so the
    table stays smooth instead of chasing single frequencies."""
    global ENGINE_POINTS
    binhz = dpsim.DP(fs=fs, frame_ms=FRAME_MS).bin_hz()
    bins = np.array([j * binhz for j in range(int(260 / binhz) + 1)])
    gains = np.array([shelf_db(max(f, 20.0)) for f in bins])
    probe = np.arange(20.0, 262.0, binhz / 2)
    target = np.array([shelf_db(f) for f in probe])
    for _ in range(rounds):
        ENGINE_POINTS = list(zip(bins.tolist(), gains.tolist()))
        err = target - static_response(probe, fs=fs)
        corr = np.array([np.mean(err[np.abs(probe - f) <= 0.75 * binhz])
                         if np.any(np.abs(probe - f) <= 0.75 * binhz) else 0.0 for f in bins])
        corr[bins < 20.0] = corr[bins >= 20.0][0]
        gains = gains + 0.7 * corr
        sm = gains.copy()
        sm[1:-1] = 0.2 * gains[:-2] + 0.6 * gains[1:-1] + 0.2 * gains[2:]
        gains = np.clip(sm, -2.0, 14.0)
        gains[-1] = 0.0
    ENGINE_POINTS = list(zip(bins.tolist(), gains.tolist()))
    err = target - static_response(probe, fs=fs)
    return float(np.max(np.abs(err))), float(np.sqrt(np.mean(err ** 2)))


def volume_gain_db(index, max_index=15):
    """Loudness of a Bluetooth volume step relative to the top step."""
    return -VOL_DB_PER_STEP * (max_index - index)


def config(strength, vol_gain_db, fs=48000, frame_ms=FRAME_MS):
    """DynamicsProcessing settings for a strength 0..10 at a given volume attenuation."""
    k = min(max(strength, 0.0), MAX_STRENGTH) / 10.0
    attack, release = time_constants(k)
    probe = dpsim.DP(fs=fs, frame_ms=frame_ms)
    binhz = probe.bin_hz()
    pre = []
    j = 0
    top = (ENGINE_POINTS[-1][0] if ENGINE_POINTS is not None else SHELF_POINTS[-1][0])
    while j * binhz <= top:
        pre.append(((j + 0.5) * binhz, k * engine_db(j * binhz)))
        j += 1
    pre.append((20000.0, 0.0))
    onset_rms = ONSET_ABS_DB - vol_gain_db - 3.0
    mbc = []
    steady_boost_full_scale = 0.0
    for i, (edge, ref_hz) in enumerate(zip(BAND_EDGES, BAND_REF_HZ)):
        g = k * shelf_db(ref_hz)
        c = min(SLOPE_AT_50HZ * shelf_db(ref_hz) / shelf_db(50.0) * k, MAX_SLOPE)
        ratio = 1.0 / (1.0 - c) if c > 0 else 1.0
        thr = onset_rms + g
        mbc.append(dict(cutoff=edge, attack_ms=attack, release_ms=release, ratio=ratio,
                        threshold=thr, knee=KNEE_DB if c > 0 else 0.0))
        if i == 0:
            over = max(0.0, (0.0 - 3.0 + g) - thr)
            steady_boost_full_scale = max(0.0, g - c * over)
    mbc.append(dict(cutoff=20000.0, attack_ms=attack, release_ms=release, ratio=1.0,
                    threshold=0.0, knee=0.0))
    extra = HEADROOM_EXTRA_DB * k + HEADROOM_EXTRA_FAR_DB * max(0.0, k - 1.0)
    headroom = min(k * shelf_db(31.5), steady_boost_full_scale + extra)
    return dict(frame_ms=frame_ms, pre_eq=pre, mbc=mbc, input_gain_db=-headroom)


def engine(strength, vol_gain_db, fs=48000, headroom=True):
    c = config(strength, vol_gain_db, fs)
    return dpsim.DP(fs=fs, frame_ms=c["frame_ms"], pre_eq=c["pre_eq"], mbc=c["mbc"],
                    limiter=dict(LIMITER) if headroom else None,
                    input_gain_db=c["input_gain_db"] if headroom else 0.0)


def simulate(strength, seq=m.SEQ_FULL):
    """Run the test sequence through the engine, volume part by volume part."""
    x = m.render(seq)
    segs = m.parse(seq)
    ref = m.measure(x, seq)
    vols = sorted({s["vol"] for s in segs})
    merged = None
    for vol in vols:
        idx = round(15 * vol / 100)
        y = engine(strength, volume_gain_db(idx), headroom=False).process(x)
        cmp = m.compare(ref, m.measure(y, seq))
        if merged is None:
            merged = {k: [] for k in cmp}
        for k in cmp:
            merged[k] += [e for e in cmp[k] if e["vol"] == vol]
    return merged


def side_by_side(sim, real, label):
    c = list(m.CENTRES)
    print("== %s: simulated DeepWave vs measured BassWave ==" % label)
    print("Sweeps, gain dB at            " + " ".join("%5g" % f for f in m.CENTRES[1:11]))
    for a, b in zip(sim["sweeps"], real["sweeps"]):
        print("  vol %2g%% %4g dBFS  DeepWave " % (a["vol"], a["db"]) + " ".join("%5.1f" % g for g in a["gain"][1:11]))
        print("                     BassWave " + " ".join("%5.1f" % g for g in b["gain"][1:11]))
    print("Steady tones:")
    err = []
    for a, b in zip(sim["tones"], real["tones"]):
        flag = "" if b["snr_ref"] > 18 else "  (low signal-to-noise in the recording)"
        print("  vol %2g%% %4g Hz %4g dBFS  DeepWave %+5.1f  BassWave %+5.1f%s" % (
            a["vol"], a["hz"], a["db"], a["gain"], b["gain"], flag))
        if b["snr_ref"] > 18:
            err.append(a["gain"] - b["gain"])
    print("  tone error: mean %+.2f dB, worst %.2f dB" % (np.mean(err), np.max(np.abs(err))))
    print("Level jumps at 60 Hz, gain every 100 ms:")
    for a, b in zip(sim["steps"], real["steps"]):
        print("  %4g dBFS DeepWave " % a["db"] + " ".join("%+4.1f" % v for v in a["gain_t"][10:-10:10]))
        print("            BassWave " + " ".join("%+4.1f" % v for v in b["gain_t"][10:-10:10]))


if __name__ == "__main__":
    if "--fit" in sys.argv:
        worst, rms = fit_shelf()
        print("shelf fitted: static error worst %.2f dB, rms %.2f dB (probed every half bin)" % (worst, rms))
        print("_TABLE_DB = [" + ", ".join("%.2f" % p[1] for p in ENGINE_POINTS) + "]")
    real = json.load(open("out/bw_max.json"))["cmp"]
    side_by_side(simulate(10.0), real, "strength 10 vs Strong")
    c = config(10.0, volume_gain_db(8))
    print("\nconfig at strength 10, volume step 8 of 15: input gain %.1f dB" % c["input_gain_db"])
    for b in c["mbc"]:
        print("  band to %7.1f Hz  ratio %.3f  threshold %6.1f dB  knee %.0f" % (
            b["cutoff"], b["ratio"], b["threshold"], b["knee"]))
