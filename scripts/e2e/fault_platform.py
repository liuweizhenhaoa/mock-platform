#!/usr/bin/env python3
"""Fault-injection platform for protocol conditions the real backend cannot produce.

The real backend stores and serves a >4 MB mock response, so the declared ``Content-Length``
early-rejection case runs against it in the main E2E. One boundary still needs a stub: the real
backend always writes ``Content-Length`` (Spring forbids framing headers in rules), so it cannot
produce a large chunked body without a length. This stub serves that single path:

* ``/api/e2e/cap-chunked`` streams a >4 MB chunked body (read-cap rejection).

Usage: fault_platform.py <downstream-host:port>
Prints its own port on the first stdout line.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import sys

DOWNSTREAM = sys.argv[1]
CHUNKED_PATH = "/api/e2e/cap-chunked"
CAP_BYTES = 4 * 1024 * 1024 + 262144


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _json(self, status, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-Mock-Allowed", "true")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/api/agent/http-rules":
            self._json(200, [
                {
                    "ruleId": 9002,
                    "name": "chunked-cap-fault",
                    "targetHost": DOWNSTREAM,
                    "path": CHUNKED_PATH,
                    "method": "GET",
                    "matchHeaders": {},
                    "matchQuery": {},
                    "bodyMatchType": "NONE",
                    "priority": 100,
                },
            ])
            return
        if path == "/api/agent/rules":
            self._json(200, [])
            return
        if path.startswith("/mock/") and path.endswith(CHUNKED_PATH):
            self._log_mock()
            self._chunked_mock()
            return
        self._json(404, {"matched": False})

    def _log_mock(self):
        sys.stdout.write(self.path + "\n")
        sys.stdout.flush()

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0") or 0)
        if length:
            self.rfile.read(length)
        self.send_response(202)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _chunked_mock(self):
        self.send_response(200)
        self.send_header("X-Mock-Result", "HIT")
        self.send_header("Content-Type", "text/plain")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        chunk = b"x" * 65536
        remaining = CAP_BYTES
        try:
            while remaining > 0:
                part = chunk[:remaining]
                self.wfile.write(("%X\r\n" % len(part)).encode("ascii"))
                self.wfile.write(part)
                self.wfile.write(b"\r\n")
                remaining -= len(part)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            # The agent stops reading as soon as the cap is crossed and closes the stream.
            pass

    def log_message(self, *args):
        pass


def main():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    print(server.server_address[1], flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
