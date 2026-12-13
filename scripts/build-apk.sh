#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

variant=${1:-debug}
case "$variant" in
    debug) build_type=Debug ;;
    daily) build_type=Daily ;;
    *) echo "Usage: $0 [debug|daily]" >&2; exit 2 ;;
esac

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
./gradlew :core:test ":app:assemble$build_type" ":app:lint$build_type"
apk="app/build/outputs/apk/$variant/app-$variant.apk"
"${ANDROID_HOME}/build-tools/35.0.0/apksigner" verify "$apk"
"${ANDROID_HOME}/build-tools/35.0.0/zipalign" -c -P 16 4 "$apk"
python3 - "$apk" "$variant" <<'PY'
import sys
from zipfile import ZipFile, ZIP_STORED

apk, variant = sys.argv[1:]
expected = {"arm64-v8a"} if variant == "daily" else {"arm64-v8a", "x86_64"}
with ZipFile(apk) as archive:
    files = set(archive.namelist())
    abis = {name.split("/")[1] for name in files if name.startswith("lib/") and name.endswith(".so")}
    if abis != expected:
        raise SystemExit(f"Unexpected architectures for {variant}: {abis}")
    for abi in expected:
        native = archive.getinfo(f"lib/{abi}/libbox.so")
        if native.compress_type != ZIP_STORED:
            raise SystemExit(f"Expected uncompressed in-place loading for {native.filename}")
    if "assets/geoip/source.json" not in files:
        raise SystemExit("Missing GeoIP metadata")
PY
shasum -a 256 "$apk"
