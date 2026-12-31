#!/usr/bin/env bash
# Isolated end-to-end verification for 命中追踪：未命中候选提示 + 请求级追踪解释 (backlog R28).
#
# Starts a temporary H2 backend on a random loopback port, seeds rules, then drives:
# miss -> 404 with nearest candidates/hint/headers (never silent) -> trace by platform trace id
# and by caller X-Trace-Id -> hit trace explaining the matched rule -> empty-env NO_RULE miss ->
# MISSING_ENV trace -> unknown/overlong trace errors -> trace is read-only (no new logs).
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[trace-e2e] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in ${text:0:220})"; fi
}
check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpected '$needle' in ${text:0:220})"; fi
}
check_ge() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" =~ ^[0-9]+$ && "$actual" -ge "$expected" ]]; then ok "$desc"; else bad "$desc (expected >= $expected, got '$actual')"; fi
}

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[trace-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[trace-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-trace-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="TRC$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[trace-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[trace-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
RESP_HEADERS=""
call() { # call <METHOD> <path> <json-body-or-empty> [extra curl args...]
  local method="$1" path="$2" body="$3"
  shift 3
  local -a args=(-sS -X "$method" "$BASE$path" -D "$TMP_DIR/api.headers" -H 'Content-Type: application/json' "$@")
  if [[ -n "$body" ]]; then args+=(-d "$body"); fi
  local out
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; RESP_HEADERS=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  RESP_HEADERS="$(tr -d '\r' < "$TMP_DIR/api.headers" 2>/dev/null || true)"
}
mock_call() { # mock_call <METHOD> <path> [extra curl args...]
  local method="$1" path="$2"
  shift 2
  local out
  out="$(command curl -sS -D "$TMP_DIR/mock.headers" -X "$method" "$BASE/mock/$PROJECT_CODE$path" "$@" -w $'\n%{http_code}')" || true
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  RESP_HEADERS="$(tr -d '\r' < "$TMP_DIR/mock.headers" 2>/dev/null || true)"
}
header_of() { # header_of <headers-text> <name> → value (case-insensitive name match)
  printf '%s\n' "$1" | awk -v want="$(printf '%s' "$2" | tr 'A-Z' 'a-z')" '
    BEGIN { FS=": " }
    tolower($1) == want { sub(/^[^:]*: */, ""); gsub(/\r/, ""); print; exit }
  '
}
log_total() { command curl -sS "$BASE/api/projects/$PROJECT_ID/logs?size=1" | jq -r '.totalElements // .page.totalElements // 0'; }

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"命中追踪 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[trace-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[trace-e2e] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[trace-e2e] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"empty","name":"空环境","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[trace-e2e] FAIL: empty env" >&2; exit 1; }
log "fixture: project=$PROJECT_ID dev=$DEV_ID"

create_rule() { # create_rule <json> → prints id
  local payload="$1"
  call POST "/api/projects/$PROJECT_ID/http-rules" "$payload"
  if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
    echo "[trace-e2e] FAIL: create rule HTTP $HTTP_STATUS: $RESP_BODY" >&2
    exit 1
  fi
  jq -r '.id' <<<"$RESP_BODY"
}
RULE_A="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"按页查询订单",path:"/orders/list",method:"GET",matchQuery:{page:"1"},statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":true,\"from\":\"A\"}",priority:5,
  enabled:true,environmentId:$env,permanent:true}')")"
RULE_B="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"租户头规则",path:"/orders/list",method:"GET",matchHeaders:{"X-Tenant":"acme"},statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":true,\"from\":\"B\"}",priority:1,
  enabled:true,environmentId:$env,permanent:true}')")"
RULE_C="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"双条件严格规则",path:"/orders/list",method:"GET",matchQuery:{page:"2"},
  matchHeaders:{"X-Tenant":"acme"},statusCode:200,contentType:"application/json",
  responseBody:"{\"ok\":true,\"from\":\"C\"}",priority:3,enabled:true,environmentId:$env,permanent:true}')")"
