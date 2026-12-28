#!/bin/bash
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$(ls "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)
PRELOAD=${1:-$HERE/../exploit/preload.so}
OUT=$HERE/out
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/stage/lib/arm64-v8a"
if [ ! -f "$HERE/debug.keystore" ]; then
  keytool -genkeypair -keystore "$HERE/debug.keystore" -storepass android -keypass android \
    -alias androiddebugkey -dname "CN=ghost" -keyalg RSA -validity 10000 >/dev/null 2>&1
fi
"$BT/aapt2" link -o "$OUT/base.apk" --manifest "$HERE/AndroidManifest.xml" -I "$JAR" --min-sdk-version 25 --target-sdk-version 25
javac -source 8 -target 8 -bootclasspath "$JAR" -d "$OUT/classes" $(find "$HERE/src" -name '*.java') 2>&1 | grep -v warning || true
"$BT/d8" --min-api 25 --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')
cp "$OUT/base.apk" "$OUT/unsigned.apk"
cp "$OUT/classes.dex" "$OUT/stage/classes.dex"
cp "$PRELOAD" "$OUT/stage/lib/arm64-v8a/libpreload.so"
( cd "$OUT/stage" && zip -q ../unsigned.apk classes.dex lib/arm64-v8a/libpreload.so )
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$HERE/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --out "$HERE/ghostboot.apk" "$OUT/aligned.apk"
echo "built $HERE/ghostboot.apk"
