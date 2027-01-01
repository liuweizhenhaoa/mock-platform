#!/usr/bin/env bash
# Isolated end-to-end verification for 录制转方法级规则 (R40).
#
# Starts a temporary H2 backend on a random loopback port, seeds recordings through the agent
# ingest endpoint, then drives preview -> commit -> method-rule list checks -> idempotent
# replay -> fingerprint conflict 409 -> production refusals over HTTP. The preview endpoint
# must never write; commits must always create source=RECORDING disabled drafts. It never
# contacts or restarts the resident 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[rec2method-e2e] %s\n' "$*"; }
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

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[rec2method-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[rec2method-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-rec2method-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="R2M$(date +%H%M%S)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[rec2method-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  MOCK_RECORDING_MAX_BODY_BYTES=65536 \
  MOCK_RECORDING_MAX_ENTRIES=200 \
  MOCK_RECORDING_RETENTION_SECONDS=86400 \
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
  echo "[rec2method-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> <json-body-or-empty>
  local method="$1" path="$2" body="$3"
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  if [[ -n "$body" ]]; then args+=(-d "$body"); fi
  local out
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

method_rule_count() { # count method rules of the project
  command curl -sS "$BASE/api/projects/$PROJECT_ID/method-rules" | jq 'length'
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"录制转方法规则 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[rec2method-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[rec2method-e2e] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rec2method-e2e] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"prodrun","name":"prodrun","production":true}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rec2method-e2e] FAIL: prod env" >&2; exit 1; }
PROD_ID="$(jq -r '.id' <<<"$RESP_BODY")"
log "fixture: project=$PROJECT_ID dev=$DEV_ID prod=$PROD_ID"

NOW="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
upload="$(jq -nc --arg pc "$PROJECT_CODE" --arg now "$NOW" '{
  projectCode:$pc, environment:"dev", agentId:"r2m-agent",
  records:[
    {method:"GET", path:"/orders/A1", status:200, contentType:"application/json",
     responseBody:"{\"orderNo\":\"A1\",\"amount\":99}", recordedAt:$now},
    {method:"GET", path:"/skipped", status:200, contentType:"application/json",
     responseSkipped:true, recordedAt:$now},
    {method:"GET", path:"/plain", status:200, contentType:"text/plain",
     responseBody:"not json at all", recordedAt:$now}
  ]
}')"
call POST "/api/agent/recordings" "$upload"
check_eq "agent recording ingest accepted" "$HTTP_STATUS" "202"

REC_A1="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/recordings?environment=dev" | jq -r '.items[] | select(.path=="/orders/A1") | .id' | head -1)"
REC_SKIPPED="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/recordings?environment=dev" | jq -r '.items[] | select(.path=="/skipped") | .id' | head -1)"
REC_PLAIN="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/recordings?environment=dev" | jq -r '.items[] | select(.path=="/plain") | .id' | head -1)"
[[ -n "$REC_A1" && -n "$REC_SKIPPED" && -n "$REC_PLAIN" ]] || { echo "[rec2method-e2e] FAIL: recording ids missing" >&2; exit 1; }

PREVIEW_BASE="/api/projects/$PROJECT_ID/recordings"
echo "== 预检：正常草稿（零写入） =="
call POST "$PREVIEW_BASE/$REC_A1/method-rule/preview" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.OrderService", methodName:"queryOrder",
  argMatchType:"EQUALS", argMatchValue:"A1", paramTypes:"java.lang.String", priority:7}')"
check_eq "预检返回 200" "$HTTP_STATUS" "200"
check_eq "dryRun=true" "$(jq -r '.dryRun' <<<"$RESP_BODY")" "true"
check_eq "草稿类名" "$(jq -r '.draft.className' <<<"$RESP_BODY")" "com.demo.OrderService"
check_eq "草稿默认停用" "$(jq -r '.draft.enabled' <<<"$RESP_BODY")" "false"
check_eq "草稿来源 RECORDING" "$(jq -r '.draft.source' <<<"$RESP_BODY")" "RECORDING"
check_eq "响应体长度" "$(jq -r '.draft.returnJsonChars' <<<"$RESP_BODY")" "28"
check_eq "无冲突" "$(jq -r '.conflict.conflict' <<<"$RESP_BODY")" "false"
check_eq "预检零写入" "$(method_rule_count)" "0"

echo "== 预检守卫 =="
call POST "$PREVIEW_BASE/$REC_SKIPPED/method-rule/preview" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m", argMatchType:"NONE"}')"
check_eq "无响应体预检被拒" "$HTTP_STATUS" "400"
check_contains "说明没有可用响应体" "$RESP_BODY" "没有可用响应体"
call POST "$PREVIEW_BASE/$REC_PLAIN/method-rule/preview" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m", argMatchType:"NONE"}')"
check_eq "非 JSON 响应体预检被拒" "$HTTP_STATUS" "400"
check_contains "说明响应体不是合法 JSON" "$RESP_BODY" "不是合法 JSON"
call POST "$PREVIEW_BASE/999999999/method-rule/preview" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m", argMatchType:"NONE"}')"
check_eq "不存在的录制返回 404" "$HTTP_STATUS" "404"

