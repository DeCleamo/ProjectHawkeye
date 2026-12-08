#!/usr/bin/env bash

# This script can also be sourced by build.sh to reuse the process-local environment.
hawkeye_setup() {
    HAWKEYE_ROOT="$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)" || return 1
    HAWKEYE_ANDROID="$HAWKEYE_ROOT/Android app/ProjectHawkeye"
    if [[ ! -f "$HAWKEYE_ANDROID/gradlew" || ! -f "$HAWKEYE_ANDROID/gradle/wrapper/gradle-wrapper.jar" ]]; then
        printf '%s\n' 'Missing Gradle wrapper files.' >&2
        return 1
    fi
    if [[ -z "${JAVA_HOME:-}" && "$(uname -s)" == Darwin ]]; then
        JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null)" || JAVA_HOME=
    fi
    local java_command=java java_version sdk
    if [[ -n "${JAVA_HOME:-}" ]]; then
        java_command="$JAVA_HOME/bin/java"
        export JAVA_HOME
    fi
    java_version="$("$java_command" -version 2>&1)" || {
        printf '%s\n' 'Install a JDK and set JAVA_HOME to JDK 21.' >&2
        return 1
    }
    if [[ ! "$java_version" =~ version[[:space:]]\"21(\.|\") ]]; then
        printf '%s\n' 'Set JAVA_HOME to JDK 21 for the Gradle 9.5 wrapper.' >&2
        return 1
    fi

    sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [[ -z "$sdk" ]]; then
        case "$(uname -s)" in
            Darwin) sdk="$HOME/Library/Android/sdk" ;;
            MINGW*|MSYS*) sdk="$HOME/AppData/Local/Android/Sdk" ;;
            *) sdk="$HOME/Android/Sdk" ;;
        esac
    fi
    if [[ ! -d "$sdk" ]]; then
        printf '%s\n' 'Set ANDROID_HOME to an installed Android SDK.' >&2
        return 1
    fi
    if [[ ! -f "$sdk/platforms/android-36/android.jar" ]]; then
        printf '%s\n' 'Android SDK Platform 36 is missing. Install platforms;android-36 in your Android SDK.' >&2
        return 1
    fi
    if [[ ! -d "$sdk/build-tools/36.0.0" ]]; then
        printf '%s\n' 'Android SDK Build Tools 36.0.0 are missing.' >&2
        return 1
    fi
    export ANDROID_HOME="$sdk"
    export ANDROID_SDK_ROOT="$sdk"
    export GRADLE_USER_HOME="$HAWKEYE_ROOT/.gradle-home"
    export ANDROID_USER_HOME="$HAWKEYE_ROOT/.gradle-home/android-user"
    export TMPDIR="$HAWKEYE_ROOT/.tmp"
    export TMP="$TMPDIR"
    export TEMP="$TMPDIR"
    if [[ -L "$GRADLE_USER_HOME" || -L "$ANDROID_USER_HOME" || -L "$TMPDIR" ]]; then
        printf '%s\n' 'Project cache and temporary directories must be local directories.' >&2
        return 1
    fi
    mkdir -p "$GRADLE_USER_HOME" "$ANDROID_USER_HOME" "$TMPDIR" || return 1
    printf 'Gradle cache: %s\n' "$GRADLE_USER_HOME"
}

hawkeye_setup
