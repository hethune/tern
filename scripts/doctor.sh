#!/bin/bash
set -u
result=0
for executable in java go git python3; do
    if command -v "$executable" >/dev/null; then
        printf 'FOUND %s\n' "$executable"
    else
        printf 'MISSING %s\n' "$executable"
        result=1
    fi
done
java -version 2>&1 | head -3
if ! java -version 2>&1 | python3 -c 'import re,sys; s=sys.stdin.read(); m=re.search(r"version \"(\d+)(?:\.(\d+))?",s); major=(int(m[2]) if m and m[1]=="1" else int(m[1]) if m else 0); sys.exit(0 if major==17 else 1)'; then
    printf 'MISSING JDK 17 as the active java command\n'
    result=1
fi
if [ -z "${ANDROID_HOME:-}" ] || [ ! -f "${ANDROID_HOME:-}/platforms/android-35/android.jar" ]; then
    printf 'MISSING Android SDK platform 35 (ANDROID_HOME)\n'
    result=1
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -f "${ANDROID_NDK_HOME:-}/source.properties" ]; then
    printf 'MISSING Android NDK 28.0.13004108 (ANDROID_NDK_HOME)\n'
    result=1
fi
printf 'Required: JDK 17, Go 1.25.5+, Android SDK 35, NDK 28.0.13004108.\n'
exit "$result"
