#!/usr/bin/env bash
# Send a command to the DeepWave engine service, e.g.  dw.sh debug --ef strength 10 --ef frame 40
ADB="$HOME/android-platform-tools/platform-tools/adb -s ${DW_SERIAL:-192.168.0.10:42395}"
cmd=$1; shift
$ADB shell am start-foreground-service -n dev.local.deepwave/.EngineService --es cmd "$cmd" "$@" 2>&1 | grep -v '^Starting service' 
