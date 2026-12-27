#!/usr/bin/env bash
# Builds DeepWave without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# usage: ./build.sh            (output: build/deepwave.apk)
set -euo pipefail
cd "$(dirname "$0")"
T="$HOME/Projects/basswave/tools"
export JAVA_HOME="$T/jdk25"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$T/android-sdk"
BT="$SDK/build-tools/37.0.0"
JAR="$SDK/platforms/android-36/android.jar"
# strictly increasing, one per minute, and above every earlier build
VERSION_CODE=$(( 300000000 + $(date +%s) / 60 - 29972000 ))
VERSION_NAME="0.1.$(date +%m%d%H%M)"

rm -rf build && mkdir -p build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml \
    --min-sdk-version 29 --target-sdk-version 34 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
    --debug-mode --java build/gen -o build/unsigned.apk build/res.zip
javac --release 17 -Xlint:-options -nowarn -cp "$JAR" -d build/classes \
    $(find src build/gen -name '*.java')
"$BT/d8" --min-api 29 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q -j ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
KS="$HOME/Projects/basswave/app/debug.keystore"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias deepwave \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=DeepWave local build" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out build/deepwave.apk build/aligned.apk
"$BT/apksigner" verify build/deepwave.apk
echo "built build/deepwave.apk  version $VERSION_NAME ($VERSION_CODE)  $(stat -c %s build/deepwave.apk) bytes"
