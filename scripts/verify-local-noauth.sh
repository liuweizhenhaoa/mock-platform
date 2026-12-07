#!/usr/bin/env bash
# Local no-login mode and authentication-gate verification.
# Starts isolated instances (default ports 8095-8098) with fresh H2 databases.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="$ROOT/backend/target/mock-platform-backend.jar"
BASE_PORT="${LOCAL_PORT:-8095}"
GATE_PORT="${GATE_PORT:-8096}"
TEMP_AUTH_PORT="${TEMP_AUTH_PORT:-8097}"
CONFIG_AUTH_PORT="${CONFIG_AUTH_PORT:-8098}"
TEMP_DIR="$(mktemp -d -t mock-local-mode.XXXXXX)"
COOKIE="$(mktemp -t mock-local-cookie.XXXXXX)"
PASS=0
FAIL=0
PIDS=()

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle'; actual: ${text:0:200})"; fi
}
check_absent() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (found '$needle')"; fi
}

cleanup() {
  for pid in "${PIDS[@]:-}"; do
    [[ -z "$pid" ]] && continue
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  done
  rm -f "$COOKIE"
  rm -rf "$TEMP_DIR"
}
trap cleanup EXIT

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for this verification script." >&2
  exit 1
fi
if [[ ! -f "$JAR" ]]; then
  echo "backend jar missing: $JAR (run ./start.sh or mvn package first)" >&2
  exit 1
fi
for port in "$BASE_PORT" "$GATE_PORT" "$TEMP_AUTH_PORT" "$CONFIG_AUTH_PORT"; do
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "port $port is already in use; set LOCAL_PORT/GATE_PORT/TEMP_AUTH_PORT/CONFIG_AUTH_PORT" >&2
    exit 1
  fi
done

start_local() {
  local port="$1" db="$2" log="$3"
  (
    unset MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
    export MOCK_CORS_ALLOWED_ORIGINS="http://localhost:5173,http://127.0.0.1:5173,http://localhost:4191,http://127.0.0.1:4191"
    exec java -jar "$JAR" --server.port="$port" --server.address=127.0.0.1 \
      --spring.datasource.url="jdbc:h2:file:$db"
  ) >"$log" 2>&1 &
  echo $!
}

start_with() {
  # start_with <port> <db> <log> <key=value>...
  local port="$1" db="$2" log="$3"; shift 3
  (
    unset MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
    export "$@"
    exec java -jar "$JAR" --server.port="$port" --server.address=127.0.0.1 \
      --spring.datasource.url="jdbc:h2:file:$db"
  ) >"$log" 2>&1 &
  echo $!
}

wait_ready() {
  local base="$1" pid="$2" log="$3"
  for _ in $(seq 1 60); do
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "instance exited before becoming ready"; tail -30 "$log" | sed 's/^/    /'; return 1
    fi
    if command curl -sf "$base/api/health" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "instance did not become ready"; tail -30 "$log" | sed 's/^/    /'; return 1
}

echo "== Local single-user mode (port $BASE_PORT) =="
LOCAL_BASE="http://127.0.0.1:$BASE_PORT"
LOCAL_LOG="$TEMP_DIR/local.log"
LOCAL_PID="$(start_local "$BASE_PORT" "$TEMP_DIR/localdb" "$LOCAL_LOG")"
PIDS+=("$LOCAL_PID")
wait_ready "$LOCAL_BASE" "$LOCAL_PID" "$LOCAL_LOG" || exit 1

me="$(command curl -sS "$LOCAL_BASE/api/auth/me")"
check_eq "local mode is reported" "$(echo "$me" | jq -r '.mode')" "local"
check_eq "local identity username" "$(echo "$me" | jq -r '.username')" "local"
check_eq "local identity display name" "$(echo "$me" | jq -r '.displayName')" "本机用户"
check_eq "local identity is authenticated without login" "$(echo "$me" | jq -r '.authenticated')" "true"
check_eq "local identity has admin role" "$(echo "$me" | jq -r '.roles[0]')" "ROLE_ADMIN"
check_eq "local mode reports authEnabled=false" "$(echo "$me" | jq -r '.authEnabled')" "false"

