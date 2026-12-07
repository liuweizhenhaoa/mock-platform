#!/usr/bin/env bash
# P0-5 agent observability: heartbeat, online/offline TTL, rule validation, failure list data.
# Starts an isolated backend + demo agent (no resident 8081 state is touched).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PORT="${AGENT_STATUS_PORT:-8083}"
BASE="http://127.0.0.1:${PORT}"
WORK_DIR="$(mktemp -d -t mock-agent-status.XXXXXX)"
COOKIE_JAR="$WORK_DIR/cookies"
BACKEND_LOG="$WORK_DIR/backend.log"
AGENT_LOG="$WORK_DIR/agent.log"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
BACKEND_JAR="$ROOT/backend/target/mock-platform-backend.jar"
DEMO_CLASSES="$ROOT/demo-app/target/classes"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
PASS=0
FAIL=0
BACKEND_PID=""
AGENT_PID=""

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

cleanup() {
  if [[ -n "$AGENT_PID" ]]; then
    kill "$AGENT_PID" >/dev/null 2>&1 || true
    wait "$AGENT_PID" >/dev/null 2>&1 || true
  fi
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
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
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:240})"; fi
}

check_ge() {
  local desc="$1" actual="$2" min="$3"
  if [[ "$actual" =~ ^[0-9]+$ ]] && [[ "$actual" -ge "$min" ]]; then
    ok "$desc ($actual >= $min)"
  else
    bad "$desc (expected >= $min, got '$actual')"
  fi
}

check_nonempty() {
  local desc="$1" value="$2"
  if [[ -n "$value" && "$value" != "null" ]]; then ok "$desc"; else bad "$desc (empty)"; fi
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-agent-status.sh" >&2
  exit 1
fi
for artifact in "$BACKEND_JAR" "$AGENT_JAR" "$DEMO_CLASSES"; do
  if [[ ! -e "$artifact" ]]; then
    echo "Missing build artifact: $artifact" >&2
    echo "Run: ~/tools/apache-maven-3.9.11/bin/mvn -B -s ~/tools/maven-settings-aliyun.xml package -DskipTests" >&2
    exit 1
  fi
done
if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then
  echo "Port $PORT already has a running service; choose AGENT_STATUS_PORT." >&2
  exit 1
fi

echo "== Start isolated backend on $PORT =="
MOCK_ADMIN_USER="$ADMIN_USER" MOCK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
java -jar "$BACKEND_JAR" \
  --server.port="$PORT" \
  --server.address=127.0.0.1 \
  --spring.datasource.url="jdbc:h2:file:$WORK_DIR/mockdb" \
  --mock.skip-password-change=true \
  --mock.agent.offline-after-seconds=4 \
  > "$BACKEND_LOG" 2>&1 &
BACKEND_PID=$!
backend_ok=0
for _ in $(seq 1 60); do
  sleep 0.5
  if command curl -sf "$BASE/api/health" | grep -q mock-platform; then
    backend_ok=1
    break
  fi
done
if [[ "$backend_ok" != "1" ]]; then
  echo "Backend failed to start. Last lines:" >&2
  tail -40 "$BACKEND_LOG" >&2
  exit 1
fi
ok "isolated backend started (pid $BACKEND_PID)"

echo "== Login and project/token =="
login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/auth/login")"
check_eq "login on isolated instance" "$login_code" "200"
must_change="$(jq -r '.mustChangePassword // false' "$WORK_DIR/login.json")"
check_eq "skip-password-change instance is usable" "$must_change" "false"
project_json="$(api "$BASE/api/projects")"
project_id="$(printf '%s' "$project_json" | jq -r '.[] | select(.code=="DEMO") | .id' | head -1)"
if [[ -z "$project_id" || "$project_id" == "null" ]]; then
  echo "DEMO project not found" >&2
  exit 1
fi
agent_token="$(api "$BASE/api/projects/$project_id/tokens" | jq -r '.agentToken // empty')"
check_nonempty "agent token is available" "$agent_token"

echo "== Heartbeat auth =="
bad_token_code="$(command curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE/api/agent/heartbeat" \
  -H 'Content-Type: application/json' -H 'X-Agent-Token: wrong-token' \
  -d "{\"projectCode\":\"DEMO\",\"agentId\":\"probe\",\"pid\":1,\"ruleStatuses\":[]}")"
check_eq "heartbeat rejects invalid agent token" "$bad_token_code" "401"
missing_token_code="$(command curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE/api/agent/heartbeat" \
  -H 'Content-Type: application/json' \
  -d "{\"projectCode\":\"DEMO\",\"agentId\":\"probe\",\"pid\":1,\"ruleStatuses\":[]}")"
check_eq "heartbeat requires agent token" "$missing_token_code" "401"
missing_project_code="$(command curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE/api/agent/heartbeat" \
  -H 'Content-Type: application/json' -H "X-Agent-Token: $agent_token" \
  -d "{\"projectCode\":\"MISSING\",\"agentId\":\"probe\",\"pid\":1,\"ruleStatuses\":[]}")"
check_eq "heartbeat validates projectCode" "$missing_project_code" "404"

