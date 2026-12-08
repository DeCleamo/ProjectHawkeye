#!/usr/bin/env bash
set -euo pipefail

source "$(dirname "${BASH_SOURCE[0]}")/setup.sh"
cd "$HAWKEYE_ANDROID"
bash ./gradlew --no-daemon '-Pandroid.builder.sdkDownload=false' \
    :app:testDebugUnitTest :app:assembleDebug "$@"
apk="$HAWKEYE_ANDROID/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$apk" ]]; then
    printf 'Missing debug APK: %s\n' "$apk" >&2
    exit 1
fi
printf 'Debug APK: %s\n' "$apk"
