#!/usr/bin/env python3
"""Loopback-only origin with an append-only receipt ledger for emulator smoke tests."""
import argparse
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
args.output.mkdir(parents=True, exist_ok=True)
lock = threading.Lock()

class Origin(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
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
(args.output / 'origin-port').write_text(str(server.server_port))
server.serve_forever()