echo "== Agent starts: online, pid, loaded rules =="
before_agents="$(api "$BASE/api/projects/$project_id/agents")"
check_eq "no agent reports before startup" "$(printf '%s' "$before_agents" | jq 'length')" "0"

java -javaagent:"$AGENT_JAR"=server="$BASE",projectCode=DEMO,token="$agent_token",refreshSeconds=1,heartbeatSeconds=1 \
  -cp "$DEMO_CLASSES" com.example.demo.AgentStatusDemo 120 \
  > "$AGENT_LOG" 2>&1 &
AGENT_PID=$!

online="false"
for _ in $(seq 1 40); do
  agents="$(api "$BASE/api/projects/$project_id/agents")"
  online="$(printf '%s' "$agents" | jq -r '.[0].online // false')"
  [[ "$online" == "true" ]] && break
  sleep 0.5
done
agents="$(api "$BASE/api/projects/$project_id/agents")"
check_eq "agents API shows online" "$online" "true"
check_eq "one agent row" "$(printf '%s' "$agents" | jq 'length')" "1"
check_eq "heartbeat pid matches JVM pid" "$(printf '%s' "$agents" | jq -r '.[0].pid')" "$AGENT_PID"
check_nonempty "hostname reported" "$(printf '%s' "$agents" | jq -r '.[0].host // ""')"
check_eq "agent version from manifest" "$(printf '%s' "$agents" | jq -r '.[0].version // ""')" "1.0.0"
check_eq "TTL override visible in API" "$(printf '%s' "$agents" | jq -r '.[0].ttlSeconds')" "4"

# The first heartbeat can arrive before the agent finishes reporting its loaded rules.
# Poll instead of asserting on a single snapshot to avoid a timing flake.
loaded_rules="0"
for _ in $(seq 1 40); do
  loaded_rules="$(printf '%s' "$agents" | jq -r '.[0].loadedRules // 0')"
  if [[ "$loaded_rules" =~ ^[0-9]+$ ]] && (( loaded_rules >= 2 )); then
    break
  fi
  sleep 0.5
  agents="$(api "$BASE/api/projects/$project_id/agents")"
done
check_ge "loadedRules >= 2" "$loaded_rules" "2"

sleep 2
agents="$(api "$BASE/api/projects/$project_id/agents")"
check_ge "instrumentedClasses >= 2" "$(printf '%s' "$agents" | jq -r '.[0].instrumentedClasses // 0')" "2"
check_eq "heartbeat carries rule statuses" "$(printf '%s' "$agents" | jq -r '.[0].ruleStatuses | length >= 2')" "true"

echo "== Rule validation: seeded rules =="
rules="$(api "$BASE/api/projects/$project_id/method-rules")"
get_user_id="$(printf '%s' "$rules" | jq -r '.[] | select(.className=="com.example.demo.UserService" and .methodName=="getUser") | .id' | head -1)"
greeting_id="$(printf '%s' "$rules" | jq -r '.[] | select(.className=="com.example.demo.DemoUtils" and .methodName=="greeting") | .id' | head -1)"
if [[ -z "$get_user_id" || -z "$greeting_id" ]]; then
  echo "Seeded method rules not found" >&2
  exit 1
fi

wait_rule() { # ruleId status code
  local rule_id="$1" expected_status="$2" expected_code="$3" body status code
  for _ in $(seq 1 30); do
    body="$(api "$BASE/api/projects/$project_id/method-rules" | jq -c --argjson id "$rule_id" '.[] | select(.id==$id)')"
    status="$(printf '%s' "$body" | jq -r '.validationStatus // ""')"
    code="$(printf '%s' "$body" | jq -r '.validationCode // ""')"
    if [[ "$status" == "$expected_status" && "$code" == "$expected_code" ]]; then
      printf '%s\n' "$body"
      return 0
    fi
    sleep 0.5
  done
  printf '%s\n' "$body"
  return 1
}

if wait_rule "$get_user_id" "VALID" "LOADED" > "$WORK_DIR/get-user.json"; then
  ok "seeded UserService#getUser is VALID/LOADED"
else
  bad "seeded UserService#getUser did not become VALID/LOADED: $(cat "$WORK_DIR/get-user.json")"
fi
check_eq "VALID rule has validatedAt" "$(jq -r '.validatedAt != null' "$WORK_DIR/get-user.json")" "true"

echo "== Rule validation: class/method/argument failures =="
create_rule() { # className method argType argValue returnJson
  local payload
  payload="$(jq -c -n \
    --arg className "$1" --arg methodName "$2" --arg argType "$3" \
    --arg argValue "$4" --arg returnJson "$5" \
    '{className:$className,methodName:$methodName,argMatchType:$argType,
      argMatchValue:(if $argType=="NONE" then null else $argValue end),
      returnJson:$returnJson,priority:0,enabled:true}')"
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" -X POST \
    "$BASE/api/projects/$project_id/method-rules" \
    -H 'Content-Type: application/json' -d "$payload"
}

