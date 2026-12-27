#!/usr/bin/env bash
# Isolated end-to-end verification for invocation-log replay (第 4 轮交付的常备门禁).
#
# Starts a temporary H2 backend on a random loopback port and drives the whole replay contract
# over HTTP: HTTP live replay (chain + new log + masked-header evidence), fault-reset replay
# framing, MQ republish through the existing engine, METHOD dry-run replay (incl. the disabled
# rule explanation), the batch endpoint's mixed outcomes and the validation limits. It never
# contacts or restarts the resident 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, python3, node (free port picker).
# Optional knobs: KEEP_TEMP=1, JAR=<path>.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[log-replay-e2e] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
check_eq() { # desc expected actual
  if [[ "$2" == "$3" ]]; then ok "$1 ($3)"; else bad "$1 (expected $2, got $3)"; fi
}
check_contains() { # desc text needle
  if [[ "$2" == *"$3"* ]]; then ok "$1"; else bad "$1 (missing '$3' in ${2:0:220})"; fi
}
check_ge() { # desc min actual
  if [[ "$3" =~ ^[0-9]+$ ]] && (( $3 >= $2 )); then ok "$1 ($3 >= $2)"; else bad "$1 (expected >= $2, got $3)"; fi
}

for tool in node java curl jq python3; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[log-replay-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[log-replay-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-replay-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="RP$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[log-replay-e2e] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (db $TMP_DIR/mockdb), project $PROJECT_CODE"
env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
    >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!

ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
if [[ "$ready" != "1" ]]; then
  tail -40 "$TMP_DIR/backend.log" >&2
  echo "[log-replay-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
MOCK_HEADERS=""
call() { # call <METHOD> <path> <json-body-or-empty> [extra curl args...]
  local method="$1" path="$2" body="$3"
  shift 3
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' "$@")
  if [[ -n "$body" ]]; then args+=(-d "$body"); fi
  local out
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}
mock_call() { # mock_call <METHOD> <path> [extra curl args...] — fills RESP_BODY + MOCK_HEADERS
  local method="$1" path="$2"
  shift 2
  local out
  out="$(command curl -sS -m 8 -D "$TMP_DIR/mock.headers" -X "$method" "$BASE/mock/$PROJECT_CODE$path" "$@" -w $'\n%{http_code}')" || true
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  MOCK_HEADERS="$(tr -d '\r' < "$TMP_DIR/mock.headers" 2>/dev/null || true)"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"日志重放隔离 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[log-replay-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[log-replay-e2e] FAIL: project id missing: $RESP_BODY" >&2; exit 1; }
ENV_ID="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/environments" | jq -r 'map(select(.code=="default"))[0].id // .[0].id')"
[[ "$ENV_ID" != "null" && -n "$ENV_ID" ]] || { echo "[log-replay-e2e] FAIL: no default environment" >&2; exit 1; }
log "fixture: project=$PROJECT_ID env=$ENV_ID"

echo "== A1 HTTP 实时重放：走真实链路、留新日志、脱敏头不回传 =="
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$ENV_ID" '{name:"replay-target",path:"/api/replay-target",method:"ANY",bodyMatchType:"NONE",statusCode:200,contentType:"application/json",responseBody:"{\"mock\":\"replay-target\"}",delayMs:0,enabled:true,environmentId:$env,permanent:true}')"
TARGET_RULE_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$TARGET_RULE_ID" ]] && ok "target rule #$TARGET_RULE_ID created" || bad "target rule create: $RESP_BODY"

mock_call GET "/api/replay-target?a=1" -H "X-Mock-Env: default" -H "X-Biz-Id: live-7" -H "Authorization: Bearer top-secret"
check_contains "original call hit rule" "$MOCK_HEADERS" "X-Mock-Result: HIT"
A1_TRACE="$(grep -i '^x-mock-trace-id:' <<<"$MOCK_HEADERS" | awk '{print $2}' | tr -d '[:space:]')"
[[ -n "$A1_TRACE" ]] && ok "original trace $A1_TRACE" || bad "no trace header"

A1_LOG_ID="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&size=50" \
  | jq -r '[.content[] | select(.requestPath=="/api/replay-target")][0].id // empty')"
