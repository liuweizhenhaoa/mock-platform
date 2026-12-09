#!/usr/bin/env python3
"""Minimal real downstream for the javaagent end-to-end test.

Listens on an ephemeral loopback port, prints the chosen port on the first stdout line, then
prints each request path. The driver asserts that mocked paths never appear here.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import sys


class Handler(BaseHTTPRequestHandler):
    def _reply(self):
        sys.stdout.write(self.path + "\n")
        sys.stdout.flush()
        body = b"REAL"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.send_header("X-Downstream", "real")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_GET = _reply
    do_POST = _reply

    def log_message(self, *args):
        pass


def main():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    print(server.server_address[1], flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