code="$(command curl -sS -o "$TEMP_DIR/projects.json" -w '%{http_code}' "$LOCAL_BASE/api/projects")"
check_code "project list works without login" "$code" 200
check_eq "seeded project owner is local" "$(jq -r '.[] | select(.code=="DEMO") | .owner' "$TEMP_DIR/projects.json")" "local"
check_eq "seeded project createdBy is local" "$(jq -r '.[] | select(.code=="DEMO") | .createdBy' "$TEMP_DIR/projects.json")" "local"

suffix="$RANDOM$RANDOM"
create_json="$(command curl -sS -H 'Content-Type: application/json' \
  -d "{\"code\":\"LOCAL$suffix\",\"name\":\"local audit probe\",\"description\":\"local mode\"}" \
  -X POST "$LOCAL_BASE/api/projects")"
new_project="$(echo "$create_json" | jq -r '.id // empty')"
check_eq "created project owner is local" "$(echo "$create_json" | jq -r '.owner')" "local"
check_eq "created project createdBy is local" "$(echo "$create_json" | jq -r '.createdBy')" "local"
check_eq "created project updatedBy is local" "$(echo "$create_json" | jq -r '.updatedBy')" "local"
if [[ -z "$new_project" ]]; then
  bad "could not create local probe project"; echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
update_json="$(command curl -sS -H 'Content-Type: application/json' \
  -d "{\"code\":\"LOCAL$suffix\",\"name\":\"local audit probe v2\",\"description\":\"local mode\"}" \
  -X PUT "$LOCAL_BASE/api/projects/$new_project")"
check_eq "updated project updatedBy is local" "$(echo "$update_json" | jq -r '.updatedBy')" "local"

rule_json="$(command curl -sS -H 'Content-Type: application/json' \
  -d '{"name":"local-rule","path":"/local/rule","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"ok","delayMs":0,"priority":0,"enabled":true}' \
  -X POST "$LOCAL_BASE/api/projects/$new_project/http-rules")"
rule_id="$(echo "$rule_json" | jq -r '.id // empty')"
check_eq "rule createdBy is local" "$(echo "$rule_json" | jq -r '.createdBy')" "local"
if [[ -n "$rule_id" && "$rule_id" != "null" ]]; then
  rule_update="$(command curl -sS -H 'Content-Type: application/json' \
    -d '{"name":"local-rule-v2","path":"/local/rule","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"ok","delayMs":0,"priority":0,"enabled":true}' \
    -X PUT "$LOCAL_BASE/api/http-rules/$rule_id")"
  check_eq "rule updatedBy is local" "$(echo "$rule_update" | jq -r '.updatedBy')" "local"
else
  bad "could not create local probe rule"
fi

echo "== Local mode reverse-proxy guard =="
code="$(command curl -sS -o "$TEMP_DIR/host.json" -w '%{http_code}' -H 'Host: evil.example' "$LOCAL_BASE/api/projects")"
check_code "forged Host is rejected" "$code" 403
check_eq "forged Host error code" "$(jq -r '.code' "$TEMP_DIR/host.json")" "LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED"
check_contains "forged Host error message" "$(jq -r '.message' "$TEMP_DIR/host.json")" "请开启认证后从外部访问"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'X-Forwarded-For: 203.0.113.9' "$LOCAL_BASE/api/projects")"
check_code "X-Forwarded-For is rejected" "$code" 403
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "Host: localhost:$BASE_PORT" "$LOCAL_BASE/api/projects")"
check_code "localhost Host is accepted" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "Host: [::1]:$BASE_PORT" "$LOCAL_BASE/api/projects")"
check_code "[::1] Host is accepted" "$code" 200

