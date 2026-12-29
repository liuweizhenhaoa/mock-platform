#!/usr/bin/env bash
# Response-sequence per-step fault verification (backlog #10, R13).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file db and proves that a sequence
# step can carry its own 超时/断连 fault: the step fault overrides the rule-level one, an explicit
# "none" step answers in full even while the rule is faulted, and a step without a fault setting
# inherits the rule. Also pins the save/load round trip, the import validation errors, the console
# log wording and the export bundle carrying step faults. The resident 8081 and DEMO data are never
# touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[seq-step-fault] %s\n' "$*"; }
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

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { log "FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { log "FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

free_port() {
  node -e '
    const net = require("net")
    const server = net.createServer()
    server.listen(0, "127.0.0.1", () => {
      const port = server.address().port
      server.close(() => process.stdout.write(String(port)))
    })
  '
}
PORT=""
while true; do
  candidate="$(free_port)"
  case " $RESIDENT_PORTS " in *" $candidate "*) continue ;; esac
  PORT="$candidate"; break
done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-seq-step-fault.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="SFG$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[seq-step-fault] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
    >>"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!
log "starting isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"
ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; log "FAIL: backend did not become ready" >&2; exit 1; }

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

# Raw mock hit through the serving path. Leaves HEADER_FILE / CURL_EXIT / HIT_BODY / TIME_TOTAL set.
HIT_HEADERS="$TMP_DIR/hit.headers"
hit() { # hit <path>
  local out
  out="$(command curl -sS -D "$HIT_HEADERS" -o "$TMP_DIR/hit.body" -w '%{time_total}' \
    --max-time 8 -H 'X-Mock-Env: default' "$BASE/mock/$PROJECT_CODE$1" 2>"$TMP_DIR/hit.err")"
  CURL_EXIT=$?
  TIME_TOTAL="$out"
  HIT_BODY="$(cat "$TMP_DIR/hit.body" 2>/dev/null)"
}
header_of() { # header_of <name> — case-insensitive, from the last hit (BSD awk has no IGNORECASE)
  local name="${1%:}"
  tr -d '\r' < "$HIT_HEADERS" | awk -v n="$(printf '%s' "$name" | tr '[:upper:]' '[:lower:]')" \
    'tolower($1)==n":" {print $2; exit}'
}
check_header() {
  local desc="$1" name="$2" expected="$3" actual
  actual="$(header_of "$name")"
  check_eq "$desc" "${actual:-missing}" "$expected"
}
check_no_header() {
  local desc="$1" name="$2" actual
  actual="$(header_of "$name")"
  if [[ -z "$actual" ]]; then ok "$desc"; else bad "$desc (got '$actual')"; fi
}
check_broken() { # the connection must end before the promised body: curl exit != 0
  local desc="$1"
  if [[ "$CURL_EXIT" -ne 0 ]]; then ok "$desc (curl exit $CURL_EXIT)"; else bad "$desc (curl exited 0)"; fi
}

echo "== Fixture: project + two sequence rules (A: step faults only, B: rule fault + per-step mix) =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"单步故障验证\",\"description\":\"seq step fault\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"

SEQ_A='{"mode":"loop","steps":[{"statusCode":200,"responseBody":"{\"state\":\"ok\"}"},{"statusCode":500,"responseBody":"{\"state\":\"dead\"}","faultInjection":{"mode":"reset"}},{"statusCode":503,"responseBody":"{\"state\":\"cold\"}","faultInjection":{"mode":"timeout","holdMs":1000}}]}'
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"seq-a\",\"path\":\"/api/seq-a\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"base\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true,\"responseSequence\":$SEQ_A}"
check_code "create rule A (per-step faults, no rule fault)" "$HTTP_STATUS" 200 201
RA_ID="$(echo "$RESP_BODY" | jq -r '.id')"

SEQ_B='{"mode":"loop","steps":[{"statusCode":500,"responseBody":"{\"state\":\"boom\"}","faultInjection":{"mode":"reset"}},{"statusCode":200,"responseBody":"{\"state\":\"sprint\"}","faultInjection":{"mode":"none"}},{"statusCode":503,"responseBody":"{\"state\":\"cold\"}"}]}'
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"seq-b\",\"path\":\"/api/seq-b\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"base\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true,\"faultInjection\":{\"mode\":\"timeout\",\"holdMs\":1000},\"responseSequence\":$SEQ_B}"
check_code "create rule B (rule timeout + step overrides)" "$HTTP_STATUS" 200 201

echo "== Rule A: step 1 normal / step 2 resets / step 3 holds then breaks, loop keeps rotating =="
hit /api/seq-a
check_eq "step 1 answers in full" "$([[ $CURL_EXIT -eq 0 ]] && echo yes || echo no)" "yes"
check_header "step 1 step header" 'X-Mock-Sequence-Step:' '1'
check_no_header "step 1 has no fault header" 'X-Mock-Fault:'
[[ "$HIT_BODY" == *'"ok"'* ]] && ok "step 1 body survives" || bad "step 1 body survived? got '$HIT_BODY'"

hit /api/seq-a
check_header "step 2 marks reset" 'X-Mock-Fault:' 'reset'
check_header "step 2 reset holds nothing" 'X-Mock-Fault-Hold-Ms:' '0'
check_header "step 2 still counted as hit" 'X-Mock-Result:' 'HIT'
check_broken "step 2 breaks the connection"

