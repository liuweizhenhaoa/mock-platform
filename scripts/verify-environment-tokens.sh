#!/usr/bin/env bash
# Environment-bound mock and agent tokens: generation/reveal/rotation/revocation,
# cross-environment rejection, compatibility project tokens, and owner-only management.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="$ROOT/backend/target/mock-platform-backend.jar"
PORT="${TOKEN_TEST_PORT:-18082}"
BASE="http://127.0.0.1:$PORT"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
SECONDARY_USER="${MOCK_USER_USER:-user1}"
SECONDARY_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"
TEMP_DIR="$(mktemp -d -t mock-token-verify.XXXXXX)"
ADMIN_JAR="$TEMP_DIR/admin.cookie"
SECONDARY_JAR="$TEMP_DIR/secondary.cookie"
TEMP_PID=""
PASS=0
FAIL=0

ok()  { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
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
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle')"; fi
}
check_absent() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpectedly contains '$needle')"; fi
}

cleanup() {
  if [[ -n "$TEMP_PID" ]] && kill -0 "$TEMP_PID" 2>/dev/null; then
    kill "$TEMP_PID" 2>/dev/null || true
    wait "$TEMP_PID" 2>/dev/null || true
  fi
  rm -rf "$TEMP_DIR"
}
trap cleanup EXIT

login() {
  command curl -sS -o /dev/null -w '%{http_code}' -c "$1" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$2\",\"password\":\"$3\"}" "$BASE/api/auth/login"
}
api() { command curl -sS -b "$ADMIN_JAR" "$@"; }
api_post() { command curl -sS -b "$ADMIN_JAR" -X POST "$@"; }

if [[ ! -f "$JAR" ]]; then
  echo "Backend jar not found: $JAR"
  echo "Build it first: mvn -pl backend -DskipTests package"
  exit 1
fi
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "Port $PORT is already in use; set TOKEN_TEST_PORT to a free port."
  exit 1
fi

echo "== Start transient instance on $PORT (0.0.0.0 + mock.require-token=true) =="
MOCK_ADMIN_USER="$ADMIN_USER" MOCK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
MOCK_USER_USER="$SECONDARY_USER" MOCK_USER_PASSWORD="$SECONDARY_PASSWORD" \
MOCK_SKIP_PASSWORD_CHANGE=true \
java -jar "$JAR" \
  --server.port="$PORT" --server.address=0.0.0.0 --mock.require-token=true \
  --spring.datasource.url="jdbc:h2:file:$TEMP_DIR/mockdb" \
  > "$TEMP_DIR/backend.log" 2>&1 &
TEMP_PID=$!
ready=0
for _ in $(seq 1 60); do
  sleep 1
  if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then ready=1; break; fi
done
if [[ "$ready" != "1" ]]; then
  bad "transient instance did not start"
  tail -30 "$TEMP_DIR/backend.log" | sed 's/^/    /'
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "transient instance started"

echo "== Login and fixture =="
check_code "admin login" "$(login "$ADMIN_JAR" "$ADMIN_USER" "$ADMIN_PASSWORD")" 200
check_code "secondary user login" "$(login "$SECONDARY_JAR" "$SECONDARY_USER" "$SECONDARY_PASSWORD")" 200

PROJECT_ID="$(api "$BASE/api/projects" | jq -r '.[] | select(.code=="DEMO") | .id' | head -1)"
if [[ -z "$PROJECT_ID" ]]; then
  bad "DEMO project missing"
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ENVIRONMENTS="$(api "$BASE/api/projects/$PROJECT_ID/environments")"
DEFAULT_ENV_ID="$(echo "$ENVIRONMENTS" | jq -r '.[] | select(.isDefault==true) | .id' | head -1)"
DEFAULT_ENV_CODE="$(echo "$ENVIRONMENTS" | jq -r '.[] | select(.isDefault==true) | .code' | head -1)"
check_eq "default environment exists" "$DEFAULT_ENV_CODE" "default"

SUFFIX="$RANDOM$RANDOM"
ENV_JSON="$(api_post "$BASE/api/projects/$PROJECT_ID/environments" \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"token-$SUFFIX\",\"name\":\"Token check\",\"description\":\"verify-environment-tokens\"}")"
ENV_ID="$(echo "$ENV_JSON" | jq -r '.id // empty')"
ENV_CODE="$(echo "$ENV_JSON" | jq -r '.code // empty')"
if [[ -z "$ENV_ID" ]]; then
  bad "could not create secondary environment: $ENV_JSON"
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "secondary environment created ($ENV_CODE)"
check_eq "new environment has an enabled token" "$(echo "$ENV_JSON" | jq -r '.mockTokenEnabled')" "true"
check_eq "new environment token is masked in list output" \
  "$(echo "$ENV_JSON" | jq -r '.mockTokenMasked | test("^\\*{4}[0-9a-fA-F]{4}$")')" "true"