log "rules: A=$RULE_A B=$RULE_B C=$RULE_C"

echo "== 未命中响应：不再静默，带候选、提示与诊断头 =="
mock_call GET "/orders/list" -H "X-Mock-Env: dev" -H "X-Trace-Id: cli-trace-miss-1"
check_eq "未命中仍返回 404" "$HTTP_STATUS" "404"
check_eq "标记 X-Mock-Result: MISS" "$(header_of "$RESP_HEADERS" "X-Mock-Result")" "MISS"
check_eq "回显未命中原因码" "$(header_of "$RESP_HEADERS" "X-Mock-Miss-Reason")" "QUERY_MISMATCH"
check_eq "回显候选数量" "$(header_of "$RESP_HEADERS" "X-Mock-Candidate-Count")" "3"
TRACE_MISS="$(header_of "$RESP_HEADERS" "X-Mock-Trace-Id")"
check_ge "回显平台追踪号（非空）" "${#TRACE_MISS}" 8
check_eq "响应体标记 matched=false" "$(jq -r '.matched' <<<"$RESP_BODY")" "false"
check_eq "响应体写明会回退真实服务" "$(jq -r '.fallbackToReal' <<<"$RESP_BODY")" "true"
check_eq "响应体 candidateTotal=3" "$(jq -r '.candidateTotal' <<<"$RESP_BODY")" "3"
check_eq "响应体带 3 条最近候选" "$(jq -r '.candidates | length' <<<"$RESP_BODY")" "3"
check_eq "候选按失败条件数升序：最接近的是 A" "$(jq -r '.candidates[0].ruleId' <<<"$RESP_BODY")" "$RULE_A"
check_eq "最接近候选失败 1 个条件" "$(jq -r '.candidates[0].failedCount' <<<"$RESP_BODY")" "1"
check_eq "失败条件类型为 QUERY" "$(jq -r '.candidates[0].failedConditions[0].type' <<<"$RESP_BODY")" "QUERY"
check_contains "候选带可读失败说明" "$(jq -r '.candidates[0].firstFailure' <<<"$RESP_BODY")" "查询参数"
check_eq "同失败数保持优先级次序（B 第二）" "$(jq -r '.candidates[1].ruleId' <<<"$RESP_BODY")" "$RULE_B"
check_eq "失败条件最多的排最后（C）" "$(jq -r '.candidates[2].ruleId' <<<"$RESP_BODY")" "$RULE_C"
check_eq "C 失败 2 个条件" "$(jq -r '.candidates[2].failedCount' <<<"$RESP_BODY")" "2"
check_contains "hint 说明未命中" "$(jq -r '.hint' <<<"$RESP_BODY")" "未命中任何规则"
check_contains "hint 点名最接近候选" "$(jq -r '.hint' <<<"$RESP_BODY")" "最接近的是 #$RULE_A"
check_contains "hint 说明回退口径" "$(jq -r '.hint' <<<"$RESP_BODY")" "回退真实服务"
check_eq "响应体 traceId 与头一致" "$(jq -r '.traceId' <<<"$RESP_BODY")" "$TRACE_MISS"

