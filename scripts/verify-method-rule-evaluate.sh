#!/usr/bin/env bash
# Method-rule 试推演 entry verification (backlog #1, R16).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file db and drives the new
# POST /api/projects/{id}/method-rules/evaluate end to end: a would-be invocation is answered by
# the same shared dry-run engine the log-replay 「重新推演」 uses, so rule authors can verify
# 会命中/为什么不命中 without any agent traffic or existing logs. Pins the hit path, the
# disabled/arg-miss candidate story in priority order, the NO_RULE plain answer, environment
# scoping (plus unknown-code 404), input validation 400s, and — critically — that the entry is
# read-only: not a single METHOD log row appears afterwards. Flipping a rule's state changes the
# next answer, proving it evaluates current saved rules. The resident 8081 and DEMO data are
# never touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[method-evaluate] %s\n' "$*"; }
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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-method-evaluate.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="ME$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

stop_backend() {
  if [[ -n "$BACKEND_PID" ]] && kill -0 "$BACKEND_PID" >/dev/null 2>&1; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    for _ in $(seq 1 60); do
      kill -0 "$BACKEND_PID" >/dev/null 2>&1 || break
      sleep 0.5
    done
  fi
  BACKEND_PID=""
}

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  stop_backend
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[method-evaluate] kept temporary directory: %s\n' "$TMP_DIR"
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
ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; log "FAIL: backend did not become ready" >&2; exit 1; }
log "isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

evaluate() { # evaluate <json>
  api POST "/api/projects/$PROJECT_ID/method-rules/evaluate" "$1"
}

field() { echo "$RESP_BODY" | jq -r "${1}"; }

CLASS='com.demo.UserService'
METHOD='balance'

echo "== Fixture: one enabled CONTAINS rule + one disabled EQUALS rule =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"试推演验证\",\"description\":\"method evaluate gate\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(field '.id')"
api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"
api POST "/api/projects/$PROJECT_ID/method-rules" \
  "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"argMatchType\":\"CONTAINS\",\"argMatchValue\":\"vip\",\"returnJson\":\"{\\\"level\\\":\\\"vip\\\"}\",\"priority\":1,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create enabled CONTAINS rule" "$HTTP_STATUS" 200 201
RULE_A="$(field '.id')"
api POST "/api/projects/$PROJECT_ID/method-rules" \
  "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"argMatchType\":\"EQUALS\",\"argMatchValue\":\"frozen\",\"returnJson\":\"{\\\"level\\\":\\\"frozen\\\"}\",\"priority\":5,\"enabled\":false,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create disabled EQUALS rule" "$HTTP_STATUS" 200 201
RULE_B="$(field '.id')"

echo "== Hit path: current rules answer without any log or agent =="
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"[\\\"order-vip-1\\\"]\"}"
check_code "evaluate returns 200" "$HTTP_STATUS" 200
check_eq "row is replayable-shaped" "$(field '.replayable')/$(field '.kind')/$(field '.mode')" "true/METHOD/DRY_RUN"
check_eq "would match the enabled rule" "$(field '.wouldMatch')" "true"
check_eq "matched rule is A" "$(field '.matchedRuleId')" "$RULE_A"
check_eq "matched rule name carries the condition" "$(field '.matchedRuleName')" "balance [CONTAINS=vip]"
check_eq "return preview shown" "$(field '.returnJson | contains("vip")')" "true"
check_eq "default environment echoed" "$(field '.environment')" "default"
check_eq "target reads like the probe" "$(field '.target')" "$CLASS#$METHOD"
check_eq "note promises no new log" "$(field '.note | contains("不产生调用日志")')" "true"
check_eq "replayedAt present" "$(field '.replayedAt != null')" "true"
check_eq "args echoed for the record" "$(field '.args')" "[\"order-vip-1\"]"

