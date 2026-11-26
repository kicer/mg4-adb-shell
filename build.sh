#!/bin/bash
# mg4shell 构建：aapt2 -> javac -> d8 -> zipalign -> apksigner
# 产物：build/aligned.apk，同时拷一份到根目录 mg4shell.apk
set -e

# 没设 JAVA_HOME 就用 Android Studio 自带的 JDK（macOS 本地默认）
if [ -z "$JAVA_HOME" ] && [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
    export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
export PATH="$JAVA_HOME/bin:$PATH"

# SDK 优先环境变量，否则用本机默认路径
SDK="${ANDROID_HOME:-$HOME/workspace/android/sdk}"
BT="${ANDROID_BUILD_TOOLS:-$SDK/build-tools/35.0.0}"
JAR="${ANDROID_PLATFORM_JAR:-$SDK/platforms/android-34/android.jar}"

cd "$(dirname "$0")"
rm -rf build
mkdir -p build/gen build/classes build/dexout build/compiled

"$BT/aapt2" compile --dir res -o build/compiled/

"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -A assets build/compiled/*.flat \
    --java build/gen --min-sdk-version 21 --target-sdk-version 30 -o build/unsigned.apk

javac -g:none -source 8 -target 8 -Xlint:-options -classpath "$JAR" -d build/classes \
    $(find src build/gen -name '*.java')

"$BT/d8" --lib "$JAR" --min-api 21 --output build/dexout $(find build/classes -name '*.class')

( cd build/dexout && zip -q -u ../unsigned.apk classes.dex )

"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
"$BT/apksigner" sign --ks "$HOME/.android/debug.keystore" \
    --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey build/aligned.apk

cp build/aligned.apk mg4shell.apk
ls -la mg4shell.apk
