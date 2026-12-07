#!/usr/bin/env bash
# P0-6 environment isolation verification.
#
# Requires a running instance and an admin session that can create/delete projects.
# Never points at resident 8081 by default; use BASE_URL for an isolated instance.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8083}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-env-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-env.XXXXXX)"
PROJECT_CODE="ENV$(date +%s)$$"
PROJECT_ID=""
PASS=0
FAIL=0

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

cleanup() {
  if [[ -n "$PROJECT_ID" ]]; then
    api -X DELETE "$BASE/api/projects/$PROJECT_ID" >/dev/null 2>&1 || true
  fi
  rm -f "$COOKIE_JAR"
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

ok() {
  PASS=$((PASS + 1))
  echo "  [PASS] $1"
}

bad() {
  FAIL=$((FAIL + 1))
  echo "  [FAIL] $1"
}

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:300})"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

json_field() { # file jq-expression
  jq -r "$2" "$1" 2>/dev/null || true
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-environments.sh" >&2
  exit 1
fi

echo "== Mode =="
mode="$(command curl -sS "$BASE/api/auth/me" | jq -r '.mode // "authenticated"')"
if [[ "$mode" == "local" ]]; then
  echo "  local single-user mode (no login)"
else
  echo "== Login =="
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login as '$ADMIN_USER' failed with HTTP $login_code: $(cat "$WORK_DIR/login.json" 2>/dev/null)" >&2
    exit 1
  fi
  if [[ "$(json_field "$WORK_DIR/login.json" '.mustChangePassword // false')" == "true" ]]; then
    echo "Account '$ADMIN_USER' must change its password first; use an isolated verification instance." >&2
    exit 1
  fi
  ok "admin login"
fi

echo "== Project and default environment =="
create_project_code="$(api -o "$WORK_DIR/project.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"Env verify $PROJECT_CODE\",\"description\":\"P0-6 verification\"}")"
check_code "create project" "$create_project_code" 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"
if [[ -z "$PROJECT_ID" || "$PROJECT_ID" == "null" ]]; then
  echo "Unable to create verification project" >&2
  exit 1
fi

api "$BASE/api/projects/$PROJECT_ID/environments" > "$WORK_DIR/envs.json"
default_count="$(json_field "$WORK_DIR/envs.json" '[.[] | select(.isDefault == true)] | length')"
total_envs="$(json_field "$WORK_DIR/envs.json" 'length')"
check_eq "project starts with exactly one default environment" "$default_count" "1"
check_eq "project starts with only the default environment" "$total_envs" "1"
DEFAULT_ENV_ID="$(json_field "$WORK_DIR/envs.json" '[.[] | select(.isDefault == true)][0].id')"
DEFAULT_ENV_CODE="$(json_field "$WORK_DIR/envs.json" '[.[] | select(.isDefault == true)][0].code')"
check_eq "default environment code" "$DEFAULT_ENV_CODE" "default"