echo "== Miss path: candidate story in agent order, reasons per rule =="
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"[\\\"plain-user\\\"]\"}"
check_eq "nothing matches now" "$(field '.wouldMatch')/$(field '.missReason')" "false/NO_MATCH_NOW"
check_eq "hint explains rules exist" "$(field '.hint | contains("该类名/方法名有规则")')" "true"
check_eq "both candidates considered" "$(field '.totalCandidates')" "2"
check_eq "candidates ordered by priority desc" "$(field ".candidates[0].ruleId")/$(field ".candidates[1].ruleId")" "$RULE_B/$RULE_A"
check_eq "disabled rule reports RULE failure" \
  "$(field '.candidates[0].failedConditions[0].message')" "规则已停用，不参与匹配"
check_eq "enabled rule reports ARGS failure" \
  "$(field '.candidates[1].failedConditions[0].message | contains("参数条件未满足")')" "true"

echo "== No-rule answers stay plain, unknown environments fail loudly =="
evaluate "{\"className\":\"com.demo.Unknown\",\"methodName\":\"ping\"}"
check_eq "unknown class says NO_RULE" "$(field '.wouldMatch')/$(field '.missReason')/$(field '.totalCandidates')" "false/NO_RULE/0"
check_eq "NO_RULE hint names the environment scope" \
  "$(field '.hint')" "当前环境没有匹配该类名/方法名的规则"
api POST "/api/projects/$PROJECT_ID/environments" '{"code":"staging","name":"预发","production":false}'
check_code "create staging environment" "$HTTP_STATUS" 200 201
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"[\\\"order-vip-1\\\"]\",\"environment\":\"staging\"}"
check_eq "staging sees no rules (per-environment scope)" "$(field '.environment')/$(field '.missReason')" "staging/NO_RULE"
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"environment\":\"nope\"}"
check_code "unknown environment code 404s" "$HTTP_STATUS" 404

echo "== Validation refuses before evaluation =="
evaluate "{\"className\":\"  \",\"methodName\":\"$METHOD\"}"
check_code "blank className refused" "$HTTP_STATUS" 400
check_eq "the 400 names the field" "$(field '.message | contains("类名不能为空")')" "true"
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"\"}"
check_code "blank methodName refused" "$HTTP_STATUS" 400
check_eq "the 400 names the field" "$(field '.message | contains("方法名不能为空")')" "true"
BIG="$(node -e 'process.stdout.write("x".repeat(20001))')"
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"$BIG\"}"
check_code "oversized args refused" "$HTTP_STATUS" 400
check_eq "the 400 states the cap" "$(field '.message | contains("参数文本最长 20000 字符")')" "true"

echo "== Read-only promise: a whole gate run writes zero METHOD logs =="
api GET "/api/projects/$PROJECT_ID/logs?type=METHOD&environment=default&page=0&size=10" ""
check_eq "no METHOD logs written by any evaluation" "$(field '.totalElements')" "0"
api GET "/api/projects/$PROJECT_ID/logs?page=0&size=10" ""
check_eq "and no logs of any kind" "$(field '.totalElements')" "0"

echo "== The answer follows the CURRENT rules, not a snapshot =="
api PUT "/api/method-rules/$RULE_B" \
  "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"argMatchType\":\"EQUALS\",\"argMatchValue\":\"frozen\",\"returnJson\":\"{\\\"level\\\":\\\"frozen\\\"}\",\"priority\":5,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "enable the EQUALS rule" "$HTTP_STATUS" 200
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"frozen\"}"
check_eq "higher-priority rule now wins" "$(field '.wouldMatch')/$(field '.matchedRuleId')" "true/$RULE_B"
check_eq "its return value is previewed" "$(field '.returnJson | contains("frozen")')" "true"
evaluate "{\"className\":\"$CLASS\",\"methodName\":\"$METHOD\",\"args\":\"[\\\"order-vip-1\\\"]\"}"
check_eq "vip args now hit A again (B fails EQUALS)" "$(field '.matchedRuleId')" "$RULE_A"
check_eq "B moved to an ARGS failure row" \
  "$(field '.candidates[0].failedConditions[0].message | contains("需要与期望值完全相等")')" "true"
api GET "/api/projects/$PROJECT_ID/logs?type=METHOD&environment=default&page=0&size=10" ""
check_eq "still zero METHOD logs at the end" "$(field '.totalElements')" "0"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