check_absent "environment list does not expose the full token field" "$ENVIRONMENTS" '"mockToken":'

RULE_JSON="$(api_post "$BASE/api/projects/$PROJECT_ID/http-rules" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"token-$SUFFIX\",\"path\":\"/token-check-$SUFFIX\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"envToken\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID}")"
RULE_ID="$(echo "$RULE_JSON" | jq -r '.id // empty')"
if [[ -z "$RULE_ID" ]]; then
  bad "could not create rule in secondary environment: $RULE_JSON"
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "rule created in secondary environment"

PROJECT_TOKENS="$(api "$BASE/api/projects/$PROJECT_ID/tokens")"
PROJECT_TOKEN="$(echo "$PROJECT_TOKENS" | jq -r '.mockToken // empty')"
check_eq "legacy project token is 64 chars" "${#PROJECT_TOKEN}" "64"
check_eq "legacy project token is marked deprecated" \
  "$(echo "$PROJECT_TOKENS" | jq -r '.mockTokenDeprecated')" "true"
check_eq "legacy project token is scoped to the default environment" \
  "$(echo "$PROJECT_TOKENS" | jq -r '.mockTokenScope')" "default"
check_absent "project list does not expose the full token" "$(api "$BASE/api/projects")" "$PROJECT_TOKEN"

echo "== Owner-only token management =="
DEFAULT_TOKEN_JSON="$(api "$BASE/api/projects/$PROJECT_ID/environments/$DEFAULT_ENV_ID/mock-token")"
DEFAULT_ENV_TOKEN="$(echo "$DEFAULT_TOKEN_JSON" | jq -r '.token // empty')"
ENV_TOKEN_JSON="$(api "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token")"
ENV_TOKEN="$(echo "$ENV_TOKEN_JSON" | jq -r '.token // empty')"
check_eq "default environment token is 64 chars" "${#DEFAULT_ENV_TOKEN}" "64"
check_eq "secondary environment token is 64 chars" "${#ENV_TOKEN}" "64"
check_eq "environment token reveal reports its environment" \
  "$(echo "$ENV_TOKEN_JSON" | jq -r '.environmentCode')" "$ENV_CODE"
check_eq "environment token is not deprecated" \
  "$(echo "$ENV_TOKEN_JSON" | jq -r '.deprecated')" "false"

code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token")"
check_code "non-owner cannot reveal an environment token" "$code" 403
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" -X POST \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token/rotate")"
check_code "non-owner cannot rotate an environment token" "$code" 403
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" -X POST \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token/revoke")"
check_code "non-owner cannot revoke an environment token" "$code" 403
code="$(api -o /dev/null -w '%{http_code}' \
  "$BASE/api/projects/$PROJECT_ID/environments/999999999/mock-token")"
check_code "unknown environment id returns 404" "$code" 404

echo "== Environment token binding =="
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_ENV_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "default environment token works without X-Mock-Env" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_ENV_TOKEN" \
  -H "X-Mock-Env: $DEFAULT_ENV_CODE" "$BASE/mock/DEMO/api/users/1")"
check_code "default environment token works with its own X-Mock-Env" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ENV_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "secondary environment token works in its own environment" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' \
  "$BASE/mock/DEMO/api/users/1?token=$DEFAULT_ENV_TOKEN")"
check_code "environment token works as ?token=" "$code" 200

code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_ENV_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "default environment token is rejected in another environment" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ENV_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "secondary environment token is rejected for the default environment" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ENV_TOKEN" \
  -H "X-Mock-Env: $DEFAULT_ENV_CODE" "$BASE/mock/DEMO/api/users/1")"
check_code "secondary environment token is rejected with default X-Mock-Env" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_ENV_TOKEN" \
  -H "X-Mock-Env: does-not-exist-$SUFFIX" "$BASE/mock/DEMO/api/users/1")"
check_code "unknown X-Mock-Env returns 404 even with a valid token" "$code" 404

env_headers="$(command curl -sS -D - -o /dev/null -H "X-Mock-Token: $ENV_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_contains "environment token responses expose the token mode" "$env_headers" "X-Mock-Token-Mode: ENVIRONMENT"

echo "== Legacy project token compatibility =="
legacy_headers="$(command curl -sS -D - -o /dev/null -H "X-Mock-Token: $PROJECT_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_contains "legacy project token still works on the default environment" "$legacy_headers" "HTTP/1.1 200"
check_contains "legacy use is marked deprecated in the response" "$legacy_headers" "X-Mock-Token-Deprecated:"
check_contains "legacy use reports its compatibility scope" "$legacy_headers" "X-Mock-Token-Mode: LEGACY_PROJECT_DEFAULT_ENV"
TRACE_ID="$(printf '%s' "$legacy_headers" | tr -d '\r' \
  | awk 'tolower($1)=="x-mock-trace-id:" {print $2}' | head -1)"
