#!/usr/bin/env bash
# Runs real networking on a disposable, already-booted Android emulator. Never selects a device implicitly.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SERIAL="${1:-}"
[[ "$SERIAL" =~ ^emulator-[0-9]+$ ]] || { echo 'Usage: scripts/device-smoke.sh emulator-NNNN (disposable emulator only)' >&2; exit 2; }
if command -v brew >/dev/null; then
    BREW_PREFIX="$(brew --prefix)"
    JDK="$BREW_PREFIX/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
    SDK="$BREW_PREFIX/share/android-commandlinetools"
    if [[ -z ${JAVA_HOME:-} && -x "$JDK/bin/java" ]]; then export JAVA_HOME="$JDK"; fi
    if [[ -z ${ANDROID_HOME:-} && -d "$SDK/platforms/android-35" ]]; then export ANDROID_HOME="$SDK"; fi
fi
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
ADB="${ADB:-${ANDROID_HOME:-}/platform-tools/adb}"
if [[ ! -x "$ADB" ]]; then ADB="$(command -v adb)"; fi
[[ "$("$ADB" -s "$SERIAL" shell getprop ro.kernel.qemu | tr -d '\r')" == '1' ]] || { echo 'Refusing to run on a non-emulator device.' >&2; exit 2; }
[[ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed | tr -d '\r')" == '1' ]] || { echo 'Emulator is not fully booted.' >&2; exit 2; }
SING_BOX="${SING_BOX:-$ROOT/.tools/sing-box-1.14.4-darwin-arm64/sing-box}"
[[ -x "$SING_BOX" ]] || { echo 'Set SING_BOX to a host sing-box 1.14.4 executable.' >&2; exit 2; }
"$SING_BOX" version | head -1 | grep -F '1.14.4' >/dev/null || { echo 'Host sing-box 1.14.4 is required.' >&2; exit 2; }
cd "$ROOT"
if [[ "${SKIP_BUILD:-0}" != '1' ]]; then
    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
    ./gradlew -p scripts/device-probe :app:assembleAlphaDebug :app:assembleBetaDebug
fi
APP_APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
ALPHA_APK="$ROOT/scripts/device-probe/app/build/outputs/apk/alpha/debug/app-alpha-debug.apk"
BETA_APK="$ROOT/scripts/device-probe/app/build/outputs/apk/beta/debug/app-beta-debug.apk"
for apk in "$APP_APK" "$TEST_APK" "$ALPHA_APK" "$BETA_APK"; do [[ -f "$apk" ]] || { echo "Missing $apk" >&2; exit 2; }; done
RUN_ID="$(python3 -c 'import uuid; print(uuid.uuid4().hex[:16])')"
RESULTS="$ROOT/.build/device-smoke/$RUN_ID"
mkdir -p "$RESULTS"
ORIGIN_PID=''
SS_PID=''
DEVICE_FIXTURE="/sdcard/Download/smoke-$RUN_ID.conf"
cleanup() {
    "$ADB" -s "$SERIAL" shell am force-stop dev.surgebridge.app >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell rm -f "$DEVICE_FIXTURE" >/dev/null 2>&1 || true
    if [[ -n "$SS_PID" ]]; then kill "$SS_PID" 2>/dev/null || true; fi
    if [[ -n "$ORIGIN_PID" ]]; then kill "$ORIGIN_PID" 2>/dev/null || true; fi
}
trap cleanup EXIT
python3 "$ROOT/scripts/device-probe/origin.py" --output "$RESULTS" >"$RESULTS/origin.log" 2>&1 &
ORIGIN_PID=$!
for attempt in {1..50}; do [[ -s "$RESULTS/origin-port" ]] && break; sleep 0.1; done
HTTP_PORT="$(cat "$RESULTS/origin-port")"
SS_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"
SS_PASSWORD="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
python3 - "$RESULTS" "$RUN_ID" "$SS_PORT" "$SS_PASSWORD" <<'PY'
from pathlib import Path
import json, sys
output, run, port, password = sys.argv[1:]
hosts = {f'{kind}-{run}.bridge.test': ['127.0.0.1'] for kind in ('allow', 'block')}
config = {
    'log': {'level': 'info', 'timestamp': True},
    'dns': {'servers': [{'type': 'hosts', 'tag': 'controlled-hosts', 'predefined': hosts}], 'final': 'controlled-hosts'},
    'inbounds': [{'type': 'shadowsocks', 'tag': 'ss-smoke', 'listen': '127.0.0.1', 'listen_port': int(port), 'method': 'chacha20-ietf-poly1305', 'password': password}],
    'outbounds': [{'type': 'direct', 'tag': 'controlled-direct'}],
    'route': {'final': 'controlled-direct', 'default_domain_resolver': 'controlled-hosts'}
}
Path(output, 'ss-server.json').write_text(json.dumps(config, indent=2))
Path(output, f'smoke-{run}.conf').write_text(f'''[General]
loglevel = info
dns-server = 1.1.1.1
[Proxy]
Controlled SS = ss, 10.0.2.2, {port}, encrypt-method=chacha20-ietf-poly1305, password={password}
[Proxy Group]
Selected route = select, DIRECT, Controlled SS
[Host]
allow-{run}.bridge.test = 10.0.2.2
block-{run}.bridge.test = 10.0.2.2
[Rule]
IP-CIDR,192.0.2.0/24,REJECT
DOMAIN,allow-{run}.bridge.test,Selected route
DOMAIN,block-{run}.bridge.test,REJECT
FINAL,REJECT
''')
PY
"$SING_BOX" check -c "$RESULTS/ss-server.json"
"$SING_BOX" run -c "$RESULTS/ss-server.json" >"$RESULTS/ss-server.log" 2>&1 &
SS_PID=$!
python3 - "$SS_PORT" <<'PY'
import socket, sys, time
for _ in range(50):
    try:
        with socket.create_connection(('127.0.0.1', int(sys.argv[1])), timeout=.2): pass
        break
    except OSError: time.sleep(.1)
else: raise SystemExit('Controlled Shadowsocks server did not start')
PY
"$ADB" -s "$SERIAL" install -r "$APP_APK" >/dev/null
"$ADB" -s "$SERIAL" install -r "$TEST_APK" >/dev/null
"$ADB" -s "$SERIAL" install -r "$ALPHA_APK" >/dev/null
"$ADB" -s "$SERIAL" install -r "$BETA_APK" >/dev/null
# Only this disposable emulator's test application data is reset. Never use a physical device.
"$ADB" -s "$SERIAL" shell pm clear dev.surgebridge.app >/dev/null
"$ADB" -s "$SERIAL" shell pm grant dev.surgebridge.app android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
"$ADB" -s "$SERIAL" push "$RESULTS/smoke-$RUN_ID.conf" "$DEVICE_FIXTURE" >/dev/null
"$ADB" -s "$SERIAL" shell getprop >"$RESULTS/device-properties.txt"
set +e
"$ADB" -s "$SERIAL" shell am instrument -w -r \
    -e class dev.surgebridge.app.DeviceSmokeTest \
    -e runId "$RUN_ID" -e httpPort "$HTTP_PORT" -e ssPort "$SS_PORT" -e ssPassword "$SS_PASSWORD" \
    dev.surgebridge.app.test/androidx.test.runner.AndroidJUnitRunner >"$RESULTS/instrumentation.txt" 2>&1
STATUS=$?
"$ADB" -s "$SERIAL" shell run-as dev.surgebridge.app cat files/device-smoke-result.json >"$RESULTS/result.json" 2>/dev/null
"$ADB" -s "$SERIAL" logcat -d -t 1500 >"$RESULTS/logcat.txt"
"$ADB" -s "$SERIAL" exec-out run-as dev.surgebridge.app cat files/device-smoke-failure.png >"$RESULTS/failure.png" 2>/dev/null
"$ADB" -s "$SERIAL" exec-out run-as dev.surgebridge.app cat files/device-smoke-failure.xml >"$RESULTS/failure.xml" 2>/dev/null
set -e
cat "$RESULTS/instrumentation.txt"
[[ "$STATUS" == '0' ]] || { echo "Instrumentation command failed. Evidence: $RESULTS" >&2; exit 1; }
python3 - "$RESULTS" "$RUN_ID" <<'PY'
from pathlib import Path
import json, sys
output, run = Path(sys.argv[1]), sys.argv[2]
result = json.loads((output / 'result.json').read_text())
assert result.get('passed') is True, result.get('failure', 'No passing result')
assert 'OK (1 test)' in (output / 'instrumentation.txt').read_text(), 'Runner did not complete exactly one successful test'
receipts = [json.loads(line) for line in (output / 'origin-receipts.jsonl').read_text().splitlines()]
received = {event['requestId'] for event in receipts}
for suffix in ('baseline-alpha', 'baseline-beta', 'ss-route', 'app-alpha', 'app-over-domain', 'after-stop'):
    assert f'{run}-{suffix}' in received, f'No server receipt for {suffix}'
for suffix in ('domain-reject', 'app-beta'):
    assert f'{run}-{suffix}' not in received, f'Blocked request reached origin: {suffix}'
sslog = (output / 'ss-server.log').read_text()
assert 'inbound/shadowsocks[ss-smoke]' in sslog and f'allow-{run}.bridge.test' in sslog, 'No real Shadowsocks server traffic observed'
print(f'PASS: import, real VPN, DNS/domain rules, Shadowsocks, distinct App UIDs, App priority, and stop recovery. Evidence: {output}')
PY
