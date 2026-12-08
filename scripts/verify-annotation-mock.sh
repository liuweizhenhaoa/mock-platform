#!/usr/bin/env bash
# @Mock annotation auto-discovery verification.
#
# Starts a disposable backend (default 127.0.0.1:8086) with a temp H2 database, then exercises:
# draft creation, placeholders, confirm guards, selective enablement, overloads, class-level
# annotations, restart idempotency, multi-agent merge, manual-rule conflicts, environment
# isolation, token rejection, real annotation removal (ORPHANED) and restore.
#
# Set RUN_UI_SMOKE=1 to also build/preview the Web UI, launch headless Chrome and confirm one
# draft through the browser. Never points at resident 8081; BASE_URL is intentionally ignored.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PORT="${ANNOTATION_PORT:-8086}"
BASE="http://127.0.0.1:$PORT"
WORK="$(mktemp -d -t mock-annotation.XXXXXX)"
COOKIE="$WORK/cookies"
BACKEND_LOG="$WORK/backend.log"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
PASS=0
FAIL=0
BACKEND_PID=""
AGENT_PID=""
STABLE2_PID=""
PREVIEW_PID=""
CHROME_PID=""

BACKEND_JAR="$ROOT/backend/target/mock-platform-backend.jar"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
DEMO_CLASSES="$ROOT/demo-app/target/classes"
ANNOTATIONS_JAR="$ROOT/mock-annotations/target/mock-annotations-1.0.0.jar"
MVN="${MVN:-$HOME/tools/apache-maven-3.9.11/bin/mvn}"
MVN_SETTINGS="${MVN_SETTINGS:-$HOME/tools/maven-settings-aliyun.xml}"

api() {
  command curl -sS -b "$COOKIE" -c "$COOKIE" "$@"
}

agent_api() { # token path-query
  local token="$1" query="$2"
  command curl -sS -H "X-Agent-Token: $token" "$BASE/api/agent/$query"
}

stop_pid() {
  local pid="${1:-}"
  if [[ -n "$pid" ]]; then
    kill "$pid" >/dev/null 2>&1 || true
    wait "$pid" >/dev/null 2>&1 || true
  fi
}

cleanup() {
  stop_pid "$AGENT_PID"
  stop_pid "$STABLE2_PID"
  stop_pid "$PREVIEW_PID"
  stop_pid "$CHROME_PID"
  stop_pid "$BACKEND_PID"
  pkill -f "mock-agent.jar=server=$BASE" >/dev/null 2>&1 || true
  if command -v lsof >/dev/null 2>&1; then
    lsof -ti "tcp:$PORT" 2>/dev/null | xargs kill >/dev/null 2>&1 || true
    lsof -ti "tcp:4177" 2>/dev/null | xargs kill >/dev/null 2>&1 || true
    lsof -ti "tcp:${CDP_PORT:-9224}" 2>/dev/null | xargs kill >/dev/null 2>&1 || true
  fi
  rm -f "$COOKIE"
  if [[ "${KEEP_ANNOTATION_WORK:-0}" != "1" ]]; then
    rm -rf "$WORK"
  else
    echo "work dir kept: $WORK"
  fi
}
trap cleanup EXIT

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
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in: ${text:0:300})"; fi
}

check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpected '$needle')"; fi
}

jf() { jq -r "$2" "$1" 2>/dev/null || true; }

wait_for_log() { # file regex timeout-seconds
  local file="$1" pattern="$2" timeout="${3:-30}" i
  for ((i = 0; i < timeout; i++)); do
    if grep -qE "$pattern" "$file" 2>/dev/null; then return 0; fi
    sleep 1
  done
  return 1
}

