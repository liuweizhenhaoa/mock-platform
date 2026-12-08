#!/usr/bin/env bash
# P0 hardening verification: forced password change and credential exposure.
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
check_absent "login response does not leak credential fields" "$login_body" '"agentToken"'
check_absent "login response does not contain the admin password" "$login_body" "$ADMIN_PASSWORD"

code="$(command curl -sS -o "$TEMP_DIR/blocked.json" -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects")"
check_code "project list is blocked before password change" "$code" 403
check_eq "blocked response uses PASSWORD_CHANGE_REQUIRED" \
  "$(jq -r '.code // empty' "$TEMP_DIR/blocked.json")" "PASSWORD_CHANGE_REQUIRED"

code="$(command curl -sS -o "$TEMP_DIR/me.json" -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/auth/me")"
check_code "/api/auth/me stays available" "$code" 200
check_true "/api/auth/me reports authenticated" "$(jq -r '.authenticated // false' "$TEMP_DIR/me.json")"
check_true "/api/auth/me reports mustChangePassword" "$(jq -r '.mustChangePassword // false' "$TEMP_DIR/me.json")"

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

echo "== Project list omits credential material =="
projects="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects")"
project_id="$(echo "$projects" | jq -r '.[0].id // empty')"
if [[ -z "$project_id" ]]; then
  bad "no project available for credential checks"
else
  check_absent "project list has no agentToken field" "$projects" '"agentToken":'
  check_absent "project list has no mockToken field" "$projects" '"mockToken":'
  check_absent "project list has no masked agent token" "$projects" '"agentTokenMasked"'
  check_absent "project list has no masked mock token" "$projects" '"mockTokenMasked"'
  check_absent "password is absent from backend log" "$(cat "$TEMP_DIR/backend.log")" "$NEW_PASSWORD"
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
  rm -f "$resident_jar"
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
exit $((FAIL ? 1 : 0))
