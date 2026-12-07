#!/usr/bin/env bash
# P0 hardening verification: forced password change and token masking/reveal.
# Starts a fresh isolated instance (default port 8083) unless RESIDENT_URL is used.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="$ROOT/backend/target/mock-platform-backend.jar"
PORT="${HARDENING_PORT:-8083}"
BASE="${HARDENING_BASE_URL:-http://127.0.0.1:$PORT}"
TEMP_DIR="$(mktemp -d -t mock-hardening.XXXXXX)"
ADMIN_JAR="$(mktemp -t mock-hardening-admin.XXXXXX)"
USER2_JAR="$(mktemp -t mock-hardening-user2.XXXXXX)"
TEMP_PID=""
PASS=0
FAIL=0

ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
SECONDARY_USER="${MOCK_USER_USER:-user1}"
SECONDARY_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"
NEW_PASSWORD="${HARDENING_NEW_PASSWORD:-Hardening#2026x}"

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_true() {
  local desc="$1" actual="$2"
  if [[ "$actual" == "true" ]]; then ok "$desc"; else bad "$desc (expected true, got '$actual')"; fi
}
check_false() {
  local desc="$1" actual="$2"
  if [[ "$actual" == "false" ]]; then ok "$desc"; else bad "$desc (expected false, got '$actual')"; fi
}
check_absent() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (found '$needle')"; fi
}
check_present() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle')"; fi
}

cleanup() {
  if [[ -n "$TEMP_PID" ]] && kill -0 "$TEMP_PID" 2>/dev/null; then
    kill "$TEMP_PID" 2>/dev/null || true
    wait "$TEMP_PID" 2>/dev/null || true
  fi
  rm -f "$ADMIN_JAR" "$USER2_JAR"
  rm -rf "$TEMP_DIR"
}
trap cleanup EXIT

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for this verification script." >&2
  exit 1
fi
if [[ ! -f "$JAR" ]]; then
  echo "backend jar missing: $JAR (run ./start.sh first)" >&2
  exit 1
fi
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "port $PORT is already in use; set HARDENING_PORT to a free port." >&2
  exit 1
fi

echo "== Start isolated instance on $PORT (fresh H2) =="
MOCK_ADMIN_USER="$ADMIN_USER" MOCK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
MOCK_USER_USER="$SECONDARY_USER" MOCK_USER_PASSWORD="$SECONDARY_PASSWORD" \
MOCK_CORS_ALLOWED_ORIGINS="http://localhost:5173,http://127.0.0.1:5173,http://localhost:5174,http://127.0.0.1:5174" \
java -jar "$JAR" \
  --server.port="$PORT" --server.address=127.0.0.1 \
  --spring.datasource.url="jdbc:h2:file:$TEMP_DIR/mockdb" \
  > "$TEMP_DIR/backend.log" 2>&1 &
TEMP_PID=$!
ready=0
for _ in $(seq 1 60); do
  sleep 1
  if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then ready=1; break; fi
done
if [[ "$ready" != "1" ]]; then
  echo "temporary instance did not start"
  tail -30 "$TEMP_DIR/backend.log" | sed 's/^/    /'
  exit 1
fi
ok "temporary instance is healthy"

echo "== First login and forced password change =="
login_body="$(command curl -sS -c "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/auth/login")"
check_true "login response has mustChangePassword=true" "$(echo "$login_body" | jq -r '.mustChangePassword // false')"
check_absent "login response does not contain a token" "$login_body" '"agentToken"'
check_absent "login response does not contain the admin password" "$login_body" "$ADMIN_PASSWORD"

code="$(command curl -sS -o "$TEMP_DIR/blocked.json" -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects")"
check_code "project list is blocked before password change" "$code" 403
check_eq "blocked response uses PASSWORD_CHANGE_REQUIRED" \
  "$(jq -r '.code // empty' "$TEMP_DIR/blocked.json")" "PASSWORD_CHANGE_REQUIRED"

