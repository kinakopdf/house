#!/bin/bash
# Build the ハウス APK without Gradle.
# Expects: JDK 17 (JAVA_HOME or ~/workspace/tools/jdk/*) and an Android SDK
# with platform android-34 + build-tools 34.0.0 (ANDROID_SDK_ROOT or
# ~/workspace/tools/android-sdk). See ../BUILD_WITH_MUSE.md for setup.
set -euo pipefail

JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ]; then
  for d in ~/workspace/tools/jdk/*/; do [ -x "${d}bin/javac" ] && JDK="${d%/}" && break; done
fi
SDK="${ANDROID_SDK_ROOT:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
PROJ="$(cd "$(dirname "$0")" && pwd)"
OUT="$PROJ/out"
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"
cd "$PROJ"

# Personal signing key: generated locally on first build, never shared.
# Whoever builds this app signs it with their own key.
if [ ! -f "$PROJ/personal.keystore" ]; then
  keytool -genkeypair -keystore "$PROJ/personal.keystore" -storepass android \
    -keypass android -alias personalkey -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Mochinosu,O=Personal,C=JP" >/dev/null 2>&1
fi

# 1) Compile resources (icon), then link resources + manifest into unsigned APK
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --java "$OUT/gen" \
  "$OUT/res.zip"

# 2) Compile Java
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -cp "$ANDROID_JAR" \
  -d "$OUT/classes" "$PROJ"/*.java "$OUT/gen/jp/kinako/house/R.java"

# 3) Dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

# 4) Add dex, align, sign
(cd "$OUT/dex" && "$JDK/bin/jar" uf "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$PROJ/personal.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/house.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT/house.apk" | head -3 || true
"$BT/aapt2" dump badging "$OUT/house.apk" | head -6 || true
ls -la "$OUT/house.apk"
