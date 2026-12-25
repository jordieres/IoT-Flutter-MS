#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
ANDROID_SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="$ANDROID_SDK/platforms/android-36/android.jar"
JAR="$PWD/android/app/libs/sensoria-library-22.04a-release.jar"
JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$JAVA_HOME/bin/javac" -cp "$JAR:$ANDROID_JAR" -d "$OUT" \
  android/sdk-tools/tests/android/util/SparseArray.java \
  android/sdk-tools/tests/com/sensoria/sensorialibrary/StreamingShutdownTest.java
"$JAVA_HOME/bin/java" -Xverify:all -cp "$OUT:$JAR:$ANDROID_JAR" com.sensoria.sensorialibrary.StreamingShutdownTest
