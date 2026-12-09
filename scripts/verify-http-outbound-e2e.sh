#!/usr/bin/env bash
# Real -javaagent end-to-end verification for outbound HTTP interception.
#
# Starts an isolated backend (in-memory H2, random loopback port), a real local downstream and a
# separate application JVM that loads mock-agent.jar. It covers RestTemplate hit/miss, OkHttp
# hit/miss and the production gate (platform forbids mocking -> downstream is still called).
#
# Usage:
#   E2E_BUILD=1 scripts/verify-http-outbound-e2e.sh
#   E2E_SKIP_BUILD=1 scripts/verify-http-outbound-e2e.sh   # jars already built
#
# Never touches the resident 8081/5173 processes.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BACKEND_JAR="$ROOT/backend/target/mock-platform-backend.jar"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
CP_FILE="$ROOT/mock-agent/target/e2e-cp.txt"
HARNESS="$ROOT/scripts/e2e/HttpAgentE2e.java"
DOWNSTREAM="$ROOT/scripts/e2e/downstream.py"

PASS=0
FAIL=0
BACKEND_PID=""
DOWN_PID=""
WORK_DIR="$(mktemp -d -t mock-agent-e2e.XXXXXX)"
BACKEND_LOG="$WORK_DIR/backend.log"
AGENT_LOG="$WORK_DIR/agent.log"
DOWN_LOG="$WORK_DIR/downstream.log"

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