echo "== 请求级追踪解释：按平台追踪号 / 调用方 X-Trace-Id 还原未命中原委 =="
LOGS_BEFORE="$(log_total)"
call GET "/api/projects/$PROJECT_ID/trace/$TRACE_MISS" ""
check_eq "追踪接口返回 200" "$HTTP_STATUS" "200"
check_eq "outcome=MISS" "$(jq -r '.outcome' <<<"$RESP_BODY")" "MISS"
check_eq "matched=false" "$(jq -r '.matched' <<<"$RESP_BODY")" "false"
check_eq "关联调用日志 id 为正数" "$(jq -r '.logId > 0' <<<"$RESP_BODY")" "true"
check_eq "回显调用方 X-Trace-Id" "$(jq -r '.clientTraceId' <<<"$RESP_BODY")" "cli-trace-miss-1"
check_eq "missReason=QUERY_MISMATCH" "$(jq -r '.missReason' <<<"$RESP_BODY")" "QUERY_MISMATCH"
check_contains "missReasonLabel 用人话解释" "$(jq -r '.missReasonLabel' <<<"$RESP_BODY")" "Query 参数"
check_eq "HTTP 未命中标记 fallbackToReal" "$(jq -r '.fallbackToReal' <<<"$RESP_BODY")" "true"
check_eq "类型 HTTP" "$(jq -r '.type' <<<"$RESP_BODY")" "HTTP"
check_contains "路径回显" "$(jq -r '.path' <<<"$RESP_BODY")" "/orders/list"
check_eq "candidatesTotal=3" "$(jq -r '.candidatesTotal' <<<"$RESP_BODY")" "3"
check_eq "完整候选 3 条" "$(jq -r '.candidates | length' <<<"$RESP_BODY")" "3"
check_eq "nearest 3 条（排序与未命中响应一致）" "$(jq -r '.explanation.nearest | length' <<<"$RESP_BODY")" "3"
check_eq "nearest[0] 为 A" "$(jq -r '.explanation.nearest[0].ruleId' <<<"$RESP_BODY")" "$RULE_A"
check_eq "explanation.outcome=MISS" "$(jq -r '.explanation.outcome' <<<"$RESP_BODY")" "MISS"
check_contains "explanation.title 说明未命中" "$(jq -r '.explanation.title' <<<"$RESP_BODY")" "未命中任何规则"
check_contains "explanation.detail 点名最接近候选" "$(jq -r '.explanation.detail' <<<"$RESP_BODY")" "最接近的候选是 #$RULE_A"
check_eq "追踪查询只读：日志总数不变" "$(log_total)" "$LOGS_BEFORE"

mock_call GET "/orders/list" -H "X-Mock-Env: dev" -H "X-Trace-Id: cli-trace-miss-2"
TRACE_MISS2="$(header_of "$RESP_HEADERS" "X-Mock-Trace-Id")"
call GET "/api/projects/$PROJECT_ID/trace/cli-trace-miss-2" ""
check_eq "调用方 X-Trace-Id 也能追踪" "$HTTP_STATUS" "200"
check_eq "按调用方追踪号命中同一条日志" "$(jq -r '.traceId' <<<"$RESP_BODY")" "$TRACE_MISS2"
check_eq "requestedTraceId 回显请求值" "$(jq -r '.requestedTraceId' <<<"$RESP_BODY")" "cli-trace-miss-2"
check_eq "两次未命中是两条不同日志" "$(jq -r '.traceId' <<<"$RESP_BODY")" "$TRACE_MISS2"
[[ "$TRACE_MISS2" != "$TRACE_MISS" ]] && ok "两次请求追踪号不同" || bad "两次请求追踪号不同"

echo "== 命中请求的追踪解释 =="
mock_call GET "/orders/list?page=1" -H "X-Mock-Env: dev"
check_eq "命中规则返回 200" "$HTTP_STATUS" "200"
check_eq "命中规则 A" "$(header_of "$RESP_HEADERS" "X-Mock-Rule-Id")" "$RULE_A"
TRACE_HIT="$(header_of "$RESP_HEADERS" "X-Mock-Trace-Id")"
call GET "/api/projects/$PROJECT_ID/trace/$TRACE_HIT" ""
check_eq "追踪接口返回 200" "$HTTP_STATUS" "200"
check_eq "outcome=HIT" "$(jq -r '.outcome' <<<"$RESP_BODY")" "HIT"
check_eq "matched=true" "$(jq -r '.matched' <<<"$RESP_BODY")" "true"
check_eq "命中规则 id" "$(jq -r '.ruleId' <<<"$RESP_BODY")" "$RULE_A"
check_eq "命中规则名称" "$(jq -r '.ruleName' <<<"$RESP_BODY")" "按页查询订单"
check_eq "命中不回退真实服务" "$(jq -r '.fallbackToReal' <<<"$RESP_BODY")" "false"
check_eq "候选里 A 标记 matched" "$(jq -r "[.candidates[] | select(.ruleId==$RULE_A)][0].matched" <<<"$RESP_BODY")" "true"
check_eq "A 没有失败条件" "$(jq -r "[.candidates[] | select(.ruleId==$RULE_A)][0].failedConditions | length" <<<"$RESP_BODY")" "0"
check_contains "explanation.title 点明命中规则" "$(jq -r '.explanation.title' <<<"$RESP_BODY")" "命中规则 #$RULE_A"
check_contains "explanation.detail 含规则名" "$(jq -r '.explanation.detail' <<<"$RESP_BODY")" "按页查询订单"
check_eq "命中时 nearest 为空" "$(jq -r '.explanation.nearest | length' <<<"$RESP_BODY")" "0"