hit /api/seq-a
check_header "step 3 marks timeout" 'X-Mock-Fault:' 'timeout'
check_header "step 3 keeps its hold time" 'X-Mock-Fault-Hold-Ms:' '1000'
check_broken "step 3 breaks after holding"
held_ok="$(node -e 'process.stdout.write(String(Number(process.argv[1]) >= 0.9))' "$TIME_TOTAL")"
check_eq "step 3 held ~1s before breaking (time_total $TIME_TOTAL)" "$held_ok" "true"

hit /api/seq-a
check_header "loop wraps back to step 1" 'X-Mock-Sequence-Step:' '1'
check_no_header "step 1 normal again (fault does not stick)" 'X-Mock-Fault:'
check_eq "step 1 complete after one loop" "$([[ $CURL_EXIT -eq 0 ]] && echo yes || echo no)" "yes"

echo "== Rule B: step reset overrides rule timeout, explicit none answers in full, bare step inherits =="
hit /api/seq-b
check_header "B step 1 overrides rule timeout with reset" 'X-Mock-Fault:' 'reset'
check_header "B step 1 override drops the hold" 'X-Mock-Fault-Hold-Ms:' '0'
check_broken "B step 1 breaks immediately"

hit /api/seq-b
check_no_header "B step 2 (none) shows no fault header" 'X-Mock-Fault:'
check_eq "B step 2 body arrives complete" "$([[ $CURL_EXIT -eq 0 && "$HIT_BODY" == *'"sprint"'* ]] && echo yes || echo no)" "yes"
head -1 "$HIT_HEADERS" | grep -q ' 200' && ok "B step 2 status line is 200" || bad "B step 2 status line: $(head -1 "$HIT_HEADERS")"

hit /api/seq-b
check_header "B step 3 inherits the rule timeout" 'X-Mock-Fault:' 'timeout'
check_header "B step 3 inherits the rule hold time" 'X-Mock-Fault-Hold-Ms:' '1000'
check_broken "B step 3 breaks after the rule hold"

echo "== Round trip: the stored rules keep the three step states =="
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "A step 2 keeps reset" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$RA_ID" '.[] | select(.id==$id) | .responseSequence.steps[1].faultInjection.mode')" "reset"
check_eq "A step 3 keeps its 1000 ms hold" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$RA_ID" '.[] | select(.id==$id) | .responseSequence.steps[2].faultInjection.holdMs')" "1000"
RB_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.name=="seq-b") | .id')"
check_eq "B step 2 keeps explicit none" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$RB_ID" '.[] | select(.id==$id) | .responseSequence.steps[1].faultInjection.mode')" "none"
check_eq "B step 3 stays a bare inherit (null)" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$RB_ID" '.[] | select(.id==$id) | .responseSequence.steps[2].faultInjection == null')" "true"

echo "== Import validation: illegal step faults are refused with the step number =="
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"bad-mode\",\"path\":\"/api/bad-mode\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{}\",\"environmentId\":$DEFAULT_ENV_ID,\"responseSequence\":{\"mode\":\"last\",\"steps\":[{\"statusCode\":200,\"faultInjection\":{\"mode\":\"explode\"}}]}}"
check_code "unknown step fault mode refused" "$HTTP_STATUS" 400
check_eq "error names the step" "$(echo "$RESP_BODY" | jq -r '.message | test("第 1 步故障注入不合法")')" "true"
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"bad-hold\",\"path\":\"/api/bad-hold\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{}\",\"environmentId\":$DEFAULT_ENV_ID,\"responseSequence\":{\"mode\":\"last\",\"steps\":[{\"statusCode\":200},{\"statusCode\":200,\"faultInjection\":{\"mode\":\"timeout\",\"holdMs\":500}}]}}"
check_code "out-of-range step hold refused" "$HTTP_STATUS" 400
check_eq "error keeps the shared hold range wording" "$(echo "$RESP_BODY" | jq -r '.message | test("超时挂起时长需在 1000-60000")')" "true"

echo "== Console surfaces: sequence state, invocation log wording, export bundle =="
api GET "/api/http-rules/$RA_ID/sequence" ""
check_code "sequence state readable" "$HTTP_STATUS" 200
check_eq "state reports the loop mode" "$(echo "$RESP_BODY" | jq -r '.mode')" "loop"
api GET "/api/projects/$PROJECT_ID/logs?type=HTTP&page=0&size=50" ""
check_code "invocation logs listed" "$HTTP_STATUS" 200
check_eq "faulted step logged as no-usable-status" \
  "$(echo "$RESP_BODY" | jq -r '[.content[] | select(.responseSummary | startswith("000 "))] | length >= 4')" "true"
check_eq "reset step says 连接断开" \
  "$(echo "$RESP_BODY" | jq -r '[.content[] | select(.responseSummary | contains("「连接断开」"))] | length >= 2')" "true"
check_eq "sprint (none) step logged as a normal 200" \
  "$(echo "$RESP_BODY" | jq -r '[.content[] | select(.responseSummary | contains("sprint"))] | length >= 1')" "true"
api GET "/api/projects/$PROJECT_ID/export" ""
check_code "export bundle fetched" "$HTTP_STATUS" 200
check_eq "bundle keeps the step reset" \
  "$(echo "$RESP_BODY" | jq -r '.project.httpRules[] | select(.name=="seq-a") | .responseSequence.steps[1].faultInjection.mode')" "reset"
check_eq "bundle keeps the explicit none" \
  "$(echo "$RESP_BODY" | jq -r '.project.httpRules[] | select(.name=="seq-b") | .responseSequence.steps[1].faultInjection.mode')" "none"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
