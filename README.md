# DeepWave

An Android app that reproduces the loudness-dependent bass lift of OnePlus "BassWave" for any output device, using Android's own system-wide audio effect.

## How the effect was found

The OnePlus HeyMelody app only sends a switch and a level to the earbuds; the processing happens inside them. So the effect was measured instead: one earbud taped over the phone's microphone, test tones played at several volumes, recordings analysed.

BassWave turned out to be a bass lift that depends on loudness: about +10 dB at 31 Hz and +8 dB at 50 Hz when quiet, shrinking as the music gets louder, nothing above 200 Hz, and no added distortion.

## What is here

| Folder | Contents |
|---|---|
| `app/` | The app in plain Java (package `dev.local.deepwave`), built by `build.sh` with the Android command-line tools. A background service applies the curve system-wide, with a strength per output device. Strength 1 to 10 covers BassWave's range; 11 to 30 goes beyond it. You need your own debug keystore to sign it. |
| `measure/` | `dpsim.py` is an offline copy of Android's dynamics-processing effect (it matched a measurement on the phone to 0.03 dB), `design.py` fits the curves, `dwmeasure.py` and `peaks.py` analyse recordings, `run.sh` makes one unattended recording over ADB, `dw.sh` controls the app from a PC. |

At 50 Hz, DeepWave at strength 10 against BassWave "Strong": 8.6 against 8.3 dB when quiet, 3.9 against 3.8 dB when loud.

> Addresses, serial numbers, passwords and keys were replaced with placeholders (for example `192.168.0.10`, `QUEST_SERIAL`, `AA:BB:CC:DD:EE:FF`). Put in your own before running anything.
