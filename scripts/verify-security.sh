#!/usr/bin/env bash
# Security verification: authentication, tenant isolation, audit columns, token lifecycle,
# /mock token gate on a transient non-loopback instance, CORS and bind address.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://localhost:8081}"
PORT="${BACKEND_PORT:-}"
if [[ -z "$PORT" ]]; then
  PORT="$(printf '%s' "$BASE" | sed -E 's#^[a-zA-Z]+://[^/:]+:([0-9]+).*#\1#')"
  if [[ ! "$PORT" =~ ^[0-9]+$ ]]; then
    PORT=8081
  fi
fi
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
USER2_USER="${MOCK_USER_USER:-user1}"
USER2_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"
JAR="$ROOT/backend/target/mock-platform-backend.jar"

ADMIN_JAR="$(mktemp -t mock-admin.XXXXXX)"
USER2_JAR="$(mktemp -t mock-user2.XXXXXX)"
TEMP_DIR="$(mktemp -d -t mock-8082.XXXXXX)"
TEMP_PID=""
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
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

cleanup() {
  if [[ -n "$TEMP_PID" ]] && kill -0 "$TEMP_PID" 2>/dev/null; then
    kill "$TEMP_PID" 2>/dev/null || true
    wait "$TEMP_PID" 2>/dev/null || true
  fi
  for entry in "${CLEANUP[@]:-}"; do
    [ -z "$entry" ] && continue
    local jar="${entry%%|*}" url="${entry#*|}"
    command curl -sS -b "$jar" -c "$jar" -X DELETE "$url" >/dev/null 2>&1 || true
  done
  rm -f "$ADMIN_JAR" "$USER2_JAR"
  rm -rf "$TEMP_DIR"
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
if [[ "$code" == "200" && "$(jq -r '.mustChangePassword // false' /tmp/mock-sec-login.json)" == "true" ]]; then
  echo "  [FAIL] admin must change the initial password before this suite can run."
  echo "         Use MOCK_SKIP_PASSWORD_CHANGE=true on a temporary instance, or change the password first."
  FAIL=$((FAIL + 1))
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi

me_body="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/auth/me")"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/auth/me")"
check_code "session works (/api/auth/me)" "$code" 200
check_eq "auth mode is reported" "$(echo "$me_body" | jq -r '.mode')" "authenticated"
check_eq "auth mode reports authEnabled=true" "$(echo "$me_body" | jq -r '.authEnabled')" "true"
check_eq "authenticated display name matches the login" "$(echo "$me_body" | jq -r '.displayName')" "$ADMIN_USER"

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
user2_json="$(command curl -sS -b "$USER2_JAR" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$user_code\",\"name\":\"sec user1 project\",\"description\":\"isolation probe\"}" \
  -X POST "$BASE/api/projects")"
user2_project="$(echo "$user2_json" | jq -r '.id // empty')"
if [[ -n "$user2_project" && "$user2_project" != "null" ]]; then
  CLEANUP+=("$USER2_JAR|$BASE/api/projects/$user2_project")
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects/$user2_project/http-rules")"
  check_code "admin can read another owner's project (cross-project ADMIN)" "$code" 200
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$ADMIN_JAR" "$BASE/api/projects/$user2_project/stats")"
  check_code "admin can read another owner's stats (cross-project ADMIN)" "$code" 200
  check_eq "admin sees the project with access=ADMIN" \
    "$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$user2_project" | jq -r '.access')" "ADMIN"

  echo "== Audit columns =="
  check_eq "project createdBy is user1" "$(echo "$user2_json" | jq -r '.createdBy')" "$USER2_USER"
  check_eq "project updatedBy is user1" "$(echo "$user2_json" | jq -r '.updatedBy')" "$USER2_USER"

  u2_rule_json="$(command curl -sS -b "$USER2_JAR" -H 'Content-Type: application/json' \
    -d '{"name":"user1-rule","path":"/sec/user1","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"user1","delayMs":0,"priority":0,"enabled":true}' \
    -X POST "$BASE/api/projects/$user2_project/http-rules")"
  u2_rule="$(echo "$u2_rule_json" | jq -r '.id // empty')"
  check_eq "rule createdBy is user1" "$(echo "$u2_rule_json" | jq -r '.createdBy')" "$USER2_USER"
  if [[ -n "$u2_rule" && "$u2_rule" != "null" ]]; then
    u2_updated_json="$(command curl -sS -b "$USER2_JAR" -H 'Content-Type: application/json' \
      -d '{"name":"user1-rule-updated","path":"/sec/user1","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"user1","delayMs":0,"priority":0,"enabled":true}' \
      -X PUT "$BASE/api/http-rules/$u2_rule")"
    check_eq "rule updatedBy is user1" "$(echo "$u2_updated_json" | jq -r '.updatedBy')" "$USER2_USER"
  else
    bad "could not create rule for audit check"
  fi
else
  bad "could not create project for secondary account"
