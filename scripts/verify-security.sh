#!/usr/bin/env bash
# P0 security verification: authentication, tenant isolation, CORS, bind address, agent token.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://localhost:8081}"
PORT="${BACKEND_PORT:-8081}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
USER2_USER="${MOCK_USER_USER:-user1}"
USER2_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"

ADMIN_JAR="$(mktemp -t mock-admin.XXXXXX)"
USER2_JAR="$(mktemp -t mock-user2.XXXXXX)"
PASS=0
FAIL=0
CLEANUP=()

ok()   { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad()  { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

cleanup() {
  for entry in "${CLEANUP[@]:-}"; do
    [ -z "$entry" ] && continue
    local jar="${entry%%|*}" url="${entry#*|}"
    command curl -sS -b "$jar" -c "$jar" -X DELETE "$url" >/dev/null 2>&1 || true
  done
  rm -f "$ADMIN_JAR" "$USER2_JAR"
}
trap cleanup EXIT

login() { # jar user password -> http code
  command curl -sS -o /tmp/mock-sec-login.json -w '%{http_code}' -c "$1" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$2\",\"password\":\"$3\"}" "$BASE/api/auth/login"
}

echo "== Authentication =="
code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/projects")"
check_code "unauthenticated /api/projects is rejected" "$code" 401

code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/swagger-ui/index.html")"
check_code "anonymous swagger-ui is rejected" "$code" 401 403

code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/h2-console/")"
check_code "H2 console is disabled/denied" "$code" 401 403 404

code="$(login "$ADMIN_JAR" "$ADMIN_USER" "definitely-wrong-password")"
check_code "wrong password is rejected" "$code" 401

code="$(login "$ADMIN_JAR" "$ADMIN_USER" "$ADMIN_PASSWORD")"
check_code "admin login succeeds" "$code" 200

code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/auth/me")"
check_code "session works (/api/auth/me)" "$code" 200

code="$(login "$USER2_JAR" "$USER2_USER" "$USER2_PASSWORD")"
if [[ "$code" != "200" ]]; then
  echo "  [FAIL] secondary account '$USER2_USER' cannot log in (HTTP $code)."
  echo "         Start the backend with MOCK_USER_USER / MOCK_USER_PASSWORD set."
  FAIL=$((FAIL + 1))
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "secondary account login succeeds (HTTP 200)"

echo "== Tenant isolation =="
admin_project="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects" | jq -r '.[0].id // empty')"
if [[ -z "$admin_project" ]]; then
  echo "  [FAIL] admin has no project"; FAIL=$((FAIL + 1))
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi

rule_payload='{"name":"sec-probe","path":"/sec/probe","method":"GET","statusCode":200,"contentType":"application/json","responseBody":"{\"probe\":true}","delayMs":0,"priority":0,"enabled":true}'
admin_rule="$(command curl -sS -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "$rule_payload" -X POST "$BASE/api/projects/$admin_project/http-rules" | jq -r '.id // empty')"
if [[ -z "$admin_rule" ]]; then
  echo "  [FAIL] could not create probe rule as admin"; FAIL=$((FAIL + 1))
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
CLEANUP+=("$ADMIN_JAR|$BASE/api/http-rules/$admin_rule")

code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$USER2_JAR" "$BASE/api/projects/$admin_project/http-rules")"
check_code "user1 cannot read admin project rules" "$code" 403 404

code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$USER2_JAR" \
  -H 'Content-Type: application/json' \
  -d '{"name":"hijack","path":"/sec/hijack","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"x","delayMs":0,"priority":0,"enabled":true}' \
  -X PUT "$BASE/api/http-rules/$admin_rule")"
check_code "user1 cannot modify admin rule by global id" "$code" 403 404

user_code="SEC$RANDOM"
user2_project="$(command curl -sS -b "$USER2_JAR" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$user_code\",\"name\":\"sec user1 project\",\"description\":\"isolation probe\"}" \
  -X POST "$BASE/api/projects" | jq -r '.id // empty')"
if [[ -n "$user2_project" && "$user2_project" != "null" ]]; then
  CLEANUP+=("$USER2_JAR|$BASE/api/projects/$user2_project")
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects/$user2_project/http-rules")"
  check_code "admin cannot read another owner's project" "$code" 403 404
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects/$user2_project/stats")"
  check_code "admin cannot read another owner's stats" "$code" 403 404
else
  bad "could not create project for secondary account"
fi

echo "== Agent token =="
admin_token="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects" | jq -r '.[0].agentToken // empty')"
if [[ -z "$admin_token" ]]; then
  bad "admin project has no agent token"
else
  project_code="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects" | jq -r '.[0].code')"
  code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules without token are rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'X-Agent-Token: wrong-token' "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules with wrong token are rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $admin_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules with correct token succeed" "$code" 200
fi

echo "== CORS =="
cors_headers="$(command curl -sS -D - -o /dev/null -X OPTIONS "$BASE/api/projects" \
  -H 'Origin: http://evil.example' -H 'Access-Control-Request-Method: GET')"
if echo "$cors_headers" | grep -qi '^access-control-allow-origin:'; then
  bad "preflight from invalid origin was accepted"
else
  ok "preflight from invalid origin is rejected"
fi

cors_headers="$(command curl -sS -D - -o /dev/null -X OPTIONS "$BASE/api/projects" \
  -H 'Origin: http://localhost:5173' -H 'Access-Control-Request-Method: GET')"
if echo "$cors_headers" | grep -qi '^access-control-allow-origin: http://localhost:5173'; then
  ok "preflight from allowed origin is accepted"
else
  bad "preflight from http://localhost:5173 was not allowed"
fi

echo "== Bind address =="
if ! command -v lsof >/dev/null 2>&1; then
  bad "lsof unavailable, cannot verify bind address"
else
  listeners="$(lsof -nP -iTCP:"$PORT" -sTCP:LISTEN 2>/dev/null | tail -n +2)"
  if [[ -z "$listeners" ]]; then
    bad "nothing is listening on port $PORT"
  else
    if echo "$listeners" | grep -qE "[[:space:]]\*:$PORT"; then
      bad "backend listens on all interfaces (*:$PORT)"
    elif echo "$listeners" | grep -q "127.0.0.1:$PORT"; then
      ok "backend listens on 127.0.0.1:$PORT only"
    else
      bad "unexpected listener addresses: $listeners"
    fi
  fi
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
