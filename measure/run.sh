#!/usr/bin/env bash
# One adb-driven measurement on the taped-earbud rig: play SEQ, record, pull the WAV into rec/.
# usage: run.sh NAME [tune|full|'custom seq'] [rate]
set -u
ADB="$HOME/android-platform-tools/platform-tools/adb -s ${DW_SERIAL:-192.168.0.10:42395}"
name=$1; which=${2:-tune}; rate=${3:-16000}
TUNE='v:55;t:1000:0.3:-20;s:0.4;w:20:2000:6:-36;s:0.3;w:20:2000:6:-12;s:0.3;t:50:0.7:-42;t:50:0.7:-30;t:50:0.7:-18;t:50:0.7:-6;s:0.3;t:60:1.5:-36;t:60:1.5:-12;t:60:1.5:-36;s:0.3'
case "$which" in
  tune) seq=$TUNE;;
  full) seq=$(sed -n 's/^SEQ_FULL_SHELL=//p' "$(dirname "$0")/seq_full.txt");;
  *) seq=$which;;
esac
$ADB logcat -c
$ADB shell "am start -n dev.local.deepwave/.MeasureActivity --es auto '$name' --ei rate $rate --es seq '$seq'" >/dev/null 2>&1
for i in $(seq 1 120); do
  sleep 2
  line=$($ADB logcat -d -s DeepWave:V 2>/dev/null | grep "auto: $name" | tail -1)
  [ -n "$line" ] && break
done
echo "${line:-TIMEOUT waiting for $name}" | sed 's/^.*DeepWave: //'
case "$line" in *" ok "*) ;; *) exit 1;; esac
"$HOME/Projects/basswave/tools/apull.sh" "${DW_SERIAL:-192.168.0.10:42395}" "$(dirname "$0")/rec" "/sdcard/Android/data/dev.local.deepwave/files/measure/$name.wav" | sed 's/ sha256=.*//'