echo "== 空环境未命中 / 缺环境头 / 未知与超长追踪号 =="
mock_call GET "/orders/list" -H "X-Mock-Env: empty"
check_eq "空环境未命中 404" "$HTTP_STATUS" "404"
check_eq "原因码 NO_RULE" "$(header_of "$RESP_HEADERS" "X-Mock-Miss-Reason")" "NO_RULE"
check_eq "候选数为 0" "$(header_of "$RESP_HEADERS" "X-Mock-Candidate-Count")" "0"
check_eq "candidates 为空数组" "$(jq -r '.candidates | length' <<<"$RESP_BODY")" "0"
check_eq "candidateTotal=0" "$(jq -r '.candidateTotal' <<<"$RESP_BODY")" "0"
check_contains "空环境 hint 说明没有生效规则" "$(jq -r '.hint' <<<"$RESP_BODY")" "没有生效规则"
TRACE_EMPTY="$(header_of "$RESP_HEADERS" "X-Mock-Trace-Id")"
call GET "/api/projects/$PROJECT_ID/trace/$TRACE_EMPTY" ""
check_eq "空环境追踪可解释" "$(jq -r '.outcome' <<<"$RESP_BODY")" "MISS"
check_eq "空环境追踪 nearest 为空" "$(jq -r '.explanation.nearest | length' <<<"$RESP_BODY")" "0"
check_contains "解释说明当前环境没有可用规则" "$(jq -r '.explanation.detail' <<<"$RESP_BODY")" "没有可用的生效规则"

mock_call GET "/orders/list"
check_eq "缺少 X-Mock-Env 返回 400" "$HTTP_STATUS" "400"
check_eq "原因码 MISSING_ENV" "$(jq -r '.missReason' <<<"$RESP_BODY")" "MISSING_ENV"
TRACE_NOHDR="$(header_of "$RESP_HEADERS" "X-Mock-Trace-Id")"
call GET "/api/projects/$PROJECT_ID/trace/$TRACE_NOHDR" ""
check_eq "缺环境头也能追踪" "$HTTP_STATUS" "200"
check_eq "原因码 MISSING_ENV" "$(jq -r '.missReason' <<<"$RESP_BODY")" "MISSING_ENV"
check_contains "缺环境头有中文解释" "$(jq -r '.missReasonLabel' <<<"$RESP_BODY")" "X-Mock-Env"

call GET "/api/projects/$PROJECT_ID/trace/no-such-trace-xyz" ""
check_eq "未知追踪号 404" "$HTTP_STATUS" "404"
check_contains "未知追踪号提示可自解释" "$(jq -r '.message' <<<"$RESP_BODY")" "未找到追踪号"
LONG="$(printf 'x%.0s' $(seq 1 129))"
call GET "/api/projects/$PROJECT_ID/trace/$LONG" ""
check_eq "超长追踪号 400" "$HTTP_STATUS" "400"
check_contains "超长追踪号提示上限" "$(jq -r '.message' <<<"$RESP_BODY")" "追踪号最长 128 个字符"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
