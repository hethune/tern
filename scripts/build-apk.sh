#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# GUI-launched terminals and build agents may not source the user's interactive shell profile.
if command -v brew >/dev/null; then
    brew_prefix=$(brew --prefix)
    jdk="$brew_prefix/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
    sdk="$brew_prefix/share/android-commandlinetools"
    if [[ -z ${JAVA_HOME:-} && -x "$jdk/bin/java" ]]; then export JAVA_HOME="$jdk"; fi
    if [[ -z ${ANDROID_HOME:-} && -d "$sdk/platforms/android-35" ]]; then export ANDROID_HOME="$sdk"; fi
fi
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
if [[ -n ${ANDROID_HOME:-} ]]; then export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/28.0.13004108}"; fi
./scripts/doctor.sh
./scripts/build-libbox.sh
python3 scripts/prepare-geoip.py
./gradlew :core:test :app:assembleDebug :app:lintDebug
apk=app/build/outputs/apk/debug/app-debug.apk
"${ANDROID_HOME}/build-tools/35.0.0/apksigner" verify "$apk"
unzip -Z1 "$apk" | python3 -c '
import sys
files = set(sys.stdin.read().splitlines())
for abi in ("arm64-v8a", "x86_64"):
    if f"lib/{abi}/libbox.so" not in files:
        raise SystemExit(f"Missing libbox for {abi}")
if "assets/geoip/source.json" not in files:
    raise SystemExit("Missing GeoIP metadata")
'
shasum -a 256 "$apk"