[[ -n "$A1_LOG_ID" ]] && ok "HTTP log found (#$A1_LOG_ID)" || bad "HTTP log not found"

call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A1_LOG_ID]}"
check_eq "A1 replay HTTP 200" "$HTTP_STATUS" "200"
check_eq "A1 replayable" "true" "$(jq -r '.results[0].replayable' <<<"$RESP_BODY")"
check_eq "A1 kind" "HTTP" "$(jq -r '.results[0].kind' <<<"$RESP_BODY")"
check_eq "A1 status" "200" "$(jq -r '.results[0].status' <<<"$RESP_BODY")"
check_eq "A1 matched" "true" "$(jq -r '.results[0].matched' <<<"$RESP_BODY")"
check_eq "A1 ruleId" "$TARGET_RULE_ID" "$(jq -r '.results[0].ruleId' <<<"$RESP_BODY")"
A1_RTRACE="$(jq -r '.results[0].traceId // ""' <<<"$RESP_BODY")"
[[ -n "$A1_RTRACE" && "$A1_RTRACE" != "$A1_TRACE" ]] && ok "A1 replay got a NEW trace ($A1_RTRACE)" || bad "A1 traceId: $A1_RTRACE"
check_contains "A1 bodyPreview carries mock body" "$(jq -r '.results[0].bodyPreview // ""' <<<"$RESP_BODY")" "replay-target"
check_ge "A1 skipped masked headers" 1 "$(jq -r '.results[0].skippedMaskedHeaders // 0' <<<"$RESP_BODY")"

command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?traceId=$A1_RTRACE" > "$TMP_DIR/replay-newlog.json"
check_eq "A1 replay left exactly one new log row" "1" "$(jq -r '.totalElements' "$TMP_DIR/replay-newlog.json")"
NEWREQ="$(jq -r '.content[0].requestHeaders // ""' "$TMP_DIR/replay-newlog.json")"
check_contains "A1 new log kept X-Biz-Id" "$NEWREQ" "live-7"
if [[ "$NEWREQ" == *"top-secret"* ]]; then bad "A1 leaked the secret header value"; else ok "A1 masked Authorization not replayed"; fi

echo "== A2 故障(reset)日志的重放按预期效果措辞 =="
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$ENV_ID" '{name:"replay-fault",path:"/api/replay-fault",method:"ANY",bodyMatchType:"NONE",statusCode:200,contentType:"application/json",responseBody:"{\"mock\":\"never\"}",delayMs:0,enabled:true,environmentId:$env,permanent:true,faultInjection:{mode:"reset"}}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || bad "fault rule create: $HTTP_STATUS $RESP_BODY"
mock_call GET "/api/replay-fault" -H "X-Mock-Env: default"
check_contains "fault rule hit on original call" "$MOCK_HEADERS" "X-Mock-Result: HIT"
HTTP_LOGS_BEFORE_A2="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&size=50" | jq -r '.totalElements')"
A2_LOG_ID="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&size=50" \
  | jq -r '[.content[] | select(.requestPath=="/api/replay-fault")][0].id // empty')"
[[ -n "$A2_LOG_ID" ]] && ok "fault HTTP log found (#$A2_LOG_ID)" || bad "fault HTTP log not found"
call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A2_LOG_ID]}"
A2_NOTE="$(jq -r '[.results[0].note // "", .results[0].bodyPreview // "", (.results[0].failed|tostring)] | join(" | ")' <<<"$RESP_BODY")"
check_eq "A2 replayable" "true" "$(jq -r '.results[0].replayable' <<<"$RESP_BODY")"
check_eq "A2 matched" "true" "$(jq -r '.results[0].matched' <<<"$RESP_BODY")"
check_contains "A2 note frames truncation as expected (故障注入)" "$A2_NOTE" "故障注入"
check_contains "A2 note frames truncation as expected (预期)" "$A2_NOTE" "预期"
A2_NEW="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=HTTP&size=50" | jq -r '.totalElements')"
check_ge "A2 replay added a log row" $((HTTP_LOGS_BEFORE_A2 + 1)) "$A2_NEW"