wait_for_http() { # url timeout-seconds
  local url="$1" timeout="${2:-60}" i
  for ((i = 0; i < timeout; i++)); do
    if command curl -sf "$url" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

build_if_needed() {
  local missing=0
  for path in "$BACKEND_JAR" "$AGENT_JAR" "$DEMO_CLASSES" "$ANNOTATIONS_JAR"; do
    [[ -e "$path" ]] || missing=1
  done
  if [[ "$missing" == "0" ]]; then return 0; fi
  echo "== Building modules (missing artifacts) =="
  if [[ -x "$MVN" && -f "$MVN_SETTINGS" ]]; then
    "$MVN" -B -s "$MVN_SETTINGS" -q -pl backend,mock-agent,demo-app,mock-annotations -am package -DskipTests || return 1
  else
    mvn -B -q -pl backend,mock-agent,demo-app,mock-annotations -am package -DskipTests || return 1
  fi
}

start_backend() {
  echo "== Start isolated backend on $BASE (temp DB) =="
  mkdir -p "$WORK/db"
  ( cd "$WORK" && MOCK_SKIP_PASSWORD_CHANGE=true \
      MOCK_ADMIN_USER="$ADMIN_USER" MOCK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
      MOCK_CORS_ALLOWED_ORIGINS="http://127.0.0.1:4177,http://localhost:4177" \
      java -jar "$BACKEND_JAR" --server.port="$PORT" \
      --spring.datasource.url="jdbc:h2:file:$WORK/db/mockdb" \
      >"$BACKEND_LOG" 2>&1 ) &
  BACKEND_PID=$!
  if ! wait_for_http "$BASE/api/health" 90; then
    echo "Backend did not become healthy; log tail:" >&2
    tail -40 "$BACKEND_LOG" >&2
    exit 1
  fi
  ok "backend healthy on $PORT"
}

start_agent() { # log classes project token agent-id env refresh keepalive
  local log="$1" classes="$2" project="$3" token="$4" agent_id="$5" env="$6" refresh="$7" keepalive="$8"
  local args="server=$BASE,projectCode=$project,token=$token,refreshSeconds=$refresh"
  [[ -n "$agent_id" ]] && args="$args,agentId=$agent_id"
  [[ -n "$env" ]] && args="$args,environment=$env"
  java -javaagent:"$AGENT_JAR"="$args" -cp "$classes" \
    com.example.demo.AnnotatedMockDemo "$keepalive" >"$log" 2>&1 &
  AGENT_PID=$!
}

rules_json() { api "$BASE/api/projects/$PROJECT_ID/method-rules"; }

annotation_rule() { # rules-file class-suffix method param-fragment
  jq -c --arg c "$2" --arg m "$3" --arg p "$4" '
    [.[] | select(.source == "ANNOTATION"
      and (.className | endswith($c))
      and .methodName == $m
      and ((.paramTypes // "") | contains($p)))][0] // empty
  ' "$1"
}

rule_field() { jq -r "$2" <<<"$1"; }

update_rule() { # rule-json return-json enabled(true/false) confirm(true/false)
  local rule="$1" ret="$2" enabled="$3" confirm="$4" id
  id="$(rule_field "$rule" '.id')"
  jq -c --arg ret "$ret" --argjson en "$enabled" --argjson conf "$confirm" '
    {className, methodName, argMatchType, argMatchValue, returnJson: $ret,
     priority: (.priority // 0), enabled: $en, environmentId,
     confirmAnnotation: (if $conf then true else null end)}
  ' <<<"$rule" >"$WORK/update-payload.json"
  api -o "$WORK/update.json" -w '%{http_code}' -X PUT "$BASE/api/method-rules/$id" \
    -H 'Content-Type: application/json' -d @"$WORK/update-payload.json"
}

agent_has() { # name value -> grep agent log
  grep -q "$2" "$1" 2>/dev/null
}

# ---------------------------------------------------------------- prerequisites

command -v jq >/dev/null 2>&1 || { echo "jq is required" >&2; exit 1; }
command -v java >/dev/null 2>&1 || { echo "java is required" >&2; exit 1; }
build_if_needed || { echo "build failed" >&2; exit 1; }

start_backend

echo "== Login and project setup =="
login_code="$(command curl -sS -o "$WORK/login.json" -w '%{http_code}' -c "$COOKIE" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
  "$BASE/api/auth/login")"
check_code "admin login on isolated instance" "$login_code" 200
check_eq "forced password change is skipped for this instance" \
  "$(jf "$WORK/login.json" '.mustChangePassword // false')" "false"

api "$BASE/api/projects" >"$WORK/projects.json"
PROJECT_ID="$(jq -r '[.[] | select(.code == "DEMO")][0].id // empty' "$WORK/projects.json")"
if [[ -z "$PROJECT_ID" ]]; then echo "DEMO project missing" >&2; exit 1; fi
api "$BASE/api/projects/$PROJECT_ID/tokens" >"$WORK/tokens.json"
TOKEN="$(jf "$WORK/tokens.json" '.agentToken')"
api "$BASE/api/projects/$PROJECT_ID/environments" >"$WORK/envs.json"
DEFAULT_ENV_ID="$(jq -r '[.[] | select(.isDefault == true)][0].id // empty' "$WORK/envs.json")"
DEV_ENV_ID="$(jq -r '[.[] | select(.code == "dev")][0].id // empty' "$WORK/envs.json")"
ok "DEMO project id=$PROJECT_ID defaultEnv=$DEFAULT_ENV_ID devEnv=$DEV_ENV_ID"

# ---------------------------------------------------------------- initial scan

echo "== Agent startup creates disabled, unverified drafts =="
start_agent "$WORK/agent-stable.log" "$DEMO_CLASSES" DEMO "$TOKEN" "" "" 2 120
if ! wait_for_log "$WORK/agent-stable.log" 'reported 7 @Mock method' 45; then
  bad "agent did not report 7 annotations"
  tail -60 "$WORK/agent-stable.log"
else
  ok "agent reported 7 annotated methods"
fi
check_eq "initial report created 7 drafts" \
  "$(grep -o '"created":7' "$WORK/agent-stable.log" | head -1)" '"created":7'
check_eq "initial report had no conflicts" \
  "$(grep -o '"conflicts":0' "$WORK/agent-stable.log" | head -1)" '"conflicts":0'

rules_json >"$WORK/rules-initial.json"
INITIAL_RULES="$(cat "$WORK/rules-initial.json")"
check_eq "platform has 7 annotation rules" \
  "$(jq '[.[] | select(.source == "ANNOTATION")] | length' "$WORK/rules-initial.json")" "7"
check_eq "all annotation drafts are disabled" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .enabled == true)] | length' "$WORK/rules-initial.json")" "0"
check_eq "all annotation drafts are UNVERIFIED" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .validationStatus == "UNVERIFIED")] | length' "$WORK/rules-initial.json")" "7"
check_eq "all annotation drafts are ACTIVE" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .annotationState != "ACTIVE")] | length' "$WORK/rules-initial.json")" "0"
check_eq "all drafts carry an annotation key" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and ((.annotationKey // "") | length) > 0)] | length' "$WORK/rules-initial.json")" "7"
check_contains "stable agent id is derived, not a per-JVM UUID" \
  "$(jq -r '[.[] | select(.source == "ANNOTATION")][0].agentId' "$WORK/rules-initial.json")" "agent-"

USER_RULE="$(annotation_rule "$WORK/rules-initial.json" AnnotatedDemoService annotatedUser 'java.lang.String')"
FLAG_RULE="$(annotation_rule "$WORK/rules-initial.json" AnnotatedDemoService annotatedFlag '')"
PRE_RULE="$(annotation_rule "$WORK/rules-initial.json" AnnotatedDemoService preconfiguredUser '')"
INT_OVERLOAD="$(annotation_rule "$WORK/rules-initial.json" AnnotatedDemoService overloaded 'int')"
STR_OVERLOAD="$(annotation_rule "$WORK/rules-initial.json" AnnotatedDemoService overloaded 'java.lang.String')"
CLASS_GREETING="$(annotation_rule "$WORK/rules-initial.json" AnnotatedClassLevelService classLevelGreeting '')"
CLASS_NUMBER="$(annotation_rule "$WORK/rules-initial.json" AnnotatedClassLevelService classLevelNumber '')"
for pair in "annotatedUser:$USER_RULE" "annotatedFlag:$FLAG_RULE" \
    "preconfiguredUser:$PRE_RULE" "overloaded(int):$INT_OVERLOAD" \
    "overloaded(String):$STR_OVERLOAD" "classLevelGreeting:$CLASS_GREETING" \
    "classLevelNumber:$CLASS_NUMBER"; do
  [[ -n "${pair#*:}" ]] && ok "draft discovered for ${pair%%:*}" || bad "draft missing for ${pair%%:*}"
done

check_eq "object return type uses an empty-object placeholder" \
  "$(rule_field "$USER_RULE" '.returnJson')" "{}"
check_eq "boolean return type uses false placeholder" \
  "$(rule_field "$FLAG_RULE" '.returnJson')" "false"
check_eq "int return type uses 0 placeholder" \
  "$(rule_field "$CLASS_NUMBER" '.returnJson')" "0"
check_eq "String return type uses an empty-string placeholder" \
  "$(rule_field "$INT_OVERLOAD" '.returnJson')" '""'
check_eq "annotation-provided JSON is kept as-is" \
  "$(rule_field "$PRE_RULE" '.returnJson')" '{"id":"42","name":"Annotated Value","age":30}'
check_eq "annotation-provided JSON is marked as provided" \
  "$(rule_field "$PRE_RULE" '.annotationValueProvided')" "true"
check_eq "generated placeholder is marked as not provided" \
  "$(rule_field "$USER_RULE" '.annotationValueProvided')" "false"

check_not_contains "report/rules carry no method source" "$INITIAL_RULES" "real-annotated"
check_not_contains "report/rules carry no method body" "$INITIAL_RULES" "return new User"
check_contains "rules expose only the signature" "$(rule_field "$USER_RULE" '.methodSignature')" \
  "AnnotatedDemoService#annotatedUser(java.lang.String)"

agent_api "$TOKEN" "rules?projectCode=DEMO" >"$WORK/agent-rules-draft.json"
check_eq "agent /rules excludes disabled drafts" \
  "$(jq '[.[] | select(.className | endswith("AnnotatedDemoService"))] | length' "$WORK/agent-rules-draft.json")" "0"

echo "== Pass-through before confirmation =="
if wait_for_log "$WORK/agent-stable.log" 'user=real-annotated-A1' 20; then
  ok "annotated method keeps real behaviour before enabling"
else
  bad "annotated method did not run its real body"
fi
check_contains "class-level method also runs real body first" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "classGreeting=real-class-greeting-agent"
check_contains "unannotated method is never mocked" \
  "$(grep -o 'classNumber=7' "$WORK/agent-stable.log" | head -1)" "classNumber=7"

# ---------------------------------------------------------------- confirm guards

echo "== Drafts cannot be enabled without explicit confirmation =="
code="$(update_rule "$USER_RULE" "{}" true false)"
check_code "enable without confirmAnnotation is rejected" "$code" 400
check_contains "rejection explains the confirmation requirement" \
  "$(cat "$WORK/update.json")" "注解草稿需人工确认返回值后才能启用"

code="$(update_rule "$USER_RULE" "{}" true true)"
check_code "confirming an untouched placeholder is rejected" "$code" 400
check_contains "rejection explains the placeholder requirement" \
  "$(cat "$WORK/update.json")" "请先填写确认后的返回值"

code="$(update_rule "$USER_RULE" '{"id":"7","name":"Script Mock","age":7}' true true)"
check_code "edited value + confirmation enables the draft" "$code" 200
check_eq "confirmed draft is enabled" "$(jf "$WORK/update.json" '.enabled')" "true"
check_eq "confirmed draft is marked confirmed" "$(jf "$WORK/update.json" '.annotationConfirmed')" "true"
check_eq "confirmed draft keeps the reviewed value" \
  "$(jf "$WORK/update.json" '.returnJson')" '{"id":"7","name":"Script Mock","age":7}'

code="$(update_rule "$PRE_RULE" '{"id":"42","name":"Annotated Value","age":30}' true true)"
check_code "annotation-provided value can be confirmed as-is" "$code" 200
code="$(update_rule "$INT_OVERLOAD" '"script-int"' true true)"
check_code "overload(int) draft can be confirmed independently" "$code" 200
code="$(update_rule "$CLASS_GREETING" '"class-mock"' true true)"
check_code "class-level draft can be confirmed" "$code" 200

rules_json >"$WORK/rules-enabled.json"
check_eq "String overload stays disabled" \
  "$(annotation_rule "$WORK/rules-enabled.json" AnnotatedDemoService overloaded 'java.lang.String' | jq -r '.enabled')" "false"
check_eq "only 4 annotation rules are enabled" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .enabled == true)] | length' "$WORK/rules-enabled.json")" "4"

