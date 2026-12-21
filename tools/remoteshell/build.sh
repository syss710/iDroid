#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds the debug channel app with the SDK's command line tools (no Gradle), the same way
# scripts/build-apk.sh builds iDroid itself. Shizuku's two jars are vendored under libs/.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/idroid-toolchain/sdk}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
JAR="$SDK/platforms/android-37.0/android.jar"
[ -f "$JAR" ] || JAR="$SDK/platforms/android-37/android.jar"
[ -f "$JAR" ] || { echo "build: no android.jar (install SDK Platform 37)" >&2; exit 1; }
O=build
rm -rf "$O"
mkdir -p "$O/classes" "$O/gen" "$O/dex"

"$BT/aapt2" link -o "$O/base.apk" -I "$JAR" \
    --manifest AndroidManifest.xml \
    --java "$O/gen" \
    --min-sdk-version 29 --target-sdk-version 37

"$BT/aidl" --lang=java -o "$O/gen" -I src src/dev/idroid/remote/IRemoteService.aidl

javac -nowarn -source 17 -target 17 -encoding UTF-8 \
    -classpath "$JAR:libs/api.jar:libs/provider.jar:libs/aidl.jar:libs/shared.jar" \
    -d "$O/classes" $(find src "$O/gen" -name '*.java')

"$BT/d8" --lib "$JAR" --min-api 29 --output "$O/dex" \
    $(find "$O/classes" -name '*.class') libs/api.jar libs/provider.jar libs/aidl.jar libs/shared.jar

cp "$O/base.apk" "$O/unaligned.apk"
( cd "$O" && zip -q -j unaligned.apk dex/classes.dex )
"$BT/zipalign" -f 4 "$O/unaligned.apk" "$O/aligned.apk"

KS="$(cd ../.. && pwd)/build/debug.keystore"
[ -f "$KS" ] || { echo "build: no debug keystore at $KS" >&2; exit 1; }
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias debug --out "$O/remote.apk" "$O/aligned.apk"

echo "built $O/remote.apk"