missing_class_json="$(create_rule "com.example.demo.NoSuchClass" "run" "NONE" "" "{}")"
missing_class_id="$(printf '%s' "$missing_class_json" | jq -r '.id // empty')"
check_eq "new rule saved without waiting for agent" "$(printf '%s' "$missing_class_json" | jq -r '.validationStatus // ""')" "UNVERIFIED"
if wait_rule "$missing_class_id" "INVALID" "CLASS_NOT_FOUND" > "$WORK_DIR/class-missing.json"; then
  ok "wrong className -> INVALID/CLASS_NOT_FOUND"
else
  bad "wrong className did not become CLASS_NOT_FOUND: $(cat "$WORK_DIR/class-missing.json")"
fi
check_contains "CLASS_NOT_FOUND message names the class" "$(jq -r '.validationMessage // ""' "$WORK_DIR/class-missing.json")" "com.example.demo.NoSuchClass"

missing_method_json="$(create_rule "com.example.demo.UserService" "missingMethod" "NONE" "" "{}")"
missing_method_id="$(printf '%s' "$missing_method_json" | jq -r '.id // empty')"
if wait_rule "$missing_method_id" "INVALID" "METHOD_NOT_FOUND" > "$WORK_DIR/method-missing.json"; then
  ok "wrong methodName -> INVALID/METHOD_NOT_FOUND"
else
  bad "wrong methodName did not become METHOD_NOT_FOUND: $(cat "$WORK_DIR/method-missing.json")"
fi

arg_mismatch_json="$(create_rule "com.example.demo.UserService" "getUser" "EQUALS" "[1,2]" "\"x\"")"
arg_mismatch_id="$(printf '%s' "$arg_mismatch_json" | jq -r '.id // empty')"
if wait_rule "$arg_mismatch_id" "INVALID" "ARG_TYPE_MISMATCH" > "$WORK_DIR/arg-mismatch.json"; then
  ok "EQUALS [1,2] on one-arg method -> ARG_TYPE_MISMATCH"
else
  bad "argument mismatch not detected: $(cat "$WORK_DIR/arg-mismatch.json")"
fi
check_contains "ARG_TYPE_MISMATCH explains overload counts" "$(jq -r '.validationMessage // ""' "$WORK_DIR/arg-mismatch.json")" "overload parameter counts"

echo "== Rule update resets to UNVERIFIED, then heartbeat refreshes =="
update_payload='{"className":"com.example.demo.DemoUtils","methodName":"greeting","argMatchType":"EQUALS","argMatchValue":"agent","returnJson":"\"Hello from mock platform\"","priority":9,"enabled":true}'
update_code="$(api -o "$WORK_DIR/update.json" -w '%{http_code}' -X PUT \
  "$BASE/api/method-rules/$greeting_id" -H 'Content-Type: application/json' -d "$update_payload")"
check_eq "update succeeds while agent online" "$update_code" "200"
check_eq "update response is UNVERIFIED" "$(jq -r '.validationStatus // ""' "$WORK_DIR/update.json")" "UNVERIFIED"
check_eq "update clears previous result code" "$(jq -r '.validationCode // ""' "$WORK_DIR/update.json")" ""
if wait_rule "$greeting_id" "VALID" "LOADED" > "$WORK_DIR/greeting-revalidated.json"; then
  ok "next heartbeat revalidates updated rule to VALID/LOADED"
else
  bad "updated rule did not return to VALID/LOADED: $(cat "$WORK_DIR/greeting-revalidated.json")"
fi

echo "== Stop agent: offline by heartbeat TTL =="
last_heartbeat_before="$(api "$BASE/api/projects/$project_id/agents" | jq -r '.[0].lastHeartbeatAt // ""')"
kill "$AGENT_PID" >/dev/null 2>&1 || true
wait "$AGENT_PID" >/dev/null 2>&1 || true
AGENT_PID=""

offline="false"
offline_reason=""
for _ in $(seq 1 30); do
  agents="$(api "$BASE/api/projects/$project_id/agents")"
  offline="$(printf '%s' "$agents" | jq -r '.[0].online == false')"
  offline_reason="$(printf '%s' "$agents" | jq -r '.[0].offlineReason // ""')"
  [[ "$offline" == "true" && "$offline_reason" == "HEARTBEAT_TIMEOUT" ]] && break
  sleep 0.5
done
agents="$(api "$BASE/api/projects/$project_id/agents")"
check_eq "agent becomes offline after TTL" "$offline" "true"
check_eq "offline reason is heartbeat timeout" "$offline_reason" "HEARTBEAT_TIMEOUT"
check_ge "last heartbeat age reaches TTL" "$(printf '%s' "$agents" | jq -r '.[0].lastHeartbeatAgeSeconds // 0')" "4"
check_eq "no duplicate agent rows after restart" "$(printf '%s' "$agents" | jq 'length')" "1"
check_contains "offline last heartbeat preserved" "$(printf '%s' "$agents" | jq -r '.[0].lastHeartbeatAt // ""')" "${last_heartbeat_before:0:10}"
check_eq "rule status remains visible for failure list" "$(printf '%s' "$agents" | jq -r '.[0].ruleStatuses | length >= 5')" "true"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  echo "Backend log: $BACKEND_LOG (removed on exit; rerun with bash -x for details)" >&2
  exit 1
fi
