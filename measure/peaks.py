#!/usr/bin/env python3
"""Does the engine's headroom keep bass-heavy material from clipping, at every strength?

Synthetic worst-ish case: a full-scale-ish kick pattern over mid-range noise, starting from
silence (so the first hits arrive before the engine has adapted)."""
import sys
import numpy as np
from scipy import signal
import design as d

fs = 48000
rng = np.random.default_rng(3)


def material(kick_peak_db, seconds=8.0, bpm=120, bass_note_db=None):
    n = int(fs * seconds)
    t = np.arange(n) / fs
    x = np.zeros(n)
    period = 60.0 / bpm
    klen = int(0.22 * fs)
    kt = np.arange(klen) / fs
    # kick: pitch drops 120 -> 50 Hz, exponential decay
    f = 50 + 70 * np.exp(-kt / 0.03)
    kick = np.sin(2 * np.pi * np.cumsum(f) / fs) * np.exp(-kt / 0.07)
    kick *= 10 ** (kick_peak_db / 20) / np.max(np.abs(kick))
    start = int(1.0 * fs)                      # one second of silence first
    for s in range(start, n - klen, int(period * fs)):
        x[s:s + klen] += kick
    if bass_note_db is not None:               # sustained sub-bass line as well
        x[start:] += 10 ** (bass_note_db / 20) * np.sin(2 * np.pi * 42 * t[start:])
    mid = signal.sosfilt(signal.butter(2, [300, 4000], btype="band", fs=fs, output="sos"),
                         rng.normal(0, 1, n))
    mid *= 10 ** (-22 / 20) / np.std(mid)
    x[start:] += mid[start:]
    peak = np.max(np.abs(x))
    if peak > 0.999:
        x *= 0.999 / peak
    return x


def over_db(y):
    return 20 * np.log10(np.max(np.abs(y)) + 1e-12)


print("Highest sample peak after processing (dBFS); above 0 would clip. Input peaks at about 0 dBFS.")
print("strength  volume step:  headroom  first second   later      | with a sustained 42 Hz note too")
for strength in (6, 10, 15, 20, 25, 30):
    for idx in (5, 8, 12, 15):
        vg = d.volume_gain_db(idx)
        c = d.config(strength, vg)
        x = material(-1.0)
        y = d.engine(strength, vg).process(x)
        a, b = int(1.0 * fs), int(2.0 * fs)
        x2 = material(-4.0, bass_note_db=-8.0)
        y2 = d.engine(strength, vg).process(x2)
        print("   %2d        %2d        %5.1f dB    %+5.1f       %+5.1f      |   %+5.1f / %+5.1f" % (
            strength, idx, -c["input_gain_db"], over_db(y[a:b]), over_db(y[b:]),
            over_db(y2[a:b]), over_db(y2[b:])))