agent_api "$TOKEN" "rules?projectCode=DEMO" >"$WORK/agent-rules-enabled.json"
check_eq "agent /rules now includes the enabled annotated method" \
  "$(jq '[.[] | select((.className | endswith("AnnotatedDemoService")) and .methodName == "annotatedUser")] | length' "$WORK/agent-rules-enabled.json")" "1"
check_contains "agent rule carries the reviewed return value" \
  "$(cat "$WORK/agent-rules-enabled.json")" "Script Mock"
check_eq "agent /rules still excludes the disabled overload" \
  "$(jq '[.[] | select((.className | endswith("AnnotatedDemoService")) and .methodName == "overloaded" and ((.paramTypes // "") | contains("java.lang.String")))] | length' "$WORK/agent-rules-enabled.json")" "0"

echo "== Confirmed drafts take effect on the next refresh =="
if wait_for_log "$WORK/agent-stable.log" 'classGreeting=class-mock' 25; then
  ok "agent picked up all confirmed drafts"
else
  bad "agent did not pick up the class-level annotation"
fi
check_contains "agent returns the confirmed value" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "user=Script Mock"
check_contains "annotation-provided value is returned" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "preconfigured=Annotated Value"
check_contains "int overload is mocked" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "overloadedInt=script-int"
check_contains "String overload keeps the real body" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "overloadedString=real-string-x"
check_contains "class-level annotation is mocked" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "classGreeting=class-mock"
check_contains "unconfirmed class-level method stays real" \
  "$(grep 'tick=' "$WORK/agent-stable.log" | tail -1)" "classNumber=7"