echo "== CSRF origin guard =="
csrf_code="$(command curl -sS -o "$TEMP_DIR/csrf.json" -w '%{http_code}' -H 'Origin: http://evil.example' \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"CSRF$suffix\",\"name\":\"csrf probe\"}" \
  -X POST "$LOCAL_BASE/api/projects")"
check_code "cross-site Origin on POST is rejected" "$csrf_code" 403
check_eq "cross-site Origin error code" "$(jq -r '.code' "$TEMP_DIR/csrf.json")" "CSRF_ORIGIN_REJECTED"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'Origin: http://localhost:4191' \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"CSRFLOCAL$suffix\",\"name\":\"csrf local probe\"}" \
  -X POST "$LOCAL_BASE/api/projects")"
check_code "loopback Origin on POST is accepted" "$code" 201

echo "== Local mode has no cross-project boundary =="
code="$(command curl -sS -o /dev/null -w '%{http_code}' "$LOCAL_BASE/api/projects/$new_project")"
check_code "local identity can read any project" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' "$LOCAL_BASE/api/projects/$new_project/tokens")"
check_code "local identity can reveal project tokens" "$code" 200

echo "== Token masking and auth endpoints in local mode =="
projects="$(command curl -sS "$LOCAL_BASE/api/projects")"
check_absent "project list has no full agentToken field" "$projects" '"agentToken":'
check_absent "project list has no full mockToken field" "$projects" '"mockToken":'
check_eq "project list exposes masked token suffix" "$(echo "$projects" | jq -r '.[0].agentTokenMasked' | grep -cE '^\*{4}[0-9a-fA-F]{4}$')" "1"
tokens="$(command curl -sS "$LOCAL_BASE/api/projects/$new_project/tokens")"
token="$(echo "$tokens" | jq -r '.agentToken')"
check_eq "explicit token reveal still returns 64 chars" "${#token}" "64"
check_absent "project list does not contain the full token" "$projects" "$token"
code="$(command curl -sS -o "$TEMP_DIR/login-local.json" -w '%{http_code}' \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"whatever"}' -X POST "$LOCAL_BASE/api/auth/login")"
check_code "login is disabled in local mode" "$code" 400
check_eq "local login error code" "$(jq -r '.code' "$TEMP_DIR/login-local.json")" "AUTH_DISABLED"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"oldPassword":"x","newPassword":"LongEnough#2026"}' -X POST "$LOCAL_BASE/api/auth/change-password")"
check_code "change-password is rejected in local mode" "$code" 400
logout="$(command curl -sS -X POST "$LOCAL_BASE/api/auth/logout")"
check_eq "logout is a no-op in local mode" "$(echo "$logout" | jq -r '.mode')" "local"

kill "$LOCAL_PID" 2>/dev/null || true
wait "$LOCAL_PID" 2>/dev/null || true

echo "== Non-loopback bind without credentials must fail =="
GATE_LOG="$TEMP_DIR/gate.log"
(
  unset MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
  exec java -jar "$JAR" --server.port="$GATE_PORT" --server.address=0.0.0.0 \
    --spring.datasource.url="jdbc:h2:file:$TEMP_DIR/gatedb"
) >"$GATE_LOG" 2>&1 &
GATE_PID=$!
PIDS+=("$GATE_PID")
exited=0
for _ in $(seq 1 40); do
  if ! kill -0 "$GATE_PID" 2>/dev/null; then exited=1; break; fi
  sleep 1
done
if [[ "$exited" == "1" ]]; then
  ok "non-loopback bind without credentials exits"
  check_contains "startup failure explains the safe options" "$(cat "$GATE_LOG")" "Refusing to start in local no-login mode on non-loopback address"
else
  bad "non-loopback bind without credentials stayed up"
  kill "$GATE_PID" 2>/dev/null || true
fi
wait "$GATE_PID" 2>/dev/null || true