code="$(command curl -sS -o "$TEMP_DIR/me.json" -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/auth/me")"
check_code "/api/auth/me stays available" "$code" 200
check_true "/api/auth/me reports authenticated" "$(jq -r '.authenticated // false' "$TEMP_DIR/me.json")"
check_true "/api/auth/me reports mustChangePassword" "$(jq -r '.mustChangePassword // false' "$TEMP_DIR/me.json")"

code="$(command curl -sS -o "$TEMP_DIR/tokens-anon.json" -w '%{http_code}' "$BASE/api/projects/1/tokens")"
check_code "anonymous token reveal is rejected" "$code" 401

echo "== Password policy =="
code="$(command curl -sS -o "$TEMP_DIR/weak.json" -w '%{http_code}' -b "$ADMIN_JAR" \
  -H 'Content-Type: application/json' \
  -d "{\"oldPassword\":\"$ADMIN_PASSWORD\",\"newPassword\":\"short\"}" \
  "$BASE/api/auth/change-password")"
check_code "weak password is rejected" "$code" 400

code="$(command curl -sS -o "$TEMP_DIR/default.json" -w '%{http_code}' -b "$ADMIN_JAR" \
  -H 'Content-Type: application/json' \
  -d "{\"oldPassword\":\"$ADMIN_PASSWORD\",\"newPassword\":\"admin123\"}" \
  "$BASE/api/auth/change-password")"
check_code "default password cannot be reused" "$code" 400

code="$(command curl -sS -o "$TEMP_DIR/wrong-old.json" -w '%{http_code}' -b "$ADMIN_JAR" \
  -H 'Content-Type: application/json' \
  -d "{\"oldPassword\":\"definitely-wrong\",\"newPassword\":\"$NEW_PASSWORD\"}" \
  "$BASE/api/auth/change-password")"
check_code "wrong current password is rejected" "$code" 400

code="$(command curl -sS -o "$TEMP_DIR/change.json" -w '%{http_code}' -b "$ADMIN_JAR" \
  -H 'Content-Type: application/json' \
  -d "{\"oldPassword\":\"$ADMIN_PASSWORD\",\"newPassword\":\"$NEW_PASSWORD\"}" \
  "$BASE/api/auth/change-password")"
check_code "strong password change succeeds" "$code" 200
check_false "change response clears mustChangePassword" "$(jq -r '.mustChangePassword' "$TEMP_DIR/change.json")"

new_login="$(command curl -sS -o "$TEMP_DIR/new-login.json" -w '%{http_code}' -c "$TEMP_DIR/new.cookie" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$NEW_PASSWORD\"}" "$BASE/api/auth/login")"
check_code "new password logs in" "$new_login" 200
check_false "new login no longer requires a change" \
  "$(jq -r '.mustChangePassword' "$TEMP_DIR/new-login.json")"

old_login="$(command curl -sS -o /dev/null -w '%{http_code}' \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/auth/login")"
check_code "old password is invalid after the change" "$old_login" 401

code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects")"
check_code "existing session can use the API after the change" "$code" 200

echo "== Masked project list and explicit token reveal =="
projects="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects")"
project_id="$(echo "$projects" | jq -r '.[0].id // empty')"
project_code="$(echo "$projects" | jq -r '.[0].code // empty')"
if [[ -z "$project_id" ]]; then
  bad "no project available for token checks"