# ---------------------------------------------------------------- peer merge

echo "== A second agent reporting the same rules merges instead of duplicating =="
stop_pid "$AGENT_PID"; AGENT_PID=""
start_agent "$WORK/agent-peer.log" "$DEMO_CLASSES" DEMO "$TOKEN" "verify-peer" "" 0 8
wait_for_log "$WORK/agent-peer.log" 'reported 7 @Mock method' 30
check_eq "peer report refreshes 7 existing rules" \
  "$(grep -o '"refreshed":7' "$WORK/agent-peer.log" | head -1)" '"refreshed":7'
check_eq "peer report creates nothing" \
  "$(grep -o '"created":0' "$WORK/agent-peer.log" | head -1)" '"created":0'
rules_json >"$WORK/rules-peer.json"
check_eq "peer report did not duplicate rows" \
  "$(jq '[.[] | select(.source == "ANNOTATION")] | length' "$WORK/rules-peer.json")" "7"
check_eq "last reporter owns the merged rows" \
  "$(annotation_rule "$WORK/rules-peer.json" AnnotatedDemoService annotatedUser '' | jq -r '.agentId')" "verify-peer"
check_eq "peer report does not overwrite a confirmed value" \
  "$(annotation_rule "$WORK/rules-peer.json" AnnotatedDemoService annotatedUser '' | jq -r '.returnJson')" \
  '{"id":"7","name":"Script Mock","age":7}'