echo "== 提交：生成停用草稿 =="
count_before="$(method_rule_count)"
call POST "$PREVIEW_BASE/$REC_A1/method-rule" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.OrderService", methodName:"queryOrder",
  argMatchType:"EQUALS", argMatchValue:"A1", paramTypes:"java.lang.String", priority:7,
  idempotencyKey:"e2e-key-1"}')"
check_eq "提交返回 200" "$HTTP_STATUS" "200"
check_eq "幂等键回显" "$(jq -r '.idempotencyKey' <<<"$RESP_BODY")" "e2e-key-1"
check_eq "idempotentReplay=false" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "false"
check_eq "生成方法规则草稿" "$(jq -r '.enabled' <<<"$RESP_BODY")" "false"
check_eq "validationStatus UNVERIFIED" "$(jq -r '.validationStatus' <<<"$RESP_BODY")" "UNVERIFIED"
check_eq "source RECORDING" "$(jq -r '.source' <<<"$RESP_BODY")" "RECORDING"
check_eq "方法规则计数 +1" "$(method_rule_count)" "$((count_before + 1))"

echo "== 幂等：同键回放 / 换指纹 409 / 非法键 400 =="
call POST "$PREVIEW_BASE/$REC_A1/method-rule" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.OrderService", methodName:"queryOrder",
  argMatchType:"EQUALS", argMatchValue:"A1", paramTypes:"java.lang.String", priority:7,
  idempotencyKey:"e2e-key-1"}')"
check_eq "同键同指纹回放 200" "$HTTP_STATUS" "200"
check_eq "idempotentReplay=true" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "true"
check_eq "回放不重复生成" "$(method_rule_count)" "$((count_before + 1))"
call POST "$PREVIEW_BASE/$REC_A1/method-rule" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.OrderService", methodName:"otherMethod",
  argMatchType:"EQUALS", argMatchValue:"A1", idempotencyKey:"e2e-key-1"}')"
check_eq "同键不同指纹 409" "$HTTP_STATUS" "409"
call POST "$PREVIEW_BASE/$REC_A1/method-rule" "$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m2", argMatchType:"NONE",
  idempotencyKey:"bad key!"}')"
check_eq "非法幂等键 400" "$HTTP_STATUS" "400"
check_eq "非法键零写入" "$(method_rule_count)" "$((count_before + 1))"

echo "== 生产环境拒绝 =="
prod_upload="$(jq -nc --arg pc "$PROJECT_CODE" --arg now "$NOW" '{
  projectCode:$pc, environment:"prodrun", agentId:"r2m-agent",
  records:[{method:"GET", path:"/pay/query", status:200, contentType:"application/json",
            responseBody:"{\"ok\":true}", recordedAt:$now}]}')"
call POST "/api/agent/recordings" "$prod_upload"
check_eq "生产环境录制仍可入库" "$HTTP_STATUS" "202"
PROD_REC="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/recordings?environment=prodrun" | jq -r '.items[0].id')"
count_before_prod="$(method_rule_count)"
call POST "$PREVIEW_BASE/$PROD_REC/method-rule/preview" "$(jq -nc --argjson env "$PROD_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m", argMatchType:"NONE"}')"
check_eq "生产环境预检被拒" "$HTTP_STATUS" "400"
check_contains "生产预检说明原因" "$RESP_BODY" "生产环境禁止"
call POST "$PREVIEW_BASE/$PROD_REC/method-rule" "$(jq -nc --argjson env "$PROD_ID" '{
  environmentId:$env, className:"com.demo.Svc", methodName:"m", argMatchType:"NONE"}')"
check_eq "生产环境提交被拒" "$HTTP_STATUS" "400"
check_eq "生产拒绝零写入" "$(method_rule_count)" "$count_before_prod"

echo "== 规则内容核对 =="
METHOD_RULES="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/method-rules")"
check_eq "规则类名" "$(jq -r --argjson pid "$PROJECT_ID" '[.[] | select(.projectId==$pid)] | length' <<<"$METHOD_RULES")" "1"
check_eq "规则的 returnJson 来自录制" "$(jq -r --argjson pid "$PROJECT_ID" '[.[] | select(.projectId==$pid)][0].returnJson' <<<"$METHOD_RULES")" '{"orderNo":"A1","amount":99}'
check_eq "规则的 paramTypes" "$(jq -r --argjson pid "$PROJECT_ID" '[.[] | select(.projectId==$pid)][0].paramTypes' <<<"$METHOD_RULES")" "java.lang.String"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