echo "== A3 MQ 日志重发走现有引擎 =="
call POST "/api/projects/$PROJECT_ID/mq/topics" '{"name":"orders.replay","description":"replay verify"}'
TOPIC_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$TOPIC_ID" ]] && ok "topic orders.replay #$TOPIC_ID" || bad "topic create: $RESP_BODY"
call POST "/api/mq/topics/$TOPIC_ID/rules" \
  "$(jq -nc --argjson env "$ENV_ID" '{name:"reply-1001",matchType:"CONTAINS",matchValue:"1001",replyBody:"{\"acked\":true}",delayMs:0,enabled:true,permanent:true,environmentId:$env}')"
MQ_RULE_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$MQ_RULE_ID" ]] && ok "mq rule #$MQ_RULE_ID" || bad "mq rule: $RESP_BODY"
call POST "/api/mq/topics/$TOPIC_ID/publish?environment=default" \
  '{"content":"{\"orderId\":1001}","headers":{"x-source":"replay-e2e"}}'
check_eq "publish HTTP 200" "$HTTP_STATUS" "200"
A3_LOG_ID="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=MQ&size=20" \
  | jq -r '[.content[] | select(.target|test("orders\\.replay"))][0].id // empty')"
[[ -n "$A3_LOG_ID" ]] && ok "MQ log found (#$A3_LOG_ID)" || bad "MQ log not found"
call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A3_LOG_ID]}"
check_eq "A3 replayable" "true" "$(jq -r '.results[0].replayable' <<<"$RESP_BODY")"
check_eq "A3 kind" "MQ" "$(jq -r '.results[0].kind' <<<"$RESP_BODY")"
check_eq "A3 matched" "true" "$(jq -r '.results[0].matched' <<<"$RESP_BODY")"
check_eq "A3 matchedRuleName" "reply-1001" "$(jq -r '.results[0].matchedRuleName' <<<"$RESP_BODY")"
A3_MSG="$(jq -r '.results[0].producedMessageId // ""' <<<"$RESP_BODY")"
[[ "$A3_MSG" =~ ^[0-9]+$ ]] && ok "A3 produced new message #$A3_MSG" || bad "A3 producedMessageId: $A3_MSG"
check_ge "A3 replies" 1 "$(jq -r '(.results[0].replies // []) | length' <<<"$RESP_BODY")"
# 每次发布留 2 行（PRODUCED + CONSUMED 自动回复），原始 + 重放 = 4。
check_eq "A3 topic rows = 2x(PUBLISH+REPLY) after replay" "4" \
  "$(command curl -sS "$BASE/api/mq/topics/$TOPIC_ID/messages" | jq -r 'if type=="array" then length else (.content|length) end')"

echo "== A4 METHOD 日志重放（dry-run，不产生新日志） =="
call POST "/api/projects/$PROJECT_ID/method-rules" \
  "$(jq -nc --argjson env "$ENV_ID" '{className:"com.demo.TradeService",methodName:"queryOrder",argMatchType:"CONTAINS",argMatchValue:"1001",returnJson:"{\"status\":\"PAID\"}",priority:50,enabled:true,environmentId:$env,permanent:true}')"
METHOD_RULE_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$METHOD_RULE_ID" ]] && ok "method rule #$METHOD_RULE_ID" || bad "method rule: $RESP_BODY"
call POST "/api/agent/hits" \
  "$(jq -nc --arg code "$PROJECT_CODE" '{projectCode:$code,environment:"default",className:"com.demo.TradeService",methodName:"queryOrder",args:"{\"orderId\":1001}",matched:true,ruleName:"e2e-queryOrder",returned:"{\"status\":\"PAID\"}",durationMs:3}')"