stop_pid "$AGENT_PID"; AGENT_PID=""

echo "== Restart is idempotent and reclaims stable ownership =="
start_agent "$WORK/agent-stable2.log" "$DEMO_CLASSES" DEMO "$TOKEN" "" "" 2 600
STABLE2_PID="$AGENT_PID"
wait_for_log "$WORK/agent-stable2.log" 'reported 7 @Mock method' 45
check_eq "restart refreshes existing rules" \
  "$(grep -o '"refreshed":7' "$WORK/agent-stable2.log" | head -1)" '"refreshed":7'
check_eq "restart creates no duplicates" \
  "$(grep -o '"created":0' "$WORK/agent-stable2.log" | head -1)" '"created":0'
rules_json >"$WORK/rules-restart.json"
check_eq "rule count is unchanged after restart" \
  "$(jq '[.[] | select(.source == "ANNOTATION")] | length' "$WORK/rules-restart.json")" "7"
check_eq "restart does not overwrite the confirmed value" \
  "$(annotation_rule "$WORK/rules-restart.json" AnnotatedDemoService annotatedUser '' | jq -r '.returnJson')" \
  '{"id":"7","name":"Script Mock","age":7}'
check_eq "stable agent reclaims ownership" \
  "$(annotation_rule "$WORK/rules-restart.json" AnnotatedDemoService annotatedUser '' | jq -r '.agentId' | cut -c1-6)" \
  "agent-"

# ---------------------------------------------------------------- conflict

echo "== Manual rule on the same class#method becomes a visible conflict =="
CONF_CODE="ANN-CONF-$(date +%s)"
conf_code="$(api -o "$WORK/conf-project.json" -w '%{http_code}' -X POST "$BASE/api/projects" \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"$CONF_CODE\",\"name\":\"Annotation conflict\",\"description\":\"verify conflict\"}")"
check_code "create conflict project" "$conf_code" 201
CONF_ID="$(jf "$WORK/conf-project.json" '.id')"
api "$BASE/api/projects/$CONF_ID/tokens" >"$WORK/conf-tokens.json"
CONF_TOKEN="$(jf "$WORK/conf-tokens.json" '.agentToken')"
api "$BASE/api/projects/$CONF_ID/environments" >"$WORK/conf-envs.json"
CONF_ENV_ID="$(jq -r '[.[] | select(.isDefault == true)][0].id' "$WORK/conf-envs.json")"
manual_code="$(api -o "$WORK/conf-manual.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$CONF_ID/method-rules" -H 'Content-Type: application/json' \
  -d "{\"className\":\"com.example.demo.AnnotatedDemoService\",\"methodName\":\"annotatedUser\",\"argMatchType\":\"NONE\",\"returnJson\":\"{\\\"id\\\":\\\"manual\\\",\\\"name\\\":\\\"Manual Rule\\\",\\\"age\\\":1}\",\"priority\":0,\"enabled\":true,\"environmentId\":$CONF_ENV_ID}")"