echo "== Explicit authentication without a configured password (port $TEMP_AUTH_PORT) =="
TEMP_BASE="http://127.0.0.1:$TEMP_AUTH_PORT"
TEMP_LOG="$TEMP_DIR/temp-auth.log"
TEMP_PID="$(start_with "$TEMP_AUTH_PORT" "$TEMP_DIR/tempdb" "$TEMP_LOG" MOCK_AUTH_ENABLED=true)"
PIDS+=("$TEMP_PID")
wait_ready "$TEMP_BASE" "$TEMP_PID" "$TEMP_LOG" || exit 1

code="$(command curl -sS -o /dev/null -w '%{http_code}' "$TEMP_BASE/api/projects")"
check_code "explicit auth mode rejects anonymous API access" "$code" 401
temp_password="$(grep -oE "Temporary password for 'admin': [A-Za-z0-9]+" "$TEMP_LOG" | head -1 | awk '{print $NF}')"
if [[ -n "$temp_password" ]]; then
  ok "temporary password is logged for first-run setup"
else
  bad "temporary password was not found in the startup log"
fi
login_json="$(command curl -sS -c "$COOKIE" -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$temp_password\"}" "$TEMP_BASE/api/auth/login")"
check_eq "temporary password login is authenticated" "$(echo "$login_json" | jq -r '.authenticated')" "true"
check_eq "temporary password forces a change" "$(echo "$login_json" | jq -r '.mustChangePassword')" "true"
code="$(command curl -sS -o "$TEMP_DIR/blocked.json" -w '%{http_code}' -b "$COOKIE" "$TEMP_BASE/api/projects")"
check_code "API is blocked until the temporary password changes" "$code" 403
check_eq "forced change code" "$(jq -r '.code' "$TEMP_DIR/blocked.json")" "PASSWORD_CHANGE_REQUIRED"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE" -H 'Content-Type: application/json' \
  -d "{\"oldPassword\":\"$temp_password\",\"newPassword\":\"LocalAuth#2026x\"}" \
  -X POST "$TEMP_BASE/api/auth/change-password")"
check_code "temporary password can be replaced" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE" "$TEMP_BASE/api/projects")"
check_code "API works after the password change" "$code" 200
kill "$TEMP_PID" 2>/dev/null || true
wait "$TEMP_PID" 2>/dev/null || true

echo "== Configured account requires login (port $CONFIG_AUTH_PORT) =="
CONFIG_BASE="http://127.0.0.1:$CONFIG_AUTH_PORT"
CONFIG_LOG="$TEMP_DIR/config-auth.log"
CONFIG_PID="$(start_with "$CONFIG_AUTH_PORT" "$TEMP_DIR/configdb" "$CONFIG_LOG" \
  MOCK_ADMIN_PASSWORD='Configured#2026x')"
PIDS+=("$CONFIG_PID")
wait_ready "$CONFIG_BASE" "$CONFIG_PID" "$CONFIG_LOG" || exit 1

code="$(command curl -sS -o /dev/null -w '%{http_code}' "$CONFIG_BASE/api/projects")"
check_code "configured account rejects anonymous API access" "$code" 401
login_json="$(command curl -sS -c "$COOKIE" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"Configured#2026x"}' "$CONFIG_BASE/api/auth/login")"
check_eq "configured account login succeeds" "$(echo "$login_json" | jq -r '.authenticated')" "true"
check_eq "configured password does not force a change" "$(echo "$login_json" | jq -r '.mustChangePassword')" "false"
check_eq "auth mode is reported" "$(echo "$login_json" | jq -r '.mode')" "authenticated"
check_eq "authenticated display name" "$(echo "$login_json" | jq -r '.displayName')" "admin"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE" "$CONFIG_BASE/api/projects")"
check_code "authenticated API access succeeds" "$code" 200

kill "$CONFIG_PID" 2>/dev/null || true
wait "$CONFIG_PID" 2>/dev/null || true

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
