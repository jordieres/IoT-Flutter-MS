#!/usr/bin/env bash
# Run from the Mac Terminal (requires local SDK cache, localhost sockets and USB access).
set -euo pipefail
cd "$(dirname "$0")/.."
ANDROID_SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ADB="$ANDROID_SDK/platform-tools/adb"
AAPT=$(find "$ANDROID_SDK/build-tools" -name aapt -type f | sort | tail -n 1)
PRODUCTION=com.upm.healthywear
DIAGNOSTIC=com.upm.healthywear.diagnostic
APK=build/app/outputs/flutter-apk/app-debug.apk

# No test-device state is modified unless tests/build and the APK identity checks pass.
"$ADB" get-state
PRODUCTION_PATH=$("$ADB" shell pm path "$PRODUCTION")
[[ "$PRODUCTION_PATH" == package:* ]]
JAVA_HOME="$(/usr/libexec/java_home -v 17)" bash scripts/check_sensoria_sdk_shutdown.sh | tee /tmp/healthywear-302-sdk-test.log
fvm flutter test --no-pub 2>&1 | tee /tmp/healthywear-302-flutter-tests.log
ORG_GRADLE_PROJECT_healthywearDiagnostic=true fvm flutter build apk --debug --no-pub 2>&1 | tee /tmp/healthywear-302-build.log
BADGING=$("$AAPT" dump badging "$APK")
PACKAGE=$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [[ "$PACKAGE" != "$DIAGNOSTIC" || "$BADGING" != *"versionCode='31' versionName='3.0.2-diagnostic'"* ]]; then
  echo "Refusing installation: APK is not the expected 3.0.2+31 diagnostic package." >&2
  exit 1
fi
printf '%s\n' "$BADGING" | grep '^package:'
"$ADB" install -r -t "$APK"
"$ADB" shell pm path "$PRODUCTION"
"$ADB" shell pm path "$DIAGNOSTIC"
"$ADB" shell am start -n "$DIAGNOSTIC/com.upm.healthywear.MainActivity"
# Do not clear the device log or terminate the production app. Record only the test process.
for attempt in {1..15}; do
  PID=$("$ADB" shell pidof -s "$DIAGNOSTIC" | tr -d '\r' || true)
  if [[ -n "$PID" ]]; then break; fi
  sleep 1
done
if [[ -z "$PID" ]]; then echo "Diagnostic process did not start" >&2; exit 1; fi
echo 'HealthyWear Test installed; production package retained.'
echo 'Logging to /tmp/healthywear-302-physical.log. Press Ctrl-C to stop logging.'
"$ADB" logcat --pid="$PID" -v threadtime -T 1 | tee /tmp/healthywear-302-physical.log