if [[ -n "$TRACE_ID" ]]; then
  LOGS="$(api "$BASE/api/projects/$PROJECT_ID/logs?traceId=$TRACE_ID")"
  DIAGNOSTICS="$(echo "$LOGS" | jq -r '.content[0].diagnostics // empty')"
  check_contains "invocation log duplicates the deprecated token mode" "$DIAGNOSTICS" '"tokenMode":"LEGACY_PROJECT_DEFAULT_ENV"'
  check_contains "invocation log marks tokenDeprecated" "$DIAGNOSTICS" '"tokenDeprecated":true'
else
  bad "legacy response has no X-Mock-Trace-Id"
fi
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $PROJECT_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "legacy project token is rejected for a non-default environment" "$code" 401

echo "== Rotation and revocation =="
ROTATED="$(api_post "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token/rotate")"
ROTATED_TOKEN="$(echo "$ROTATED" | jq -r '.token // empty')"
check_eq "rotation returns a new 64-char token" "${#ROTATED_TOKEN}" "64"
if [[ -n "$ROTATED_TOKEN" && "$ROTATED_TOKEN" != "$ENV_TOKEN" ]]; then
  ok "rotation changes the token value"
else
  bad "rotation did not change the token"
fi
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ENV_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "old environment token fails after rotation" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ROTATED_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "new environment token works after rotation" "$code" 200

REVOKED="$(api_post "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/mock-token/revoke")"
check_eq "revoke reports the disabled status" "$(echo "$REVOKED" | jq -r '.enabled')" "false"
check_eq "revoke keeps the masked value for display" \
  "$(echo "$REVOKED" | jq -r '.tokenMasked | test("^\\*{4}[0-9a-fA-F]{4}$")')" "true"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $ROTATED_TOKEN" \
  -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/DEMO/token-check-$SUFFIX")"
check_code "revoked environment token is rejected" "$code" 401

DEFAULT_ROTATED="$(api_post "$BASE/api/projects/$PROJECT_ID/environments/$DEFAULT_ENV_ID/mock-token/rotate")"
DEFAULT_NEW_TOKEN="$(echo "$DEFAULT_ROTATED" | jq -r '.token // empty')"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_ENV_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "old default environment token fails after rotation" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_NEW_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "rotated default environment token works" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $PROJECT_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "legacy project token survives environment rotation on default" "$code" 200

api_post "$BASE/api/projects/$PROJECT_ID/environments/$DEFAULT_ENV_ID/mock-token/revoke" >/dev/null
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $DEFAULT_NEW_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "revoked default environment token is rejected" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Mock-Token: $PROJECT_TOKEN" \
  "$BASE/mock/DEMO/api/users/1")"
check_code "legacy project token still works while compatibility is enabled" "$code" 200

echo "== Environment agent tokens =="
AGENT_PROJECT_TOKEN="$(echo "$PROJECT_TOKENS" | jq -r '.agentToken // empty')"
check_eq "legacy project agent token is 64 chars" "${#AGENT_PROJECT_TOKEN}" "64"
check_eq "legacy project agent token is marked deprecated" \
  "$(echo "$PROJECT_TOKENS" | jq -r '.agentTokenDeprecated')" "true"
check_eq "legacy project agent token is scoped to all environments" \
  "$(echo "$PROJECT_TOKENS" | jq -r '.agentTokenScope')" "all"
check_eq "new environment has an enabled agent token" \
  "$(echo "$ENV_JSON" | jq -r '.agentTokenEnabled')" "true"
check_eq "new environment agent token is masked" \
  "$(echo "$ENV_JSON" | jq -r '.agentTokenMasked | test("^\\*{4}[0-9a-fA-F]{4}$")')" "true"
check_absent "environment list does not expose the full agent token" "$ENVIRONMENTS" '"agentToken":'

DEFAULT_AGENT_JSON="$(api "$BASE/api/projects/$PROJECT_ID/environments/$DEFAULT_ENV_ID/agent-token")"
DEFAULT_AGENT_TOKEN="$(echo "$DEFAULT_AGENT_JSON" | jq -r '.token // empty')"
AGENT_TOKEN_JSON="$(api "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token")"
ENV_AGENT_TOKEN="$(echo "$AGENT_TOKEN_JSON" | jq -r '.token // empty')"
check_eq "default environment agent token is 64 chars" "${#DEFAULT_AGENT_TOKEN}" "64"
check_eq "secondary environment agent token is 64 chars" "${#ENV_AGENT_TOKEN}" "64"
check_eq "environment agent token reveal reports its environment" \
  "$(echo "$AGENT_TOKEN_JSON" | jq -r '.environmentCode')" "$ENV_CODE"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token")"
