#!/usr/bin/env python3
"""Loopback-only origin with an append-only receipt ledger for emulator smoke tests."""
import argparse
import json
import socketserver
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
args.output.mkdir(parents=True, exist_ok=True)
lock = threading.Lock()

class Origin(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def record_health(self):
        with lock, (args.output / 'health-receipts.jsonl').open('a') as log:
            log.write(json.dumps({'method': self.command, 'path': self.path}) + '\n')

    def do_CONNECT(self):
        self.record_health()
        self.send_response(407)
        self.send_header('Proxy-Authenticate', 'Basic realm="smoke"')
        self.send_header('Content-Length', '0')
        self.end_headers()

    def do_HEAD(self):
        if self.path not in ('/health/ok', '/health/slow'):
            self.send_error(404)
            return
        self.record_health()
        if self.path == '/health/slow':
            time.sleep(3)
        try:
            self.send_response(204)
            self.end_headers()
        except (BrokenPipeError, ConnectionResetError):
            pass  # The timeout probe has already cancelled its request.

    def do_POST(self):
        # Fixed transfer sizes make per-direction counter assertions reproducible.
        sizes = {'/traffic/download': (16 * 1024, 96 * 1024),
                 '/traffic/upload': (96 * 1024, 16 * 1024),
                 '/traffic/small': (32, 64)}
        sizes_for_path = sizes.get(self.path)
        if sizes_for_path is None or self.headers.get('Content-Length') != str(sizes_for_path[0]):
            self.send_error(400)
            return
        upload, download = sizes_for_path
        if self.rfile.read(upload) != b'u' * upload:
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header('Content-Length', str(download))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(b'd' * download)

    def do_GET(self):
        if not self.path.startswith('/probe/'):
            self.send_error(404)
            return
        request_id = self.headers.get('X-Probe-Request', '')
        package = self.headers.get('X-Probe-Package', '')
        event = {'requestId': request_id, 'packageName': package, 'host': self.headers.get('Host'), 'path': self.path}
        with lock, (args.output / 'origin-receipts.jsonl').open('a') as log:
            log.write(json.dumps(event) + '\n')
        body = f'bridge-probe-ok:{request_id}:{package}'.encode()
        self.send_response(200)
        self.send_header('Content-Type', 'text/plain; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *_args):
        pass

server = ThreadingHTTPServer(('127.0.0.1', 0), Origin)
class Echo(socketserver.BaseRequestHandler):
    def handle(self):
        payload, sock = self.request
        sock.sendto(payload, self.client_address)

udp = socketserver.UDPServer(('127.0.0.1', server.server_port), Echo)
threading.Thread(target=udp.serve_forever, daemon=True).start()
(args.output / 'origin-port').write_text(str(server.server_port))
server.serve_forever()