check_code "create manual rule for the annotated method" "$manual_code" 201
MANUAL_ID="$(jf "$WORK/conf-manual.json" '.id')"

start_agent "$WORK/agent-conflict.log" "$DEMO_CLASSES" "$CONF_CODE" "$CONF_TOKEN" "conflict-check" "" 0 8
wait_for_log "$WORK/agent-conflict.log" 'reported 7 @Mock method' 30
check_eq "conflict report links one manual rule" \
  "$(grep -o '"conflicts":1' "$WORK/agent-conflict.log" | head -1)" '"conflicts":1'
check_eq "conflict report creates the other 6 drafts" \
  "$(grep -o '"created":6' "$WORK/agent-conflict.log" | head -1)" '"created":6'
api "$BASE/api/projects/$CONF_ID/method-rules" >"$WORK/conf-rules.json"
check_eq "no duplicate row is created for the conflict" \
  "$(jq '[.[] | select((.className | endswith("AnnotatedDemoService")) and .methodName == "annotatedUser")] | length' "$WORK/conf-rules.json")" "1"
check_eq "manual rule is marked CONFLICT" \
  "$(jq -r '[.[] | select(.id == '"$MANUAL_ID"')][0].annotationState' "$WORK/conf-rules.json")" "CONFLICT"
check_eq "manual rule keeps its own return value" \
  "$(jq -r '[.[] | select(.id == '"$MANUAL_ID"')][0].returnJson' "$WORK/conf-rules.json")" \
  '{"id":"manual","name":"Manual Rule","age":1}'
check_eq "manual rule stays enabled" \
  "$(jq -r '[.[] | select(.id == '"$MANUAL_ID"')][0].enabled' "$WORK/conf-rules.json")" "true"
stop_pid "$AGENT_PID"; AGENT_PID=""

# ---------------------------------------------------------------- environment

echo "== environment=dev keeps drafts out of the default environment =="
start_agent "$WORK/agent-dev.log" "$DEMO_CLASSES" DEMO "$TOKEN" "env-check" "dev" 0 8
wait_for_log "$WORK/agent-dev.log" 'reported 7 @Mock method' 30
check_eq "dev scan creates 7 drafts in dev" \
  "$(grep -o '"created":7' "$WORK/agent-dev.log" | head -1)" '"created":7'
api "$BASE/api/projects/$PROJECT_ID/method-rules?environment=dev" >"$WORK/rules-dev.json"
check_eq "dev drafts are stored in dev" \
  "$(jq '[.[] | select(.source == "ANNOTATION")] | length' "$WORK/rules-dev.json")" "7"
check_eq "dev drafts keep the dev environment id" \
  "$(jq '[.[] | select(.environmentId == '"$DEV_ENV_ID"')] | length' "$WORK/rules-dev.json")" "7"
rules_json >"$WORK/rules-default-after-dev.json"
check_eq "default environment still has exactly 7 annotation rules" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .environmentId == '"$DEFAULT_ENV_ID"')] | length' "$WORK/rules-default-after-dev.json")" "7"
stop_pid "$AGENT_PID"; AGENT_PID=""

# ---------------------------------------------------------------- auth

echo "== Annotation endpoint enforces project tokens =="
jq -n '{
  projectCode: "DEMO",
  agentId: "auth-check",
  annotations: [{
    className: "com.example.demo.AuthProbe",
    methodName: "probe",
    signature: "com.example.demo.AuthProbe#probe()",
    paramTypes: [],
    returnType: "java.lang.String",
    returnJson: "\"probe\""
  }]
}' >"$WORK/auth-payload.json"
check_code "missing token is rejected" \
  "$(command curl -sS -o "$WORK/auth-none.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
    -H 'Content-Type: application/json' \
    --data-binary @"$WORK/auth-payload.json")" 401
check_code "wrong token is rejected" \
  "$(command curl -sS -o "$WORK/auth-wrong.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
    -H 'Content-Type: application/json' -H 'X-Agent-Token: wrong-token' \
    --data-binary @"$WORK/auth-payload.json")" 401
