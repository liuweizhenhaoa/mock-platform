#!/usr/bin/env bash
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

stop_one() {
  local name="$1"
  local pidfile="logs/${name}.pid"
  if [ ! -f "$pidfile" ]; then
    echo "[stop] ${name}: no pid file"
    return
  fi
  local pid
  pid="$(cat "$pidfile")"
  if kill -0 "$pid" 2>/dev/null; then
    echo "[stop] stopping ${name} (pid ${pid})"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
      if ! kill -0 "$pid" 2>/dev/null; then
        break
      fi
      sleep 0.5
    done
    if kill -0 "$pid" 2>/dev/null; then
      echo "[stop] ${name} did not exit, sending SIGKILL"
      kill -9 "$pid" 2>/dev/null || true
    fi
  else
    echo "[stop] ${name}: process ${pid} is not running"
  fi
  rm -f "$pidfile"
}

stop_one frontend
stop_one backend
