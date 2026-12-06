#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$ROOT/.tools/gradle-home}"
DIST="$ROOT/.tools/gradle-8.9"
if [ ! -x "$DIST/bin/gradle" ]; then
    mkdir -p "$ROOT/.tools"
    ZIP="$ROOT/.tools/gradle-8.9-bin.zip"
    if [ ! -f "$ZIP" ]; then
        curl --fail --location --retry 2 --output "$ZIP.part" https://services.gradle.org/distributions/gradle-8.9-bin.zip
        mv "$ZIP.part" "$ZIP"
    fi
    python3 - "$ZIP" "$ROOT/.tools" <<'PY'
import hashlib, pathlib, sys, zipfile
p=pathlib.Path(sys.argv[1])
expected='d725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab'
if hashlib.sha256(p.read_bytes()).hexdigest()!=expected:
    raise SystemExit('Gradle checksum mismatch; remove the cached ZIP and retry')
with zipfile.ZipFile(p) as z: z.extractall(sys.argv[2])
PY
    chmod +x "$DIST/bin/gradle"
fi
exec "$DIST/bin/gradle" "$@"
