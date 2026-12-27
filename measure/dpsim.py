#!/usr/bin/env python3
"""Offline copy of Android's DynamicsProcessing effect (frequency-domain variant).

Written from the AOSP source (frameworks/av media/libeffects/dynamicsproc/dsp/DPFrequency.cpp,
saved under ../ref/aosp): sqrt-Hann analysis and synthesis windows with 50 % overlap, per-bin
EQ factors, per-band compressor driven by the band's RMS, then a full-band RMS limiter.
Used to design DeepWave's settings before they are tried on the phone.
"""
import numpy as np


def db2lin(d):
    return 10 ** (d / 20.0)


class DP:
    def __init__(self, fs=48000, frame_ms=10.0, pre_eq=None, mbc=None, post_eq=None,
                 limiter=None, input_gain_db=0.0):
        """pre_eq / post_eq: list of (cutoff_hz, gain_db).
        mbc: list of dicts cutoff, attack_ms, release_ms, ratio, threshold, knee, pre_gain,
        post_gain (noise gate / expander left at their neutral defaults).
        limiter: dict attack_ms, release_ms, ratio, threshold, post_gain, or None."""
        block = int(frame_ms * fs / 1000.0)
        if block < 8:
            block = 8
        elif block & (block - 1):
            block = 1 << block.bit_length()
        self.fs, self.n, self.hop = fs, block, block // 2
        i = np.arange(block)
        hann = 0.5 * (1.0 - np.cos(2 * np.pi * i / (block - 1)))
        self.win = np.sqrt(hann)
        self.wrms = max(np.sqrt(np.mean(self.win ** 2)), 1e-6)
        self.bps = fs / self.hop
        half = block // 2          # bins 0 .. n/2-1 are processed
        self.half = half
        self.pre = np.full(half, db2lin(input_gain_db))
        if pre_eq:
            self.pre = self._eq_vector(pre_eq) * db2lin(input_gain_db)
        self.post = self._eq_vector(post_eq) if post_eq else None
        self.mbc = []
        nxt = 0
        for b in (mbc or []):
            stop = int(0.5 + b["cutoff"] * block / fs)
            self.mbc.append(dict(b, start=nxt, stop=min(stop, half - 1), env=0.0))
            nxt = stop + 1
        self.lim = dict(limiter, env=0.0) if limiter else None

    def _eq_vector(self, bands):
        v = np.ones(self.half)
        nxt = 0
        for cutoff, gain in bands:
            stop = int(0.5 + cutoff * self.n / self.fs)
            v[nxt:min(stop, self.half - 1) + 1] = db2lin(gain)
            nxt = stop + 1
        return v

    def bin_hz(self):
        return self.fs / self.n

    def process(self, x, trace=None):
        n, hop = self.n, self.hop
        pad = np.concatenate([np.zeros(hop), x, np.zeros(n)])
        out = np.zeros(len(pad) + n)
        for pos in range(0, len(pad) - n, hop):
            X = np.fft.rfft(pad[pos:pos + n] * self.win)
            X[:self.half] *= self.pre
            for b in self.mbc:
                seg = X[b["start"]:b["stop"] + 1]
                pg = db2lin(b.get("pre_gain", 0.0))
                e = np.sqrt(np.sum(np.abs(seg) ** 2) * pg * pg * 2) / (n * self.wrms)
                tau = (b["attack_ms"] if e > b["env"] else b["release_ms"]) / 1000.0
                theta = np.exp(-1.0 / (tau * self.bps))
                env = (1 - theta) * e + theta * b["env"]
                b["env"] = env
                env_db = 20 * np.log10(max(env, 1e-6))
                thr, ratio, kh = b["threshold"], b["ratio"], b.get("knee", 0.0) / 2
                new = env_db
                if env_db > thr + kh:
                    new = env_db + (1 / ratio - 1) * (env_db - thr)
                elif kh > 0 and env_db > thr - kh:
                    t = env_db - thr + kh
                    new = env_db + (1 / ratio - 1) * t * t / (kh * 4)
                f = db2lin(new - env_db) * db2lin(b.get("post_gain", 0.0))
                X[b["start"]:b["stop"] + 1] = seg * f
                if trace is not None:
                    trace.setdefault(id(b), []).append(new - env_db)
            if self.post is not None:
                X[:self.half] *= self.post
            if self.lim:
                L = self.lim
                e = np.sqrt(np.sum(np.abs(X[:self.half]) ** 2) * 2) / (n * self.wrms)
                tau = (L["attack_ms"] if e > L["env"] else L["release_ms"]) / 1000.0
                theta = np.exp(-1.0 / (tau * self.bps))
                env = (1 - theta) * e + theta * L["env"]
                L["env"] = env
                env_db = 20 * np.log10(max(env, 1e-9))
                f_db = (1 / L["ratio"] - 1) * (env_db - L["threshold"]) if env_db > L["threshold"] else 0.0
                X[:self.half] *= db2lin(f_db) * db2lin(L.get("post_gain", 0.0))
            out[pos:pos + n] += np.fft.irfft(X, n) * self.win
        # offline the result is returned time-aligned with the input; on the phone the effect
        # adds latency_samples() of delay
        return out[hop:hop + len(x)]

    def latency_samples(self):
        return self.hop


if __name__ == "__main__":
    # identity check: no bands -> output equals input delayed by one hop
    rng = np.random.default_rng(0)
    x = rng.normal(0, 0.1, 48000)
    y = DP(frame_ms=40).process(x)
    err = np.max(np.abs(y[4096:20000] - x[4096:20000]))
    print("block", DP(frame_ms=40).n, "bin Hz %.2f" % DP(frame_ms=40).bin_hz(), "identity error %.2e" % err)
    # level reference: full-scale sine in one band reads -3 dB
    t = np.arange(48000) / 48000
    tr = {}
    dp = DP(frame_ms=40, mbc=[dict(cutoff=200, attack_ms=1, release_ms=1, ratio=2, threshold=-13,
                                    knee=0, pre_gain=10), dict(cutoff=20000, attack_ms=1,
                                    release_ms=1, ratio=1, threshold=0)])
    y = dp.process(10 ** (-12 / 20) * np.sin(2 * np.pi * 50 * t), trace=tr)
    g = 20 * np.log10(np.std(y[24000:40000]) / np.std((10 ** (-12 / 20) * np.sin(2 * np.pi * 50 * t))[24000:40000]))
    print("50 Hz at -12 dBFS, pre-gain 10, thr -13, ratio 2: gain %.2f dB (phone measured about -4)" % g)