jq '.projectCode = "NO-SUCH-PROJECT"' "$WORK/auth-payload.json" >"$WORK/auth-unknown-payload.json"
check_code "unknown project is rejected" \
  "$(command curl -sS -o "$WORK/auth-unknown.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
    -H 'Content-Type: application/json' -H "X-Agent-Token: $TOKEN" \
    --data-binary @"$WORK/auth-unknown-payload.json")" 404

AUTH_CODE="ANN-AUTH-$(date +%s)"
auth_project_code="$(api -o "$WORK/auth-project.json" -w '%{http_code}' -X POST "$BASE/api/projects" \
  -H 'Content-Type: application/json' \
  -d "{\"code\":\"$AUTH_CODE\",\"name\":\"Annotation auth\",\"description\":\"verify token\"}")"
check_code "create auth project" "$auth_project_code" 201
AUTH_ID="$(jf "$WORK/auth-project.json" '.id')"
api "$BASE/api/projects/$AUTH_ID/tokens" >"$WORK/auth-tokens.json"
AUTH_TOKEN="$(jf "$WORK/auth-tokens.json" '.agentToken')"
jq --arg code "$AUTH_CODE" '.projectCode = $code' "$WORK/auth-payload.json" >"$WORK/auth-report.json"
check_code "valid report is accepted" \
  "$(command curl -sS -o "$WORK/auth-ok.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
    -H 'Content-Type: application/json' -H "X-Agent-Token: $AUTH_TOKEN" \
    --data-binary @"$WORK/auth-report.json")" 202
check_eq "valid report creates one draft" "$(jf "$WORK/auth-ok.json" '.created')" "1"
jq '.annotations = []' "$WORK/auth-report.json" >"$WORK/auth-empty.json"
check_code "empty report fails validation" \
  "$(command curl -sS -o "$WORK/auth-empty-response.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
    -H 'Content-Type: application/json' -H "X-Agent-Token: $AUTH_TOKEN" \
    --data-binary @"$WORK/auth-empty.json")" 400
check_contains "empty report explains the validation failure" \
  "$(cat "$WORK/auth-empty-response.json")" "annotations 不能为空"

# ---------------------------------------------------------------- UI smoke

if [[ "${RUN_UI_SMOKE:-0}" == "1" ]]; then
  echo "== UI smoke (1280x800) =="
  if [[ ! -d "$ROOT/frontend/node_modules" ]]; then
    bad "frontend node_modules missing; run npm install"
  else
    ( cd "$ROOT/frontend" && BACKEND_PORT="$PORT" npm run build >"$WORK/ui-build.log" 2>&1 ) || true
    ( cd "$ROOT/frontend" && BACKEND_PORT="$PORT" npm run preview -- --port 4177 >"$WORK/preview.log" 2>&1 ) &
    PREVIEW_PID=$!
    if wait_for_http "http://127.0.0.1:4177/" 30; then
      ok "preview started on 4177 against $PORT"
    else
      bad "preview failed to start"
      tail -20 "$WORK/preview.log"
    fi
    CHROME_BIN="${CHROME_BIN:-/Applications/Google Chrome.app/Contents/MacOS/Google Chrome}"
    CDP_PORT="${CDP_PORT:-9224}"
    if [[ -x "$CHROME_BIN" ]]; then
      "$CHROME_BIN" --headless=new --disable-gpu --no-first-run --no-default-browser-check \
        --remote-debugging-port="$CDP_PORT" --user-data-dir="$WORK/chrome" about:blank \
        >"$WORK/chrome.log" 2>&1 &
      CHROME_PID=$!
      wait_for_http "http://127.0.0.1:$CDP_PORT/json/version" 30 \
        && ok "headless Chrome ready on $CDP_PORT" || bad "headless Chrome did not start"
    else
      bad "Chrome not found; set CHROME_BIN"
    fi
    sleep 2
    if UI_CDP="http://127.0.0.1:$CDP_PORT" UI_APP="http://127.0.0.1:4177" \
        UI_PROJECT_ID="$PROJECT_ID" UI_SHOT="$WORK/ui-confirm.png" \
        node "$ROOT/scripts/verify-annotation-ui.mjs" >"$WORK/ui-result.json" 2>"$WORK/ui-error.log"; then
      ok "UI smoke passed"
      cat "$WORK/ui-result.json"
    else
      bad "UI smoke failed"
      cat "$WORK/ui-result.json" 2>/dev/null
      cat "$WORK/ui-error.log" >&2
    fi
    if wait_for_log "$WORK/agent-stable2.log" 'classNumber=42' 20; then
      ok "UI-confirmed classLevelNumber took effect in the business JVM"
    else
      bad "UI-confirmed classLevelNumber was not observed by the agent"
    fi
  fi