fi

echo "== Agent token lifecycle =="
admin_token="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$admin_project/tokens" | jq -r '.agentToken // empty')"
project_code="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects" | jq -r '.[0].code')"
if [[ -z "$admin_token" ]]; then
  bad "admin project has no agent token"
else
  code="$(command curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules without token are rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'X-Agent-Token: wrong-token' "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules with wrong token are rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $admin_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "agent rules with correct token succeed" "$code" 200

  rotate_json="$(command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$admin_project/agent-token/rotate")"
  new_token="$(command curl -sS -b "$ADMIN_JAR" "$BASE/api/projects/$admin_project/tokens" | jq -r '.agentToken // empty')"
  if [[ -n "$new_token" && "$new_token" != "$admin_token" ]]; then
    ok "rotate issues a new agent token"
  else
    bad "rotate did not change the agent token"
  fi
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $admin_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "rotated-away old token is rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "rotated new token works" "$code" 200
  check_eq "rotate stamps updatedBy" "$(echo "$rotate_json" | jq -r '.updatedBy')" "$ADMIN_USER"
  if [[ "$(echo "$rotate_json" | jq -r '.updatedAt // empty')" != "" ]]; then
    ok "rotate updates updatedAt"
  else
    bad "rotate did not update updatedAt"
  fi

  command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$admin_project/agent-token/disable" >/dev/null
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "disabled token is rejected" "$code" 401
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" \
    -H 'Content-Type: application/json' \
    -d "{\"projectCode\":\"$project_code\",\"className\":\"x.Y\",\"methodName\":\"z\",\"args\":\"\",\"returned\":\"{}\"}" \
    -X POST "$BASE/api/agent/hits")"
  check_code "disabled token is rejected on hits" "$code" 401

  command curl -sS -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$admin_project/agent-token/enable" >/dev/null
  code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $new_token" "$BASE/api/agent/rules?projectCode=$project_code")"
  check_code "re-enabled token works again" "$code" 200
fi

echo "== Mock token on non-loopback instance (8082) =="
if [[ ! -f "$JAR" ]]; then
  bad "backend jar missing, cannot start transient 8082 instance"
elif lsof -nP -iTCP:8082 -sTCP:LISTEN >/dev/null 2>&1; then
  bad "port 8082 is already in use"
else
  MOCK_ADMIN_USER="$ADMIN_USER" MOCK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  MOCK_USER_USER="$USER2_USER" MOCK_USER_PASSWORD="$USER2_PASSWORD" \
  MOCK_SKIP_PASSWORD_CHANGE=true \
  java -jar "$JAR" \
    --server.port=8082 --server.address=0.0.0.0 --mock.require-token=true \
    --spring.datasource.url="jdbc:h2:file:$TEMP_DIR/mockdb" \
    > "$TEMP_DIR/backend.log" 2>&1 &
  TEMP_PID=$!
  ready=0
  for _ in $(seq 1 60); do
    sleep 1
    if command curl -sf "http://127.0.0.1:8082/api/health" >/dev/null 2>&1; then ready=1; break; fi
  done
  if [[ "$ready" != "1" ]]; then
    bad "transient 8082 instance did not start"
    tail -20 "$TEMP_DIR/backend.log" | sed 's/^/    /'
  else
    TEMP_COOKIE="$TEMP_DIR/cookie"
    command curl -sS -o /dev/null -c "$TEMP_COOKIE" -H 'Content-Type: application/json' \
      -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
      "http://127.0.0.1:8082/api/auth/login"
    temp_project_id="$(command curl -sS -b "$TEMP_COOKIE" "http://127.0.0.1:8082/api/projects" \
      | jq -r '.[0].id // empty')"
    temp_mock_token="$(command curl -sS -b "$TEMP_COOKIE" "http://127.0.0.1:8082/api/projects/$temp_project_id/tokens" \
      | jq -r '.mockToken // empty')"
    if [[ -z "$temp_mock_token" ]]; then
      bad "transient instance has no mockToken"
    else
      code="$(command curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:8082/mock/DEMO/api/users/1")"
      check_code "mock without token on non-loopback is rejected" "$code" 401
      code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $temp_mock_token" "http://127.0.0.1:8082/mock/DEMO/api/users/1")"
      check_code "mock with X-Mock-Token succeeds" "$code" 200
      code="$(command curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:8082/mock/DEMO/api/users/1?token=$temp_mock_token")"
      check_code "mock with ?token= succeeds" "$code" 200
      code="$(command curl -sS -o /dev/null -w '%{http_code}' -H 'X-Mock-Token: wrong-token' "http://127.0.0.1:8082/mock/DEMO/api/users/1")"
      check_code "mock with wrong token is rejected" "$code" 401
    fi
  fi
  kill "$TEMP_PID" 2>/dev/null || true
  wait "$TEMP_PID" 2>/dev/null || true
  TEMP_PID=""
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
