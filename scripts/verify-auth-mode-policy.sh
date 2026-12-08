#!/usr/bin/env bash
# Authentication is opt-in: a persisted app_users row must never enable login by itself.
#
# Starts isolated instances on a temp port/database only (never the resident 8081/5173):
#   1. create an account explicitly, then stop;
#   2. restart the same database with no auth configuration -> local mode;
#   3. restart with MOCK_AUTH_ENABLED=true -> authenticated again, old account still usable;
#   4. non-loopback bind without configuration -> startup refused.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PORT="${AUTH_POLICY_PORT:-18091}"
BASE="http://127.0.0.1:$PORT"
WORK="$(mktemp -d -t mock-auth-policy.XXXXXX)"
DB="$WORK/db/mockdb"
LOG="$WORK/backend.log"
PASS=0
FAIL=0
PID=""

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle')"; fi
}

stop_instance() {
  if [[ -n "${PID:-}" ]]; then
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
    PID=""
  fi
  for _ in $(seq 1 20); do
    lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1 || return 0
    sleep 1
  done
}

cleanup() {
  stop_instance
  rm -rf "$WORK"
}
trap cleanup EXIT

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for this verification script." >&2
  exit 1
fi
JAR="$ROOT/backend/target/mock-platform-backend.jar"
if [[ ! -f "$JAR" ]]; then
  echo "backend jar missing: $JAR (run ./start.sh or mvn package first)" >&2
  exit 1
fi
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "port $PORT is already in use; set AUTH_POLICY_PORT" >&2
  exit 1
fi

start_instance() { # start_instance [KEY=VALUE ...]
  stop_instance
  : > "$LOG"
  (
    unset MOCK_ADMIN_USER MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD \
      MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
    for assignment in "$@"; do export "$assignment"; done
    exec java -jar "$JAR" --server.port="$PORT" --server.address=127.0.0.1 \
      --spring.datasource.url="jdbc:h2:file:$DB"
  ) >"$LOG" 2>&1 &
  PID=$!
  for _ in $(seq 1 60); do
    if ! kill -0 "$PID" 2>/dev/null; then
      echo "instance exited before becoming ready"; tail -30 "$LOG" | sed 's/^/    /'; return 1
    fi
    if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "instance did not become ready"; tail -30 "$LOG" | sed 's/^/    /'; return 1
}

echo "== Seed a historical account with explicit credentials (port $PORT) =="
if ! start_instance 'MOCK_ADMIN_PASSWORD=History#2026x'; then
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
login="$(command curl -sS -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"History#2026x"}' -X POST "$BASE/api/auth/login")"
check_eq "explicit credentials enable authentication" "$(echo "$login" | jq -r '.authenticated')" "true"
check_eq "seeded account is authenticated mode" "$(echo "$login" | jq -r '.mode')" "authenticated"
stop_instance

echo "== Restart the same database without auth configuration =="
if ! start_instance; then
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
me="$(command curl -sS "$BASE/api/auth/me")"
check_eq "historical account no longer enables login" "$(echo "$me" | jq -r '.mode')" "local"
check_eq "local identity is used" "$(echo "$me" | jq -r '.username')" "local"
check_eq "local display name" "$(echo "$me" | jq -r '.displayName')" "本机用户"
check_eq "auth is reported disabled" "$(echo "$me" | jq -r '.authEnabled')" "false"
code="$(command curl -sS -o "$WORK/login.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"History#2026x"}' -X POST "$BASE/api/auth/login")"
check_eq "login endpoint is disabled in local mode" "$code" "400"
check_eq "login error code" "$(jq -r '.code' "$WORK/login.json")" "AUTH_DISABLED"
code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/projects")"
check_eq "local mode reads data without login" "$code" "200"
check_contains "startup explains that stored accounts are not a trigger" \
  "$(cat "$LOG")" "Historical accounts do not enable login"
stop_instance

echo "== Re-enable authentication explicitly on the same database =="
if ! start_instance 'MOCK_AUTH_ENABLED=true'; then
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/projects")"
check_eq "explicit flag rejects anonymous access" "$code" "401"
login="$(command curl -sS -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"History#2026x"}' -X POST "$BASE/api/auth/login")"
check_eq "historical account survives and can sign in" "$(echo "$login" | jq -r '.authenticated')" "true"
check_eq "explicit flag reports authenticated mode" "$(echo "$login" | jq -r '.mode')" "authenticated"
check_eq "configured password does not force a change" "$(echo "$login" | jq -r '.mustChangePassword')" "false"
stop_instance

echo "== Non-loopback bind without configuration is still refused =="
NB_LOG="$WORK/nonloopback.log"
(
  unset MOCK_ADMIN_USER MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD \
    MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
  exec java -jar "$JAR" --server.port="$PORT" --server.address=0.0.0.0 \
    --spring.datasource.url="jdbc:h2:file:$WORK/db/nonloopback"
) >"$NB_LOG" 2>&1 &
NB_PID=$!
exited=0
for _ in $(seq 1 40); do
  if ! kill -0 "$NB_PID" 2>/dev/null; then exited=1; break; fi
  sleep 1
done
if [[ "$exited" == "1" ]]; then
  ok "non-loopback bind without configuration exits"
  check_contains "startup failure names the safe options" \
    "$(cat "$NB_LOG")" "Refusing to start in local no-login mode on non-loopback address"
else
  bad "non-loopback bind without configuration stayed up"
  kill "$NB_PID" 2>/dev/null || true
fi
wait "$NB_PID" 2>/dev/null || true

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
