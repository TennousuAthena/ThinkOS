#!/bin/bash
# Read framework definitions in a temporary shell process, without Vector or root.
set -euo pipefail
if [ "$#" -ne 1 ] || [ -z "$1" ]; then echo "Usage: $0 ADB_SERIAL" >&2; exit 2; fi
serial=$1
export ADB_MDNS=0
cd "$(dirname "$0")"
repo=$(cd ../../.. && pwd)
export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}"
export PATH="$JAVA_HOME/bin:$PATH"
sdk=$(sed -n 's/^sdk.dir=//p' "$repo/android/local.properties")
compile_sdk=$(sed -n 's/.*compileSdk = \([0-9]*\).*/\1/p' "$repo/android/app/build.gradle.kts")
d8=$(ls -d "$sdk"/build-tools/*/d8 | sort -V | tail -1)
if [ "$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" != 27 ]; then
    echo "FrameworkProbe covers API 27 only" >&2
    exit 1
fi
work=$(mktemp -d "${TMPDIR:-/tmp}/thinkos-framework.XXXXXXXX")
remote="/data/local/tmp/${work##*/}"
created=false
cleanup() {
    rm -rf "$work"
    if [ "$created" = true ]; then
        # ART may compile probe.jar in oat/arm or oat/arm64 beside the temporary archive.
        adb -s "$serial" shell "find '$remote' -type f \( -name probe.jar -o -name probe.odex -o -name probe.vdex \) -delete &&
            find '$remote' -depth -type d -delete && test ! -e '$remote'" || {
            echo "Remove the probe directory after reconnecting: $remote" >&2
            return 1
        }
    fi
}
trap cleanup EXIT
javac --release 8 -Xlint:all,-options -Werror -d "$work" FrameworkProbe.java
"$d8" --min-api 27 --lib "$sdk/platforms/android-$compile_sdk/android.jar" \
    --output "$work/probe.zip" "$work/moe/kiwi/thinkos/probe/FrameworkProbe.class"
adb -s "$serial" shell "umask 077 && mkdir '$remote'"
created=true
adb -s "$serial" push "$work/probe.zip" "$remote/probe.jar" >/dev/null
adb -s "$serial" shell "CLASSPATH='$remote/probe.jar:/system/framework/services.jar' app_process /system/bin moe.kiwi.thinkos.probe.FrameworkProbe"
