#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION=1.14.4
GOMOBILE_VERSION=v0.1.12
BUILD_DIR="$ROOT/.build/native"
SOURCE_DIR="$BUILD_DIR/sing-box"
export GOPATH="$BUILD_DIR/go-path"
export GOBIN="$BUILD_DIR/bin"
export PATH="$GOBIN:$PATH"
export GOCACHE="$BUILD_DIR/go-cache"
export GOMODCACHE="$BUILD_DIR/go-mod"
: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK containing platform 35 and NDK}"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK 28.0.13004108}"
command -v go >/dev/null || { echo 'Go 1.25.5 or newer is required.' >&2; exit 1; }
command -v java >/dev/null || { echo 'JDK 17 is required.' >&2; exit 1; }
command -v python3 >/dev/null
mkdir -p "$BUILD_DIR" "$GOBIN" "$ROOT/app/libs"
archive="$ROOT/.tools/sing-box-v$VERSION.tar.gz"
source_sha=0958ccd23b1ea9a141d715d15478b1e040fd04bcca19d8ff5529636b1b753e18
mkdir -p "$ROOT/.tools" "$SOURCE_DIR"
if [[ ! -f "$archive" ]]; then
    curl -L --fail --show-error --output "$archive.part" "https://codeload.github.com/SagerNet/sing-box/tar.gz/refs/tags/v$VERSION"
    mv "$archive.part" "$archive"
fi
printf '%s  %s\n' "$source_sha" "$archive" | shasum -a 256 -c -
tar -xzf "$archive" -C "$SOURCE_DIR" --strip-components=1
patch -d "$SOURCE_DIR" -p1 < "$ROOT/scripts/direct-dns.patch"
patch -d "$SOURCE_DIR" -p1 < "$ROOT/scripts/proxy-destination.patch"
patch -d "$SOURCE_DIR" -p1 < "$ROOT/scripts/traffic-events.patch"
patch -d "$SOURCE_DIR" -p1 < "$ROOT/scripts/routing-mode.patch"
# Only the managed checkout is patched. The extension is required by the Android ABI check.
python3 - "$SOURCE_DIR" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1]) / 'experimental/libbox/command_server.go'
s = p.read_text()
old = '\tsaveConfigSnapshot(configContent)'
replacement = '\t// Surge Bridge: do not persist plaintext configuration in crash snapshots.'
if old in s:
    assert s.count(old) == 1
    p.write_text(s.replace(old, replacement))
elif replacement not in s:
    raise SystemExit('Native snapshot hook changed; review before building.')
PY
cat > "$SOURCE_DIR/experimental/libbox/surge_bridge.go" <<'GO'
package libbox

import (
    "context"
    "errors"
    "time"

    "github.com/sagernet/sing-box/common/urltest"
)

// Hold the same traffic manager used by the status stream across shutdown so the
// final checkpoint includes bytes transferred since its last one-second sample.
func (s *CommandServer) BridgeCloseWithTrafficTotals() (*StatusMessage, error) {
    instance := s.StartedService.Instance()
    err := s.CloseService()
    if err != nil || instance == nil || instance.TrafficManager() == nil {
        return nil, err
    }
    up, down := instance.TrafficManager().Total()
    return &StatusMessage{TrafficAvailable: true, UplinkTotal: up, DownlinkTotal: down}, nil
}

// BridgeProber scopes outstanding tests to a physical network and service lifetime.
type BridgeProber struct {
    server *CommandServer
    ctx context.Context
    cancel context.CancelFunc
}

func (s *CommandServer) NewBridgeProber() *BridgeProber {
    ctx, cancel := context.WithCancel(s.ctx)
    return &BridgeProber{server: s, ctx: ctx, cancel: cancel}
}

func (p *BridgeProber) Cancel() { p.cancel() }

func (p *BridgeProber) URLTest(tag string, link string, timeoutMS int64) (int64, error) {
    if err := p.ctx.Err(); err != nil {
        return 0, err
    }
    instance := p.server.StartedService.Instance()
    if instance == nil || instance.Box() == nil {
        return 0, errors.New("proxy service is not running")
    }
    outbound, found := instance.Box().Outbound().Outbound(tag)
    if !found {
        return 0, errors.New("outbound does not exist")
    }
    if timeoutMS <= 0 || timeoutMS > 60000 {
        return 0, errors.New("invalid probe timeout")
    }
    ctx, cancel := context.WithTimeout(p.ctx, time.Duration(timeoutMS)*time.Millisecond)
    defer cancel()
    latency, err := urltest.URLTest(ctx, link, outbound)
    return int64(latency), err
}

func (s *CommandServer) BridgeURLTest(tag string, link string, timeoutMS int64) (int64, error) {
    prober := s.NewBridgeProber()
    defer prober.Cancel()
    return prober.URLTest(tag, link, timeoutMS)
}
GO
cd "$SOURCE_DIR"
# Download only modules needed by the selected build tags and Android ABIs.
# Go verifies fetched module contents against the pinned upstream go.sum.
actual_mobile_version=$(go list -m -f '{{.Version}}' github.com/sagernet/gomobile)
[[ "$actual_mobile_version" == "$GOMOBILE_VERSION" ]] || { echo "Unexpected gomobile dependency: $actual_mobile_version" >&2; exit 1; }
# Install within the pinned sing-box module graph so its committed go.sum verifies tools, too.
go install github.com/sagernet/gomobile/cmd/gomobile github.com/sagernet/gomobile/cmd/gobind
# gomobile init installs gobind@latest; keep the exact same pinned gomobile/gobind version.
mkdir -p "$GOPATH/pkg/gomobile"
"$GOBIN/gomobile" bind -v -o "$BUILD_DIR/libbox.aar" \
    -target=android/arm64,android/amd64 -androidapi=29 \
    -javapkg=io.nekohasekai -libname=box -trimpath -buildvcs=false \
    -tags=with_gvisor,with_clash_api,with_utls,with_quic,badlinkname,tfogo_checklinkname0 \
    -ldflags="-s -w -checklinkname=0 -X github.com/sagernet/sing-box/constant.Version=$VERSION -extldflags=-Wl,-z,max-page-size=16384" \
    ./experimental/libbox
# Verify architecture, Android 16 KB compatibility, and the actual Java bridge before promotion.
python3 "$ROOT/scripts/verify-libbox.py" "$BUILD_DIR/libbox.aar"
go mod verify
mv "$BUILD_DIR/libbox.aar" "$ROOT/app/libs/libbox.aar"
{ printf 'sing-box %s archive SHA-256 %s\n' "$VERSION" "$source_sha"; go version; printf 'gomobile %s\n' "$GOMOBILE_VERSION"; shasum -a 256 "$ROOT/scripts/direct-dns.patch" "$ROOT/scripts/proxy-destination.patch" "$ROOT/scripts/traffic-events.patch" "$ROOT/scripts/routing-mode.patch" "$ROOT/scripts/build-libbox.sh"; shasum -a 256 "$ROOT/app/libs/libbox.aar"; } > "$ROOT/app/libs/libbox.build-info.txt"
echo "Built $ROOT/app/libs/libbox.aar"