cleanup() {
  if [[ -n "$BACKEND_PID" ]]; then kill "$BACKEND_PID" 2>/dev/null || true; fi
  if [[ -n "$DOWN_PID" ]]; then kill "$DOWN_PID" 2>/dev/null || true; fi
  wait 2>/dev/null || true
  if [[ "$FAIL" -ne 0 ]]; then
    echo "  backend log: $BACKEND_LOG"
    echo "  agent log:   $AGENT_LOG"
    echo "  --- agent log tail ---"
    tail -40 "$AGENT_LOG" 2>/dev/null || true
    return
  fi
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

for tool in java javac python3 curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "$tool is required for verify-http-outbound-e2e.sh" >&2
    exit 1
  fi
done

if [[ "${E2E_BUILD:-0}" == "1" ]]; then
  MVN_BIN="${MVN:-mvn}"
  if ! command -v "$MVN_BIN" >/dev/null 2>&1; then
    echo "mvn was not found; set MVN=/path/to/mvn or build the jars first." >&2
    exit 1
  fi
  echo "== Build =="
  # shellcheck disable=SC2086
  if ! "$MVN_BIN" -B -q ${MAVEN_ARGS:-} -DskipTests package; then
    echo "maven build failed" >&2
    exit 1
  fi
fi

for file in "$BACKEND_JAR" "$AGENT_JAR" "$CP_FILE" "$HARNESS" "$DOWNSTREAM"; do
  if [[ ! -f "$file" ]]; then
    echo "missing $file; run 'mvn -DskipTests package' or set E2E_BUILD=1" >&2
    exit 1
  fi
done

free_port() {
  python3 - <<'PY'
import socket
sock = socket.socket()
sock.bind(("127.0.0.1", 0))
print(sock.getsockname()[1])
sock.close()
PY
}

BACKEND_PORT="$(free_port)"
BASE="http://127.0.0.1:$BACKEND_PORT"

echo "== Isolated services =="
python3 "$DOWNSTREAM" >"$DOWN_LOG" 2>"$WORK_DIR/downstream.err" &
DOWN_PID=$!
for _ in $(seq 1 50); do
  if [[ -s "$DOWN_LOG" ]]; then break; fi
  sleep 0.1
done
DOWN_PORT="$(head -1 "$DOWN_LOG" 2>/dev/null)"
if [[ ! "$DOWN_PORT" =~ ^[0-9]+$ ]]; then
  echo "downstream failed to start: $(cat "$WORK_DIR/downstream.err" 2>/dev/null)" >&2
  exit 1
fi
DOWN="http://127.0.0.1:$DOWN_PORT"
echo "  downstream $DOWN"
echo "  platform   $BASE"

BACKEND_PORT="$BACKEND_PORT" \
SPRING_DATASOURCE_URL="jdbc:h2:mem:e2e_$$;DB_CLOSE_DELAY=-1" \
MOCK_AUTH_ENABLED=false \
MOCK_AGENT_CLEANUP_ENABLED=false \
MOCK_LOG_CLEANUP_ENABLED=false \
java -jar "$BACKEND_JAR" >"$BACKEND_LOG" 2>&1 &
BACKEND_PID=$!

ready=0
for _ in $(seq 1 120); do
  projects="$(curl -fsS "$BASE/api/projects" 2>/dev/null || true)"
  if [[ -n "$projects" ]] && jq -e '.[] | select(.code == "DEMO")' >/dev/null 2>&1 <<<"$projects"; then
    ready=1
    break
  fi
  if ! kill -0 "$BACKEND_PID" 2>/dev/null; then break; fi
  sleep 0.5
done
if [[ "$ready" != "1" ]]; then
  echo "backend did not become ready; tail:" >&2
  tail -30 "$BACKEND_LOG" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.[] | select(.code == "DEMO") | .id' <<<"$projects" | head -1)"
echo "  project DEMO id=$PROJECT_ID"

create_env() {
  local code="$1" name="$2" response id
  response="$(curl -sS -X POST "$BASE/api/projects/$PROJECT_ID/environments" \
    -H 'Content-Type: application/json' \
    -d "$(jq -n --arg code "$code" --arg name "$name" \
      '{code:$code, name:$name, description:"javaagent e2e", production:false}')")"
  id="$(jq -r '.id // empty' <<<"$response")"
  if [[ -z "$id" ]]; then
    echo "could not create environment $code: $response" >&2
    return 1
  fi
  printf '%s' "$id"
}

create_rule() {
  local name="$1" path="$2" body="$3" env="$4" response id
  response="$(curl -sS -X POST "$BASE/api/projects/$PROJECT_ID/http-rules" \
    -H 'Content-Type: application/json' \
    -d "$(jq -n --arg name "$name" --arg path "$path" --arg body "$body" \
      --arg target "127.0.0.1:$DOWN_PORT" --argjson env "$env" \
      '{name:$name, path:$path, method:"GET", bodyMatchType:"NONE",
        statusCode:200, contentType:"text/plain", responseBody:$body,
        delayMs:0, priority:10, enabled:true, environmentId:$env,
        permanent:true, targetHost:$target}')")"
  id="$(jq -r '.id // empty' <<<"$response")"
  if [[ -z "$id" ]]; then
    echo "could not create rule $name: $response" >&2
    return 1
  fi
}

echo "== Fixtures =="
DEV_ENV="$(create_env e2e-dev 'E2E Dev')" || exit 1
GATE_ENV="$(create_env e2e-gate 'E2E Gate')" || exit 1
create_rule e2e-resttemplate /api/e2e/rt-hit MOCK-RT "$DEV_ENV" || exit 1
create_rule e2e-okhttp /api/e2e/ok-hit MOCK-OK "$DEV_ENV" || exit 1
create_rule e2e-restclient /api/e2e/rc-hit MOCK-RC "$DEV_ENV" || exit 1
create_rule e2e-webclient /api/e2e/web-hit MOCK-WC "$DEV_ENV" || exit 1
create_rule e2e-gate /api/e2e/gate GATE-MOCK "$GATE_ENV" || exit 1
echo "  dev env=$DEV_ENV, gate env=$GATE_ENV, rules targeted at 127.0.0.1:$DOWN_PORT"

CP="$(cat "$CP_FILE")"
mkdir -p "$WORK_DIR/classes"
javac -cp "$CP" -d "$WORK_DIR/classes" "$HARNESS" || exit 1

run_agent() {
  local mode="$1" environment="$2" out="$3"
  MOCK_AGENT_HTTP_INTERCEPT_CLIENTS=resttemplate,okhttp,webclient \
  java -javaagent:"$AGENT_JAR=base_url=$BASE,project=DEMO,environment=$environment,refreshSeconds=1" \
    -cp "$WORK_DIR/classes:$CP" e2e.HttpAgentE2e "$mode" "$DOWN" >"$out" 2>"$AGENT_LOG"
}

line_value() { # KEY=value
  sed -n "s/^$1=//p" "$2" | head -1
}

echo "== Dev JVM: hit rewrite and miss pass-through =="
run_agent dev e2e-dev "$WORK_DIR/dev.out"
DEV_EXIT=$?
check_eq "application JVM exited cleanly" "$DEV_EXIT" "0"
check_eq "RestTemplate hit is rewritten" "$(line_value RT_HIT "$WORK_DIR/dev.out")" "MOCK-RT"
check_eq "RestTemplate miss passes through" "$(line_value RT_MISS "$WORK_DIR/dev.out")" "REAL"
check_eq "OkHttp hit is rewritten" "$(line_value OK_HIT "$WORK_DIR/dev.out")" "MOCK-OK"
check_eq "OkHttp miss passes through" "$(line_value OK_MISS "$WORK_DIR/dev.out")" "REAL"
check_eq "RestClient hit is rewritten" "$(line_value RC_HIT "$WORK_DIR/dev.out")" "MOCK-RC"
check_eq "RestClient miss passes through" "$(line_value RC_MISS "$WORK_DIR/dev.out")" "REAL"
check_eq "WebClient hit is rewritten" "$(line_value WC_HIT "$WORK_DIR/dev.out")" "MOCK-WC"
check_eq "WebClient miss passes through" "$(line_value WC_MISS "$WORK_DIR/dev.out")" "REAL"
check_contains "agent reports the OkHttp weave" "$(cat "$AGENT_LOG")" "woven okhttp3.OkHttpClient#newCall"
check_eq "mocked RestTemplate path never reached downstream" \
  "$(grep -c '^/api/e2e/rt-hit$' "$DOWN_LOG" || true)" "0"
check_eq "mocked OkHttp path never reached downstream" \
  "$(grep -c '^/api/e2e/ok-hit$' "$DOWN_LOG" || true)" "0"
check_eq "mocked RestClient path never reached downstream" \
  "$(grep -c '^/api/e2e/rc-hit$' "$DOWN_LOG" || true)" "0"
check_eq "mocked WebClient path never reached downstream" \
  "$(grep -c '^/api/e2e/web-hit$' "$DOWN_LOG" || true)" "0"
check_eq "unmatched RestTemplate path reached downstream" \
  "$(grep -c '^/api/e2e/rt-miss$' "$DOWN_LOG" || true)" "1"
check_eq "unmatched OkHttp path reached downstream" \
  "$(grep -c '^/api/e2e/ok-miss$' "$DOWN_LOG" || true)" "1"
check_eq "unmatched RestClient path reached downstream" \
  "$(grep -c '^/api/e2e/rc-miss$' "$DOWN_LOG" || true)" "1"
check_eq "unmatched WebClient path reached downstream" \
  "$(grep -c '^/api/e2e/web-miss$' "$DOWN_LOG" || true)" "1"

echo "== Production gate: platform forbids mocking =="
gate_update="$(curl -sS -X PUT "$BASE/api/environments/$GATE_ENV" \
  -H 'Content-Type: application/json' \
  -d '{"name":"E2E Gate","description":"javaagent e2e","production":true}')"
check_eq "gate environment is production" "$(jq -r '.production' <<<"$gate_update")" "true"
headers="$(curl -sS -D - -o /dev/null \
  "$BASE/api/agent/http-rules?projectCode=DEMO&environment=e2e-gate")"
check_contains "agent rules announce X-Mock-Allowed: false" "$headers" "X-Mock-Allowed: false"
check_contains "agent rules announce the production reason" "$headers" "PRODUCTION_ENVIRONMENT"
check_eq "production agent rules payload is empty" \
  "$(curl -sS "$BASE/api/agent/http-rules?projectCode=DEMO&environment=e2e-gate")" "[]"

run_agent gate e2e-gate "$WORK_DIR/gate.out"
GATE_EXIT=$?
check_eq "production application JVM exited cleanly" "$GATE_EXIT" "0"
check_eq "production call is not mocked" "$(line_value PROD_GATE "$WORK_DIR/gate.out")" "REAL"
check_contains "agent logs the production block" "$(cat "$AGENT_LOG")" \
  "outbound HTTP mocking disabled for this environment"
check_eq "production path reached downstream" \
  "$(grep -c '^/api/e2e/gate$' "$DOWN_LOG" || true)" "1"

echo
echo "== Summary =="
echo "  passed: $PASS, failed: $FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  echo "  dev output:"; sed 's/^/    /' "$WORK_DIR/dev.out" 2>/dev/null || true
  echo "  gate output:"; sed 's/^/    /' "$WORK_DIR/gate.out" 2>/dev/null || true
  exit 1
fi
echo "  real -javaagent outbound E2E passed"