else
  check_absent "project list has no full agentToken field" "$projects" '"agentToken":'
  check_absent "project list has no full mockToken field" "$projects" '"mockToken":'
  check_eq "project list exposes a masked agent token" \
    "$(echo "$projects" | jq -r '.[0].agentTokenMasked // empty' | grep -cE '^\*{4}[0-9a-fA-F]{4}$')" "1"
  check_eq "project list exposes a masked mock token" \
    "$(echo "$projects" | jq -r '.[0].mockTokenMasked // empty' | grep -cE '^\*{4}[0-9a-fA-F]{4}$')" "1"
  check_true "project list exposes agentTokenEnabled" "$(echo "$projects" | jq -r '.[0].agentTokenEnabled // false')"

  tokens="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$project_id/tokens")"
  agent_token="$(echo "$tokens" | jq -r '.agentToken // empty')"
  mock_token="$(echo "$tokens" | jq -r '.mockToken // empty')"
  check_eq "token endpoint returns a 64-char agent token" "${#agent_token}" "64"
  check_eq "token endpoint returns a 64-char mock token" "${#mock_token}" "64"
  check_eq "token endpoint matches the masked suffix" \
    "$(echo "$projects" | jq -r '.[0].agentTokenMasked')" "****${agent_token: -4}"
  check_absent "project list does not contain the full agent token" "$projects" "$agent_token"
  check_absent "project list does not contain the full mock token" "$projects" "$mock_token"

  user2_code="$(command curl -sS -o /dev/null -w '%{http_code}' -c "$USER2_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$SECONDARY_USER\",\"password\":\"$SECONDARY_PASSWORD\"}" "$BASE/api/auth/login")"
  check_code "secondary account logs in" "$user2_code" 200
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$USER2_JAR" \
    "$BASE/api/projects/$project_id/tokens")"
  check_code "non-owner cannot reveal tokens" "$code" 403

  echo "== Rotate / disable / enable still work =="
  rotate_body="$(command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$project_id/agent-token/rotate")"
  check_absent "rotate response does not contain the full token field" "$rotate_body" '"agentToken":'
  check_present "rotate response still carries masked status" "$rotate_body" '"agentTokenMasked"'
  rotated="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$project_id/tokens")"
  new_token="$(echo "$rotated" | jq -r '.agentToken // empty')"
  if [[ -n "$new_token" && "$new_token" != "$agent_token" ]]; then ok "rotate issues a new token"; else bad "rotate did not change the token"; fi
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $agent_token" \
    "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "rotated-away token is rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" \
    "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "rotated token is accepted" "$code" 200

  command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$project_id/agent-token/disable" >/dev/null
  disabled="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$project_id/tokens")"
  check_eq "disable is reflected by the token endpoint" "$(echo "$disabled" | jq -r '.agentTokenEnabled')" "false"
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" \
    "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "disabled token is rejected" "$code" 401

  command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$project_id/agent-token/enable" >/dev/null
  enab="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$project_id/tokens")"
  check_eq "enable is reflected by the token endpoint" "$(echo "$enab" | jq -r '.agentTokenEnabled')" "true"
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" \
    "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "re-enabled token is accepted" "$code" 200

  echo "== Token values never reach logs =="
  command curl -sS "$BASE/mock/$project_code/log-leak-probe?token=$mock_token" >/dev/null
  logs="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$project_id/logs?size=20")"
  check_present "query token is masked in diagnostics" "$logs" 'token=***'
  check_absent "mock token is absent from logs" "$logs" "$mock_token"
  check_absent "agent token is absent from logs" "$logs" "$new_token"
  check_absent "password is absent from backend log" "$(cat "$TEMP_DIR/backend.log")" "$NEW_PASSWORD"
  check_absent "mock token is absent from backend log" "$(cat "$TEMP_DIR/backend.log")" "$mock_token"
fi

if [[ -n "${RESIDENT_URL:-}" ]]; then
  echo "== Resident instance checks ($RESIDENT_URL) =="
  resident_jar="$(mktemp -t mock-resident.XXXXXX)"
  resident_body="$(command curl -sS -c "$resident_jar" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$RESIDENT_URL/api/auth/login")"
  check_true "resident login reports mustChangePassword=true" \
    "$(echo "$resident_body" | jq -r '.mustChangePassword // false')"
  code="$(command curl -sS -o "$TEMP_DIR/resident-blocked.json" -w '%{http_code}' -b "$resident_jar" \
    "$RESIDENT_URL/api/projects")"
  check_code "resident API is locked until the password is changed" "$code" 403
  check_eq "resident lock uses PASSWORD_CHANGE_REQUIRED" \
    "$(jq -r '.code // empty' "$TEMP_DIR/resident-blocked.json")" "PASSWORD_CHANGE_REQUIRED"
  code="$(command curl -sS -o /dev/null -w '%{http_code}' "$RESIDENT_URL/api/projects/1/tokens")"
  check_code "resident anonymous token reveal is rejected" "$code" 401
  rm -f "$resident_jar"
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
exit $((FAIL ? 1 : 0))
