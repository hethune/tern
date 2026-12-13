#!/usr/bin/env python3
"""Run process-cold Android VPN iterations on a disposable emulator with a loopback TLS origin."""
import argparse
import base64
import http.server
import json
import math
import os
from pathlib import Path
import secrets
import socket
import ssl
import statistics
import subprocess
import tempfile
import threading
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("serial", help="Disposable emulator. Clears all Tern data on this emulator.")
parser.add_argument("test_apk", type=Path)
parser.add_argument("--iterations", type=int, default=10)
parser.add_argument("--wait-for-network", action="store_true", help="Wait for Android to publish the VPN as the default network")
parser.add_argument("--first-only", action="store_true", help="Exercise the first DIRECT handshake after each startup")
args = parser.parse_args()
if args.iterations < 1:
    parser.error("--iterations must be positive")
adb = [os.environ.get("ADB", "adb"), "-s", args.serial]
app = "dev.surgebridge.app"


def device(*command):
    return subprocess.check_output(adb + list(command), text=True, timeout=120).strip()


class Origin(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", str(1 << 20))
        self.end_headers()
        self.wfile.write(b"x" * (1 << 20))

    def log_message(self, *args):
        pass


def bench(root):
    cert, key = root / "test.pem", root / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                    "-subj", "/CN=*.bridge.test", "-addext", "subjectAltName=DNS:*.bridge.test",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.DEVNULL)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert, key)
    origin = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Origin)
    origin.socket = tls.wrap_socket(origin.socket, server_side=True)
    threading.Thread(target=origin.serve_forever, daemon=True).start()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    password = secrets.token_urlsafe(24)
    config = {
        "log": {"level": "error"},
        "dns": {"servers": [{"type": "hosts", "tag": "hosts",
                             "predefined": {"proxy.bridge.test": ["127.0.0.1"]}}]},
        "inbounds": [{"type": "shadowsocks", "listen": "127.0.0.1", "listen_port": port,
                      "method": "chacha20-ietf-poly1305", "password": password}],
        "outbounds": [{"type": "direct", "tag": "out"}],
        "route": {"default_domain_resolver": "hosts", "final": "out"}
    }
    path = root / "relay.json"
    path.write_text(json.dumps(config))
    relay = subprocess.Popen([os.environ.get("SING_BOX", ".tools/sing-box-1.14.4-darwin-arm64/sing-box"),
                              "run", "-c", path])
    try:
        device("install", "-r", "-t", str(args.test_apk))
        if device("shell", "pm", "clear", app) != "Success":
            raise RuntimeError("Could not reset the emulator's Tern data")
        device("shell", "appops", "set", app, "ACTIVATE_VPN", "allow")
        device("shell", "pm", "grant", app, "android.permission.POST_NOTIFICATIONS")
        records = {}
        i = 0
        failures = 0
        while i <= args.iterations:
            if relay.poll() is not None:
                raise RuntimeError("Shadowsocks test relay exited")
            result = device("shell", "am", "instrument", "-w", "-r", "-e", "class", app + ".PerformanceTest",
                            "-e", "waitForNetwork", "yes" if args.wait_for_network else "no",
                            "-e", "firstOnly", "yes" if args.first_only else "no",
                            "-e", "seed", "yes" if i == 0 else "no", "-e", "benchPort", str(origin.server_port),
                            "-e", "relay", str(port), "-e", "password", password, "-e", "certificate",
                            base64.b64encode(ssl.PEM_cert_to_DER_cert(cert.read_text())).decode(),
                            app + ".test/androidx.test.runner.AndroidJUnitRunner")
            if "OK (1 test)" not in result:
                failures += 1
                if i == 0 or failures >= 5:
                    raise RuntimeError(result.replace(password, "***")[:2500])
                print("Failed iteration", i, result.replace(password, "***")[:2200], flush=True)
                time.sleep(2)
                continue
            for line in result.splitlines():
                if not line.startswith("INSTRUMENTATION_STATUS: perf="):
                    continue
                label, *values = line.split("=", 1)[1].replace(" cpu ", " ").split()
                records.setdefault(label, []).append(list(map(int, values)))
            print("iteration", i, records.get("start", [[]])[-1], flush=True)
            if i:
                print("samples", json.dumps({label: rows[-6:] if label in ("direct", "proxy") and not args.first_only else rows[-1:]
                                              for label, rows in records.items()}), flush=True)
            i += 1
            time.sleep(1)
        print("failed iterations", failures)
        print("start: activity-ready / connected (ms)")
        print("direct, proxy: resolver / TCP / TLS / time to first byte from start / 1 MiB body (us)")
        print("network: wait after engine start (ms) / VPN published (0 or 1)")
        print("memory: PSS (KiB) / Java heap (bytes) / process CPU (ms)")
        for label, rows in records.items():
            if label in ("direct", "proxy"):
                groups = {"all": [r[1:] for r in rows],
                          "first": [r[1:] for r in rows if r[0] == 0],
                          "warm": [r[1:] for r in rows if r[0] != 0]}
            else:
                groups = {"all": rows}
            for group, selected in groups.items():
                if not selected or (group == "first" and args.first_only):
                    continue
                percentiles = [(statistics.median(c), sorted(c)[math.ceil(len(c) * .95) - 1])
                               for c in zip(*selected)]
                print(label, group, len(selected), "median/p95", percentiles)
        print(json.dumps(records))
    finally:
        relay.terminate()
        relay.wait(timeout=10)
        origin.shutdown()
        origin.server_close()


if not args.serial.startswith("emulator-") or device("shell", "getprop", "ro.kernel.qemu") != "1":
    raise SystemExit("Requires a disposable Android emulator. Resets only Tern's emulator data.")
with tempfile.TemporaryDirectory() as tmp:
    bench(Path(tmp))
