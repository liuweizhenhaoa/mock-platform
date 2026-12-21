#!/usr/bin/env python3
"""Loopback TCP forwarder for the mock clone container.

The 8081 entry point is a host-side TCP proxy: the backend itself only has an address on the
docker network (trade-e2e / 192.168.148.3), so trade18080 keeps pointing at 127.0.0.1:8081.
A raw socket pump is deliberate — it forwards bytes, so the browser ``Origin`` header reaches the
backend unchanged (the CORS rules in the backend, not the proxy, decide who is answered) and HTTP
keep-alive and streaming responses keep working.

This file exists because the original copy lived in a temporary directory and was lost when that
directory was cleaned: 8081 kept answering, but nothing could restart it.

    python3 scripts/mock-forward.py                     # 127.0.0.1:8081 -> 192.168.148.3:8081
    python3 scripts/mock-forward.py --listen 127.0.0.1:8081 --target 192.168.148.3:8081

The pid is written to --pid-file on start and removed on exit, so a restart is
`kill $(cat <pid-file>) && nohup python3 scripts/mock-forward.py &`.
"""

from __future__ import annotations

import argparse
import os
import signal
import socket
import socketserver
import sys
import threading

DEFAULT_TARGET = "192.168.148.3:8081"
DEFAULT_PID_FILE = os.path.expanduser("~/data/mock-platform-clone/forward.pid")
BUFFER = 65536


def split_endpoint(value: str, default_host: str) -> tuple[str, int]:
    if ":" in value:
        host, _, port = value.rpartition(":")
        return (host or default_host), int(port)
    return default_host, int(value)


def pump(source: socket.socket, sink: socket.socket) -> None:
    try:
        while True:
            data = source.recv(BUFFER)
            if not data:
                break
            sink.sendall(data)
    except OSError:
        pass
    finally:
        try:
            sink.shutdown(socket.SHUT_WR)
        except OSError:
            pass


class ForwardHandler(socketserver.BaseRequestHandler):
    timeout = 120

    def handle(self) -> None:
        target: tuple[str, int] = self.server.target  # type: ignore[attr-defined]
        try:
            upstream = socket.create_connection(target, timeout=10)
        except OSError as error:
            # The backend container is stopped or its IP changed. Closing here makes the client
            # see a clean failure instead of a 120 s hang.
            sys.stderr.write(f"[forward] {target} unreachable: {error}\n")
            sys.stderr.flush()
            return
        upstream.settimeout(None)
        try:
            threads = [
                threading.Thread(target=pump, args=(self.request, upstream), daemon=True),
                threading.Thread(target=pump, args=(upstream, self.request), daemon=True),
            ]
            for thread in threads:
                thread.start()
            threads[0].join()
            threads[1].join(timeout=self.timeout)
        finally:
            upstream.close()


class ForwardServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--listen", default="127.0.0.1:8081", help="host:port to bind (default 127.0.0.1:8081)")
    parser.add_argument("--target", default=DEFAULT_TARGET, help=f"backend host:port (default {DEFAULT_TARGET})")
    parser.add_argument("--pid-file", default=DEFAULT_PID_FILE, help="where to record the pid when daemonised")
    parser.add_argument("--quiet", action="store_true", help="only report errors")
    args = parser.parse_args(argv[1:])

    listen_host, listen_port = split_endpoint(args.listen, "127.0.0.1")
    target_host, target_port = split_endpoint(args.target, "127.0.0.1")

    os.makedirs(os.path.dirname(os.path.abspath(args.pid_file)), exist_ok=True)
    with ForwardServer((listen_host, listen_port), ForwardHandler) as server:
        server.target = (target_host, target_port)
        if not args.quiet:
            print(f"[forward] {listen_host}:{listen_port} -> {target_host}:{target_port}", flush=True)
        # Always record the pid: `kill $(cat <pid-file>)` should work whether the process was
        # started with nohup or from a shell.
        with open(args.pid_file, "w", encoding="utf-8") as handle:
            handle.write(f"{os.getpid()}\n")
        if not args.quiet:
            print(f"[forward] pid {os.getpid()} recorded in {args.pid_file}", flush=True)

        def stop(_signum, _frame):
            # shutdown() must not run on the serve_forever thread, so hand it to a helper thread
            # and let the finally block below remove the pid file.
            threading.Thread(target=server.shutdown, daemon=True).start()

        for signame in ("SIGTERM", "SIGINT"):
            sig = getattr(signal, signame, None)
            if sig is not None:
                signal.signal(sig, stop)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            server.server_close()
            if os.path.isfile(args.pid_file):
                with open(args.pid_file, "r", encoding="utf-8") as handle:
                    if handle.read().strip() == str(os.getpid()):
                        os.unlink(args.pid_file)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