fi

# ---------------------------------------------------------------- orphan

echo "== Removing an annotation marks the rule ORPHANED =="
stop_pid "$AGENT_PID"; AGENT_PID=""
stop_pid "$STABLE2_PID"; STABLE2_PID=""
mkdir -p "$WORK/removal-classes"
cp -R "$DEMO_CLASSES/." "$WORK/removal-classes/"
mkdir -p "$WORK/removal-src/com/example/demo"
cp "$ROOT/demo-app/src/main/java/com/example/demo/AnnotatedDemoService.java" \
  "$WORK/removal-src/com/example/demo/AnnotatedDemoService.java"
python3 - "$WORK/removal-src/com/example/demo/AnnotatedDemoService.java" <<'PY'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
needle = "    @Mock\n    public boolean annotatedFlag()"
if needle not in text:
    raise SystemExit("annotatedFlag annotation not found")
text = text.replace(needle, "    public boolean annotatedFlag()", 1)
open(path, "w", encoding="utf-8").write(text)
PY
javac -cp "$WORK/removal-classes:$ANNOTATIONS_JAR" -d "$WORK/removal-classes" \
  "$WORK/removal-src/com/example/demo/AnnotatedDemoService.java" || bad "failed to compile removal variant"
start_agent "$WORK/agent-removed.log" "$WORK/removal-classes:$ANNOTATIONS_JAR" DEMO "$TOKEN" "" "" 0 10
wait_for_log "$WORK/agent-removed.log" 'reported 6 @Mock method' 30
check_eq "removal variant reports 6 annotations" \
  "$(grep -o '"received":6' "$WORK/agent-removed.log" | head -1)" '"received":6'
check_eq "backend marks exactly one rule orphaned" \
  "$(grep -o '"orphaned":1' "$WORK/agent-removed.log" | head -1)" '"orphaned":1'
rules_json >"$WORK/rules-orphan.json"
check_eq "removed annotation state is ORPHANED" \
  "$(annotation_rule "$WORK/rules-orphan.json" AnnotatedDemoService annotatedFlag '' | jq -r '.annotationState')" "ORPHANED"
if [[ -n "$(annotation_rule "$WORK/rules-orphan.json" AnnotatedDemoService annotatedFlag '' | jq -r '.orphanedAt // empty')" ]]; then
  ok "orphanedAt timestamp is recorded"
else
  bad "orphanedAt timestamp is missing"
fi
ORPHAN="$(annotation_rule "$WORK/rules-orphan.json" AnnotatedDemoService annotatedFlag '')"
code="$(update_rule "$ORPHAN" "true" true true)"
check_code "orphaned rule cannot be enabled" "$code" 400
check_contains "rejection explains the orphan state" "$(cat "$WORK/update.json")" "孤立规则"
stop_pid "$AGENT_PID"; AGENT_PID=""

echo "== Restoring the annotation returns the rule to ACTIVE =="
start_agent "$WORK/agent-restored.log" "$DEMO_CLASSES" DEMO "$TOKEN" "" "" 2 60
wait_for_log "$WORK/agent-restored.log" 'reported 7 @Mock method' 45
check_eq "restored scan reports 7 annotations again" \
  "$(grep -o '"received":7' "$WORK/agent-restored.log" | head -1)" '"received":7'
rules_json >"$WORK/rules-restored.json"
check_eq "restored rule is ACTIVE again" \
  "$(annotation_rule "$WORK/rules-restored.json" AnnotatedDemoService annotatedFlag '' | jq -r '.annotationState')" "ACTIVE"
check_eq "orphanedAt is cleared after re-scan" \
  "$(annotation_rule "$WORK/rules-restored.json" AnnotatedDemoService annotatedFlag '' | jq -r '.orphanedAt // "none"')" "none"
check_eq "still exactly 7 annotation rules in the default environment" \
  "$(jq '[.[] | select(.source == "ANNOTATION" and .environmentId == '"$DEFAULT_ENV_ID"')] | length' "$WORK/rules-restored.json")" "7"

echo
echo "PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -gt 0 ]]; then
  echo "backend log: $BACKEND_LOG"
  exit 1
fi