check_code "non-owner cannot reveal an environment agent token" "$code" 403
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" -X POST \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token/rotate")"
check_code "non-owner cannot rotate an environment agent token" "$code" 403
code="$(command curl -sS -o /dev/null -w '%{http_code}' -b "$SECONDARY_JAR" -X POST \
  "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token/revoke")"
check_code "non-owner cannot revoke an environment agent token" "$code" 403
code="$(api -o /dev/null -w '%{http_code}' \
  "$BASE/api/projects/$PROJECT_ID/environments/999999999/agent-token")"
check_code "unknown environment id returns 404 for agent token" "$code" 404

echo "== Agent token binding =="
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "environment agent token reads rules for its own environment" "$code" 200
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $DEFAULT_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "default environment agent token is rejected for another environment" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$DEFAULT_ENV_CODE")"
check_code "secondary environment agent token is rejected for the default environment" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: wrong-token" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "wrong agent token is rejected" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=missing-$SUFFIX")"
check_code "unknown agent environment returns 404 even with a valid token" "$code" 404

REPORT_BODY="{\"projectCode\":\"DEMO\",\"agentId\":\"token-check\",\"environment\":\"$ENV_CODE\",\"annotations\":[{\"className\":\"com.example.TokenProbe\",\"methodName\":\"own-$SUFFIX\",\"signature\":\"com.example.TokenProbe#own-$SUFFIX()\",\"paramTypes\":[],\"returnType\":\"java.lang.String\",\"returnJson\":\"\\\"own\\\"\"}]}"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  -H 'Content-Type: application/json' -d "$REPORT_BODY" "$BASE/api/agent/annotations")"
check_code "environment agent token reports rules for its own environment" "$code" 202
CROSS_BODY="${REPORT_BODY/$ENV_CODE/$DEFAULT_ENV_CODE}"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  -H 'Content-Type: application/json' -d "$CROSS_BODY" "$BASE/api/agent/annotations")"
check_code "environment agent token cannot report into another environment" "$code" 401

ENV_AGENT_HEADERS="$(command curl -sS -D - -o /dev/null -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_contains "environment agent token responses expose the token mode" \
  "$ENV_AGENT_HEADERS" "X-Agent-Token-Mode: ENVIRONMENT"

echo "== Legacy project agent token compatibility =="
LEGACY_AGENT_HEADERS="$(command curl -sS -D - -o /dev/null -H "X-Agent-Token: $AGENT_PROJECT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_contains "legacy project agent token still works for a non-default environment" \
  "$LEGACY_AGENT_HEADERS" "HTTP/1.1 200"
check_contains "legacy agent use is marked deprecated in the response" \
  "$LEGACY_AGENT_HEADERS" "X-Agent-Token-Deprecated: true"
check_contains "legacy agent use reports its compatibility scope" \
  "$LEGACY_AGENT_HEADERS" "X-Agent-Token-Mode: LEGACY_PROJECT_ALL_ENV"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $AGENT_PROJECT_TOKEN" \
  -H 'Content-Type: application/json' -d "$REPORT_BODY" "$BASE/api/agent/annotations")"
check_code "legacy project agent token can still report into a non-default environment" "$code" 202

echo "== Agent token rotation and revocation =="
AGENT_ROTATED="$(api_post "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token/rotate")"
AGENT_ROTATED_TOKEN="$(echo "$AGENT_ROTATED" | jq -r '.token // empty')"
check_eq "agent rotation returns a new 64-char token" "${#AGENT_ROTATED_TOKEN}" "64"
if [[ -n "$AGENT_ROTATED_TOKEN" && "$AGENT_ROTATED_TOKEN" != "$ENV_AGENT_TOKEN" ]]; then
  ok "agent rotation changes the token value"
else
  bad "agent rotation did not change the token"
fi
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $ENV_AGENT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "old environment agent token fails after rotation" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $AGENT_ROTATED_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "new environment agent token works after rotation" "$code" 200

AGENT_REVOKED="$(api_post "$BASE/api/projects/$PROJECT_ID/environments/$ENV_ID/agent-token/revoke")"
check_eq "agent revoke reports the disabled status" "$(echo "$AGENT_REVOKED" | jq -r '.enabled')" "false"
check_eq "agent revoke keeps the masked value for display" \
  "$(echo "$AGENT_REVOKED" | jq -r '.tokenMasked | test("^\\*{4}[0-9a-fA-F]{4}$")')" "true"
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $AGENT_ROTATED_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "revoked environment agent token is rejected" "$code" 401
code="$(command curl -sS -o /dev/null -w '%{http_code}' -H "X-Agent-Token: $AGENT_PROJECT_TOKEN" \
  "$BASE/api/agent/rules?projectCode=DEMO&environment=$ENV_CODE")"
check_code "legacy project agent token still works while compatibility is enabled" "$code" 200

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
