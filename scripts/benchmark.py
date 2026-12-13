#!/usr/bin/env python3
"""Run Android VPN iterations on a disposable emulator with a loopback TLS origin."""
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
parser.add_argument("--first-only", action="store_true", help="Only the first handshake after each startup")
parser.add_argument("--route", choices=("direct", "proxy", "alternate"), default="direct", help="First route after VPN startup")
parser.add_argument("--no-vpn", action="store_true", help="Control: TLS directly to the emulator host IP, no DNS or VPN")
parser.add_argument("--batch-size", type=int, default=1, help="Fresh tunnels per app process (1 = process-cold)")
args = parser.parse_args()
if not 1 <= args.batch_size <= 10:
    parser.error("--batch-size must be 1..10")
if args.iterations < 1:
    parser.error("--iterations must be positive")
adb = [os.environ.get("ADB", "adb"), "-s", args.serial]
app = "dev.surgebridge.app"


def device(*command):
    return subprocess.check_output(adb + list(command), text=True, timeout=120 + args.batch_size * 60).strip()


class Health(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(204)
        self.end_headers()

    def log_message(self, *args):
        pass


class Origin(Health):
    def setup(self):
        # Handshake per worker so a delayed client cannot block subsequent accepts.
        accepted = time.monotonic_ns()
        self.request.settimeout(8)
        self.request = self.server.tls.wrap_socket(self.request, server_side=True)
        self.handshake_us = (time.monotonic_ns() - accepted) // 1000
        super().setup()

    def do_GET(self):
        print("origin", self.path, "TLS us", self.handshake_us, flush=True)
        self.send_response(200)
        self.send_header("Content-Length", str(1 << 20))
        self.end_headers()
        self.wfile.write(b"x" * (1 << 20))


def bench(root):
    cert, key = root / "test.pem", root / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                    "-subj", "/CN=*.bridge.test", "-addext", "subjectAltName=DNS:*.bridge.test",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.DEVNULL)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert, key)
    origin = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Origin)
    origin.tls = tls
    health = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Health)
    threading.Thread(target=health.serve_forever, daemon=True).start()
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
        failures = []
        attempts = []
        for offset in [-1, *range(0, args.iterations, args.batch_size)]:
            if relay.poll() is not None:
                raise RuntimeError("Shadowsocks test relay exited")
            count = min(args.batch_size, args.iterations - offset)
            result = device("shell", "am", "instrument", "-w", "-r", "-e", "class", app + ".PerformanceTest",
                            "-e", "waitForNetwork", "yes" if args.wait_for_network else "no",
                            "-e", "firstOnly", "yes" if args.first_only else "no",
                            "-e", "route", args.route, "-e", "noVpn", "yes" if args.no_vpn else "no",
                            "-e", "offset", str(offset), "-e", "batchSize", str(count),
                            "-e", "healthPort", str(health.server_port),
                            "-e", "seed", "yes" if offset < 0 else "no", "-e", "benchPort", str(origin.server_port),
                            "-e", "relay", str(port), "-e", "password", password, "-e", "certificate",
                            base64.b64encode(ssl.PEM_cert_to_DER_cert(cert.read_text())).decode(),
                            app + ".test/androidx.test.runner.AndroidJUnitRunner").replace(password, "***")
            completed = 0
            for line in result.splitlines():
                if not line.startswith("INSTRUMENTATION_STATUS: perf="):
                    continue
                sample = line.split("=", 1)[1]
                print(sample, flush=True)
                label, *values = sample.replace(" cpu ", " ").split()
                if label == "attempt":
                    attempts.append({"index": int(values[0]), "route": values[1]})
                elif label == "failed":
                    attempts[-1]["error"] = " ".join(values[1:])
                    failures.append(sample)
                    completed += 1
                elif label == "passed":
                    attempts[-1]["passed"] = True
                    completed += 1
                elif label != "trace":
                    row = list(map(int, values))
                    records.setdefault(label, []).append(row)
                    if label == attempts[-1]["route"] and row[0] == 0:
                        attempts[-1]["first_byte_us"] = row[4]
                    if label.startswith("click_"):
                        attempts[-1]["click_us"] = row[0]
                    if label == "start" and row[0] >= 0:
                        records.setdefault("cold_activity", []).append(row[:1])
            if "OK (1 test)" not in result or (offset >= 0 and completed != count):
                raise RuntimeError(result[-2500:])
        print("attempted", args.iterations, "failed iterations", len(failures), failures)
        # Include failed attempts at the slow end. Do not assign them a fabricated duration.
        for route in sorted({a["route"] for a in attempts}):
            batch = [a for a in attempts if a["route"] == route]
            successful = [a for a in batch if a.get("passed")]
            rank = math.ceil(len(batch) * .95)
            print(route, "first request successes", len(successful), "/", len(batch))
            for metric in (["first_byte_us"] if args.no_vpn else ["first_byte_us", "click_us"]):
                values = sorted(a[metric] for a in successful)
                print(route, metric, "P95 including failures", values[rank - 1] if len(values) >= rank else "failed")
        print("start: activity-ready (-1 = reused process) / connected (ms). click_*: connect to first byte (us)")
        print("completed requests: resolver / TCP / TLS / time to first byte from start / 1 MiB body (us)")
        print("readiness: cumulative Android route / UDP DNS / TCP DNS (ms) / attempts")
        print("network: wait after engine start (ms) / VPN published (0 or 1)")
        print("memory: PSS (KiB) / Java heap (bytes) / process CPU (ms)")
        for label, rows in records.items():
            if label in ("direct", "proxy", "control"):
                groups = {"all": [r[1:] for r in rows],
                          "first": [r[1:] for r in rows if r[0] == 0],
                          "warm": [r[1:] for r in rows if r[0] != 0]}
            elif label == "start":
                groups = {"connect": [r[1:] for r in rows]}
            else:
                groups = {"all": rows}
            for group, selected in groups.items():
                if not selected or (group == "first" and args.first_only):
                    continue
                percentiles = [(statistics.median(c), sorted(c)[math.ceil(len(c) * .95) - 1])
                               for c in zip(*selected)]
                print(label, group, len(selected), "median/p95", percentiles)
        print(json.dumps({**records, "failures": failures, "attempts": attempts}))
        if failures:
            raise SystemExit(1)
    finally:
        relay.terminate()
        relay.wait(timeout=10)
        health.shutdown()
        health.server_close()
        origin.shutdown()
        origin.server_close()


if not args.serial.startswith("emulator-") or device("shell", "getprop", "ro.kernel.qemu") != "1":
    raise SystemExit("Requires a disposable Android emulator. Resets only Tern's emulator data.")
with tempfile.TemporaryDirectory() as tmp:
    bench(Path(tmp))
