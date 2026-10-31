#!/bin/sh
set -eu

PROJECT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

if [ -f /.flatpak-info ] && command -v flatpak-spawn >/dev/null 2>&1; then
    exec flatpak-spawn --host sh "$PROJECT/build.sh" "$@"
fi

SDK=${1:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}

if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [Android SDK path]" >&2
    exit 1
fi

if [ -z "$SDK" ]; then
    for candidate in "$PROJECT/work/android-sdk-36" "$HOME/Android/Sdk" /opt/android-sdk; do
        if [ -f "$candidate/platforms/android-36/android.jar" ]; then
            SDK=$candidate
            break
        fi
    done
fi
if [ -z "$SDK" ] || [ ! -f "$SDK/platforms/android-36/android.jar" ]; then
    echo "Android SDK 36 was not found. Pass its path: $0 /path/to/sdk" >&2
    exit 1
fi

if [ -z "${JAVA_HOME:-}" ]; then
    if [ -x "$PROJECT/work/jdk-21/bin/java" ]; then
        JAVA_HOME="$PROJECT/work/jdk-21"
    elif command -v java >/dev/null 2>&1; then
        JAVA_HOME=$(dirname -- "$(dirname -- "$(readlink -f -- "$(command -v java)")")")
    else
        echo "Java was not found. Install JDK 21 or set JAVA_HOME." >&2
        exit 1
    fi
fi
if [ ! -x "$JAVA_HOME/bin/java" ] || [ ! -x "$JAVA_HOME/bin/keytool" ]; then
    echo "JAVA_HOME must point to a JDK: $JAVA_HOME" >&2
    exit 1
fi

export JAVA_HOME
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export PATH="$JAVA_HOME/bin:$PATH"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PROJECT/work/gradle-home}"

cd "$PROJECT"
mkdir -p work outputs
if [ ! -f work/gps-antiradar-debug.keystore ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair \
        -keystore work/gps-antiradar-debug.keystore \
        -storepass android -keypass android \
        -alias gpsantiradar -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=GPS AntiRadar Debug,O=Local Development,C=RU"
fi

sh ./gradlew --no-daemon assembleRelease

for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    set -- "$PROJECT"/build/outputs/apk/release/GPS-AntiRadar-*-"$abi"-release.apk
    if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
        echo "Expected exactly one versioned APK for ABI $abi." >&2
        exit 1
    fi
    name=$(basename -- "$1")
    target="$PROJECT/outputs/${name%-release.apk}.apk"
    cp -- "$1" "$target"
    echo "Ready: $target"
done