echo "== Environment CRUD =="
create_env() { # code name
  local code="$1" name="$2"
  api -o "$WORK_DIR/env-$code.json" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$PROJECT_ID/environments" -H 'Content-Type: application/json' \
    -d "{\"code\":\"$code\",\"name\":\"$name\",\"description\":\"$name description\"}"
}
dev_code="$(create_env dev Dev)"
check_code "create dev environment" "$dev_code" 201
DEV_ENV_ID="$(json_field "$WORK_DIR/env-dev.json" '.id')"
prod_code="$(create_env prod Prod)"
check_code "create prod environment" "$prod_code" 201
PROD_ENV_ID="$(json_field "$WORK_DIR/env-prod.json" '.id')"

dup_code="$(create_env dev Duplicate)"
check_code "duplicate environment code rejected" "$dup_code" 400

echo "== HTTP rules default to the current environment =="
post_http_rule() { # file payload
  api -o "$1" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$PROJECT_ID/http-rules" -H 'Content-Type: application/json' -d "$2"
}
http_default_code="$(post_http_rule "$WORK_DIR/rule-default.json" \
  "{\"name\":\"default hit\",\"path\":\"/api/env/default\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"env\\\":\\\"default\\\"}\",\"priority\":0,\"enabled\":true}")"
check_code "create HTTP rule without environmentId" "$http_default_code" 201
DEFAULT_RULE_ID="$(json_field "$WORK_DIR/rule-default.json" '.id')"
check_eq "rule without environmentId is stored on the default environment" \
  "$(json_field "$WORK_DIR/rule-default.json" '.environmentId')" "$DEFAULT_ENV_ID"

http_dev_code="$(post_http_rule "$WORK_DIR/rule-dev.json" \
  "{\"name\":\"dev hit\",\"path\":\"/api/env/dev\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"env\\\":\\\"dev\\\"}\",\"priority\":0,\"enabled\":true,\"environmentId\":$DEV_ENV_ID}")"
check_code "create HTTP rule on dev" "$http_dev_code" 201
DEV_RULE_ID="$(json_field "$WORK_DIR/rule-dev.json" '.id')"

echo "== Strict HTTP environment isolation =="
request_mock() { # path [env-code]
  local path="$1" env="${2-}"
  if [[ -n "$env" ]]; then
    command curl -sS -o "$WORK_DIR/mock.json" -w '%{http_code}' -H "X-Mock-Env: $env" \
      "$BASE/mock/$PROJECT_CODE$path"
  else
    command curl -sS -o "$WORK_DIR/mock.json" -w '%{http_code}' "$BASE/mock/$PROJECT_CODE$path"
  fi
}

code="$(request_mock /api/env/dev dev)"
check_eq "dev request hits dev rule" "$(json_field "$WORK_DIR/mock.json" '.env')" "dev"
check_code "dev request status" "$code" 200

code="$(request_mock /api/env/dev)"
body="$(cat "$WORK_DIR/mock.json")"
check_code "request without X-Mock-Env uses default and does not hit dev" "$code" 404
check_contains "default missBody reason" "$body" '"missReason":"NO_RULE"'
check_contains "default missBody environment" "$body" '"environment":"default"'

code="$(request_mock /api/env/dev prod)"
body="$(cat "$WORK_DIR/mock.json")"
check_code "prod environment has no rules and cannot hit dev" "$code" 404
check_contains "prod missBody reason" "$body" '"missReason":"NO_RULE"'
check_contains "prod missBody environment" "$body" '"environment":"prod"'

code="$(request_mock /api/env/dev ghost)"
body="$(cat "$WORK_DIR/mock.json")"
check_code "unknown environment returns 404" "$code" 404
check_contains "unknown environment missReason" "$body" '"missReason":"ENV_NOT_FOUND"'
check_contains "unknown environment matched=false" "$body" '"matched":false'

code="$(request_mock /api/env/default)"
check_eq "default request hits default rule" "$(json_field "$WORK_DIR/mock.json" '.env')" "default"
check_code "default request status" "$code" 200

echo "== Rule environment ownership =="
other_project_code="$(api -o "$WORK_DIR/other.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects" -H 'Content-Type: application/json' \
  -d "{\"code\":\"${PROJECT_CODE}O\",\"name\":\"Other env project\"}")"
check_code "create second project" "$other_project_code" 201
OTHER_PROJECT_ID="$(json_field "$WORK_DIR/other.json" '.id')"
api "$BASE/api/projects/$OTHER_PROJECT_ID/environments" > "$WORK_DIR/other-envs.json"
OTHER_ENV_ID="$(json_field "$WORK_DIR/other-envs.json" '.[0].id')"
foreign_code="$(post_http_rule "$WORK_DIR/rule-foreign.json" \
  "{\"name\":\"foreign env\",\"path\":\"/api/env/foreign\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{}\",\"environmentId\":$OTHER_ENV_ID}")"
check_code "environment from another project is rejected" "$foreign_code" 400
api -X DELETE "$BASE/api/projects/$OTHER_PROJECT_ID" >/dev/null 2>&1 || true

echo "== Rename keeps the immutable code and references =="
rename_code="$(api -o "$WORK_DIR/rename.json" -w '%{http_code}' -X PUT \
  "$BASE/api/environments/$DEV_ENV_ID" -H 'Content-Type: application/json' \
  -d '{"name":"Dev Renamed","description":"renamed display name"}')"
check_code "rename environment display name" "$rename_code" 200
check_eq "rename response keeps code" "$(json_field "$WORK_DIR/rename.json" '.name')" "Dev Renamed"
check_eq "rename response keeps code value" "$(json_field "$WORK_DIR/rename.json" '.code')" "dev"
code="$(request_mock /api/env/dev dev)"
check_eq "renamed environment still resolved by code" "$(json_field "$WORK_DIR/mock.json" '.env')" "dev"
check_code "renamed environment request status" "$code" 200
api "$BASE/api/projects/$PROJECT_ID/http-rules" > "$WORK_DIR/rules-after-rename.json"
check_eq "rule environmentId unchanged after rename" \
  "$(json_field "$WORK_DIR/rules-after-rename.json" "[.[] | select(.id == $DEV_RULE_ID)][0].environmentId")" \
  "$DEV_ENV_ID"

echo "== Default switching and deletion guards =="
set_default_code="$(api -o "$WORK_DIR/set-default.json" -w '%{http_code}' -X POST \
  "$BASE/api/environments/$PROD_ENV_ID/default")"
check_code "set prod as default" "$set_default_code" 200
check_eq "prod is now default" "$(json_field "$WORK_DIR/set-default.json" '.isDefault')" "true"
code="$(request_mock /api/env/dev)"
check_contains "request without header now resolves prod" "$(cat "$WORK_DIR/mock.json")" '"environment":"prod"'
check_code "prod remains without rules" "$code" 404
api -X POST "$BASE/api/environments/$DEFAULT_ENV_ID/default" >/dev/null

del_default_code="$(api -o "$WORK_DIR/del-default.json" -w '%{http_code}' -X DELETE \
  "$BASE/api/environments/$DEFAULT_ENV_ID")"
check_code "default environment cannot be deleted" "$del_default_code" 409

del_dev_code="$(api -o "$WORK_DIR/del-dev.json" -w '%{http_code}' -X DELETE \
  "$BASE/api/environments/$DEV_ENV_ID")"
check_code "referenced environment cannot be deleted" "$del_dev_code" 409
check_contains "delete rejection includes reference count" "$(cat "$WORK_DIR/del-dev.json")" "1 HTTP rule(s)"

del_prod_code="$(api -o "$WORK_DIR/del-prod.json" -w '%{http_code}' -X DELETE \
  "$BASE/api/environments/$PROD_ENV_ID")"
check_code "unreferenced environment can be deleted" "$del_prod_code" 204

echo "== Method rules and Agent environment =="
post_method_rule() { # file payload
  api -o "$1" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$PROJECT_ID/method-rules" -H 'Content-Type: application/json' -d "$2"
}
method_default_code="$(post_method_rule "$WORK_DIR/m-default.json" \
  "{\"className\":\"com.example.demo.UserService\",\"methodName\":\"defaultOnly\",\"argMatchType\":\"NONE\",\"returnJson\":\"{\\\"ok\\\":true}\",\"priority\":0,\"enabled\":true}")"
check_code "create method rule default" "$method_default_code" 201
METHOD_DEFAULT_ID="$(json_field "$WORK_DIR/m-default.json" '.id')"
check_eq "method rule defaults to default environment" \
  "$(json_field "$WORK_DIR/m-default.json" '.environmentId')" "$DEFAULT_ENV_ID"

method_dev_code="$(post_method_rule "$WORK_DIR/m-dev.json" \
  "{\"className\":\"com.example.demo.UserService\",\"methodName\":\"devOnly\",\"argMatchType\":\"NONE\",\"returnJson\":\"{\\\"ok\\\":true}\",\"priority\":0,\"enabled\":true,\"environmentId\":$DEV_ENV_ID}")"
check_code "create method rule dev" "$method_dev_code" 201
METHOD_DEV_ID="$(json_field "$WORK_DIR/m-dev.json" '.id')"

api "$BASE/api/projects/$PROJECT_ID/tokens" > "$WORK_DIR/tokens.json"
AGENT_TOKEN="$(json_field "$WORK_DIR/tokens.json" '.agentToken')"
agent_rules() { # query
  command curl -sS -o "$WORK_DIR/agent-rules.json" -w '%{http_code}' \
    -H "X-Agent-Token: $AGENT_TOKEN" "$BASE/api/agent/rules?projectCode=$PROJECT_CODE$1"
}

code="$(agent_rules '')"
check_code "agent rules without environment" "$code" 200
check_contains "agent default load contains default rule" "$(cat "$WORK_DIR/agent-rules.json")" "defaultOnly"
if [[ "$(cat "$WORK_DIR/agent-rules.json")" == *devOnly* ]]; then
  bad "agent default load must not contain dev rule"
else
  ok "agent default load does not contain dev rule"
fi

code="$(agent_rules '&environment=dev')"
check_code "agent rules with dev environment" "$code" 200
check_contains "agent dev load contains dev rule" "$(cat "$WORK_DIR/agent-rules.json")" "devOnly"
if [[ "$(cat "$WORK_DIR/agent-rules.json")" == *defaultOnly* ]]; then
  bad "agent dev load must not contain default rule"
else
  ok "agent dev load does not contain default rule"
fi

agent_rules '&environment=ghost' >/dev/null
code="$(agent_rules '&environment=ghost')"
check_code "agent rules with unknown environment fails" "$code" 404
check_contains "agent unknown environment error is explicit" "$(cat "$WORK_DIR/agent-rules.json")" "Environment code 'ghost' not found"

heartbeat() { # environment
  api -o "$WORK_DIR/hb.json" -w '%{http_code}' -H 'Content-Type: application/json' \
    -H "X-Agent-Token: $AGENT_TOKEN" \
    -d "{\"projectCode\":\"$PROJECT_CODE\",\"agentId\":\"verify-env-agent\",\"environment\":\"$1\",\"heartbeatSeconds\":10,\"loadedRules\":1}" \
    "$BASE/api/agent/heartbeat"
}
code="$(heartbeat dev)"
check_code "heartbeat with dev environment" "$code" 202
api "$BASE/api/projects/$PROJECT_ID/agents" > "$WORK_DIR/agents.json"
check_eq "agent status records dev environment" \
  "$(json_field "$WORK_DIR/agents.json" '[.[] | select(.agentId == "verify-env-agent")][0].environment')" "dev"
code="$(heartbeat ghost)"
check_code "heartbeat with unknown environment fails" "$code" 404

echo "== Logs and stats carry environment =="
code="$(request_mock /api/env/dev ghost)"
api "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&environment=ghost&size=50" > "$WORK_DIR/logs-ghost.json"
ghost_logs_count="$(json_field "$WORK_DIR/logs-ghost.json" '[.content[] | select(.missReason == "ENV_NOT_FOUND")] | length')"
if [[ "${ghost_logs_count:-0}" -ge 1 ]]; then
  ok "ENV_NOT_FOUND is logged ($ghost_logs_count entries)"
else
  bad "ENV_NOT_FOUND is logged (expected at least 1, got ${ghost_logs_count:-0})"
fi
check_eq "ENV_NOT_FOUND log keeps requested environment" \
  "$(json_field "$WORK_DIR/logs-ghost.json" '[.content[] | select(.missReason == "ENV_NOT_FOUND")][0].environment')" "ghost"
check_eq "ENV_NOT_FOUND log keeps requested environment" \
  "$(json_field "$WORK_DIR/logs-ghost.json" '[.content[] | select(.missReason == "ENV_NOT_FOUND")][0].environment')" "ghost"

api "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&environment=dev&size=50" > "$WORK_DIR/logs-dev.json"
if [[ "$(json_field "$WORK_DIR/logs-dev.json" '[.content[] | select(.environment != "dev")] | length')" == "0" ]]; then
  ok "log environment filter is exact"
else
  bad "log environment filter returned other environments"
fi

api "$BASE/api/projects/$PROJECT_ID/stats?environment=dev" > "$WORK_DIR/stats-dev.json"
check_eq "stats environment label" "$(json_field "$WORK_DIR/stats-dev.json" '.environment')" "dev"
check_eq "stats HTTP rule count for dev" "$(json_field "$WORK_DIR/stats-dev.json" '.httpRules')" "1"
check_eq "stats method rule count for dev" "$(json_field "$WORK_DIR/stats-dev.json" '.methodRules')" "1"
check_eq "stats MQ topics stay project-level" "$(json_field "$WORK_DIR/stats-dev.json" '.mqTopics')" "0"

echo "== Existing rules have no null environment =="
api "$BASE/api/projects/$PROJECT_ID/http-rules" > "$WORK_DIR/all-http.json"
api "$BASE/api/projects/$PROJECT_ID/method-rules" > "$WORK_DIR/all-method.json"
check_eq "all HTTP rules have environmentId" \
  "$(json_field "$WORK_DIR/all-http.json" '[.[] | select(.environmentId == null)] | length')" "0"
check_eq "all method rules have environmentId" \
  "$(json_field "$WORK_DIR/all-method.json" '[.[] | select(.environmentId == null)] | length')" "0"

echo
echo "PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -gt 0 ]]; then
  exit 1
fi