check_eq "agent hit report accepted" "202" "$HTTP_STATUS"
command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=METHOD&size=20" > "$TMP_DIR/method-logs-1.json"
A4_LOG_ID="$(jq -r '[.content[] | select(.target=="com.demo.TradeService#queryOrder")][0].id // empty' "$TMP_DIR/method-logs-1.json")"
METHOD_COUNT_BEFORE="$(jq -r '.totalElements' "$TMP_DIR/method-logs-1.json")"
[[ -n "$A4_LOG_ID" ]] && ok "METHOD log found (#$A4_LOG_ID)" || bad "METHOD log not found"
call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A4_LOG_ID]}"
check_eq "A4 replayable" "true" "$(jq -r '.results[0].replayable' <<<"$RESP_BODY")"
check_eq "A4 mode" "DRY_RUN" "$(jq -r '.results[0].mode' <<<"$RESP_BODY")"
check_eq "A4 wouldMatch" "true" "$(jq -r '.results[0].wouldMatch' <<<"$RESP_BODY")"
check_contains "A4 returnJson carries mock return" "$(jq -r '.results[0].returnJson // ""' <<<"$RESP_BODY")" "PAID"
check_ge "A4 candidates" 1 "$(jq -r '.results[0].totalCandidates // 0' <<<"$RESP_BODY")"

call PUT "/api/method-rules/$METHOD_RULE_ID" \
  "$(jq -nc --argjson env "$ENV_ID" '{className:"com.demo.TradeService",methodName:"queryOrder",argMatchType:"CONTAINS",argMatchValue:"1001",returnJson:"{\"status\":\"PAID\"}",priority:50,enabled:false,environmentId:$env,permanent:true}')"
check_eq "method rule disabled" "false" "$(jq -r '.enabled' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A4_LOG_ID]}"
check_eq "A4b wouldMatch after disable" "false" "$(jq -r '.results[0].wouldMatch' <<<"$RESP_BODY")"
check_eq "A4b missReason" "NO_MATCH_NOW" "$(jq -r '.results[0].missReason' <<<"$RESP_BODY")"
check_contains "A4b explains 规则已停用" \
  "$(jq -r '[.results[0].hint // "", (.results[0].candidates[0].failedConditions[0].message // "")] | join(" / ")' <<<"$RESP_BODY")" "停用"
METHOD_COUNT_AFTER="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?type=METHOD&size=20" | jq -r '.totalElements')"
check_eq "A4 dry run wrote no new METHOD logs" "$METHOD_COUNT_BEFORE" "$METHOD_COUNT_AFTER"

echo "== A5 批量重放混合结果 + 校验上限 =="
call POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$A1_LOG_ID,987654321,$A4_LOG_ID]}"
check_eq "A5 HTTP 200" "$HTTP_STATUS" "200"
check_eq "A5 results length" "3" "$(jq -r '.results | length' <<<"$RESP_BODY")"
check_eq "A5 replayed" "2" "$(jq -r '.replayed' <<<"$RESP_BODY")"
check_eq "A5 refused" "1" "$(jq -r '.refused' <<<"$RESP_BODY")"
check_eq "A5 refusal reasonCode" "LOG_NOT_VISIBLE" \
  "$(jq -r '[.results[] | select(.replayable==false)][0].reasonCode' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/logs/replay" '{"logIds":[]}'
check_eq "empty batch rejected" "400" "$HTTP_STATUS"
check_contains "empty batch message" "$RESP_BODY" "请选择至少一条日志"
python3 -I -c 'import json; print(json.dumps({"logIds": list(range(1, 52))}))' > "$TMP_DIR/over-limit.json"
call POST "/api/projects/$PROJECT_ID/logs/replay" "$(cat "$TMP_DIR/over-limit.json")"
check_eq "51 ids rejected" "400" "$HTTP_STATUS"
check_contains "over-limit message" "$RESP_BODY" "单次最多重放 50 条日志"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
