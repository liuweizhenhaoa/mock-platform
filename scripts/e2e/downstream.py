#!/usr/bin/env python3
"""Minimal real downstream for the javaagent end-to-end test.

Listens on an ephemeral loopback port, prints the chosen port on the first stdout line, then
prints each request path. The driver asserts that mocked paths never appear here.
"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import sys


class Handler(BaseHTTPRequestHandler):
    RESPONSES = {
        "/api/e2e/sse": (b"data: real\n\n", "text/event-stream"),
        "/api/e2e/ndjson": (b'{"real":true}\n', "application/x-ndjson"),
        "/api/e2e/sse-web": (b"data: real-web\n\n", "text/event-stream"),
        "/api/e2e/ndjson-web": (b'{"real":"web"}\n', "application/x-ndjson"),
        "/api/e2e/cap-chunked": (b"REAL-CAP-CHUNKED", "text/plain"),
        "/api/e2e/large": (b"REAL-LARGE", "text/plain"),
    }

    def _reply(self):
        path = self.path.split("?", 1)[0]
        sys.stdout.write(self.path + "\n")
        sys.stdout.flush()
        body, content_type = self.RESPONSES.get(
            path, (b"REAL", "text/plain"))
        self.send_response(200)
        self.send_header("Content-Type", content_type)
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
