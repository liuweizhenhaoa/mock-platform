#!/usr/bin/env bash
# Isolated end-to-end verification for 录制流量批量转规则 (backlog #1 / R24).
#
# Starts a temporary H2 backend on a random loopback port, seeds recordings through the agent
# ingest endpoint, then drives preview -> commit -> real /mock hit -> conflict strategies ->
# production refusals over HTTP. The preview endpoint must never write; commits must never
# persist plaintext sensitive values (phone / ID card / Luhn card / e-mail / Bearer). It never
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

log() { printf '[rec2rules-e2e] %s\n' "$*"; }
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

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[rec2rules-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[rec2rules-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-rec2rules-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="R2R$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[rec2rules-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[rec2rules-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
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
MOCK_HEADERS=""
mock_call() { # mock_call <METHOD> <path> [extra curl args...]
  local method="$1" path="$2"
  shift 2
  local out
  out="$(command curl -sS -D "$TMP_DIR/mock.headers" -X "$method" "$BASE/mock/$PROJECT_CODE$path" "$@" -w $'\n%{http_code}')" || true
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  MOCK_HEADERS="$(tr -d '\r' < "$TMP_DIR/mock.headers" 2>/dev/null || true)"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"录制批量转规则 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[rec2rules-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[rec2rules-e2e] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rec2rules-e2e] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"prodrun","name":"prodrun","production":true}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rec2rules-e2e] FAIL: prod env" >&2; exit 1; }
PROD_ID="$(jq -r '.id' <<<"$RESP_BODY")"
log "fixture: project=$PROJECT_ID dev=$DEV_ID prod=$PROD_ID"

rule_count() { command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq 'length'; }
rule_field() { # rule_field <id> <jq>
  command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -r --argjson id "$1" ".[] | select(.id==\$id) | $2"
}

NOW="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
OLD="$(date -u -v-2H +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d '2 hours ago' +%Y-%m-%dT%H:%M:%SZ)"

upload="$(jq -nc --arg pc "$PROJECT_CODE" --arg now "$NOW" --arg old "$OLD" '{
  projectCode:$pc, environment:"dev", agentId:"r2r-agent",
  records:[
    {method:"GET", path:"/users/13800138000/orders", status:200, contentType:"application/json",
     responseBody:("{\"mobile\":\"13800138000\",\"contact\":\"a.b@example.com\",\"pan\":\"4111111111111111\",\"idcard\":\"110101199003072316\",\"total\":2}"),
     responseHeaders:{"X-Trace":["ref 13800138000"],"X-Page":["2"]}, recordedAt:$now},
    {method:"GET", path:"/users/13800138000/orders", status:200, contentType:"application/json",
     responseBody:"{\"total\":1}", recordedAt:$old},
    {method:"POST", path:"/orders/create", status:201, contentType:"application/json",
     responseBody:"{\"no\":\"A1\"}", responseHeaders:{"Set-Cookie":["sid=1"]}, recordedAt:$now},
    {method:"GET", path:"/files/img", status:200, contentType:"image/png",
     responseBody:"PNGPNG", recordedAt:$now},
    {method:"GET", path:"/report", status:200, contentType:"text/plain",
     responseBody:"call 13800138000 or mail boss@corp.cn done", recordedAt:$now}
  ]
}')"
call POST "/api/agent/recordings" "$upload"
check_eq "agent recording ingest accepted" "$HTTP_STATUS" "202"
check_eq "five recordings stored" "$(jq -r '.stored // 0' <<<"$RESP_BODY")" "5"

call GET "/api/projects/$PROJECT_ID/recordings?environment=dev" ""
[[ "$HTTP_STATUS" == "200" ]] || { echo "[rec2rules-e2e] FAIL: list recordings" >&2; exit 1; }
REC_USERS_NEW="$(jq -r '.items[] | select(.path=="/users/13800138000/orders") | .id' <<<"$RESP_BODY" | head -1)"
REC_USERS_OLD="$(jq -r '.items[] | select(.path=="/users/13800138000/orders") | .id' <<<"$RESP_BODY" | tail -1)"
REC_ORDER="$(jq -r ".items[] | select(.path==\"/orders/create\") | .id" <<<"$RESP_BODY")"
REC_BIN="$(jq -r ".items[] | select(.path==\"/files/img\") | .id" <<<"$RESP_BODY")"
REC_REPORT="$(jq -r ".items[] | select(.path==\"/report\") | .id" <<<"$RESP_BODY")"
log "recordings: usersNew=$REC_USERS_NEW usersOld=$REC_USERS_OLD order=$REC_ORDER bin=$REC_BIN report=$REC_REPORT"

PREVIEW_PATH="/api/projects/$PROJECT_ID/recordings/to-rules/preview"
COMMIT_PATH="/api/projects/$PROJECT_ID/recordings/to-rules"

echo "== 请求校验与生产拒绝 =="
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env}')"
check_eq "无来源被拒" "$HTTP_STATUS" "400"
check_contains "缺来源提示可自解释" "$RESP_BODY" "请提供"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "[$REC_ORDER]" \
  '{environmentId:$env, recordingIds:$ids, selector:{path:"/orders"}}')"
check_eq "两种来源并存被拒" "$HTTP_STATUS" "400"
check_contains "并存提示二选一" "$RESP_BODY" "二选一"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "[$REC_ORDER]" '{environmentId:$env,recordingIds:$ids,conflictStrategy:"merge"}')"
check_eq "非法冲突策略被拒" "$HTTP_STATUS" "400"
check_contains "冲突策略列出合法值" "$RESP_BODY" "skip / overwrite / duplicate"
call POST "$PREVIEW_PATH" "$(jq -nc '{recordingIds:[1]}')"
check_eq "缺 environmentId 被拒" "$HTTP_STATUS" "400"
big_ids="$(jq -nc '[range(1;202)]')"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "$big_ids" '{environmentId:$env,recordingIds:$ids}')"
check_eq "超过 200 条被拒" "$HTTP_STATUS" "400"
check_contains "批量上限提示" "$RESP_BODY" "200"

echo "== 预览：脱敏、去重、拒二进制且零写入 =="
COUNT_BEFORE="$(rule_count)"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" \
  --argjson ids "[$REC_USERS_OLD,$REC_USERS_NEW,$REC_ORDER,$REC_BIN,$REC_REPORT]" \
  '{environmentId:$env,recordingIds:$ids}')"
check_eq "预览返回 200" "$HTTP_STATUS" "200"
check_eq "dryRun 标记" "$(jq -r '.dryRun' <<<"$RESP_BODY")" "true"
check_eq "默认策略 skip" "$(jq -r '.conflictStrategy' <<<"$RESP_BODY")" "skip"
check_eq "候选 3 条（去重后）" "$(jq -r '.stats.creates' <<<"$RESP_BODY")" "3"
check_eq "批内重复被跳过并指向最新" "$(jq -r '[.skipped[] | select(.reasonCode=="BATCH_DUPLICATE")][0].keptRecordingId' <<<"$RESP_BODY")" "$REC_USERS_NEW"
check_contains "二进制响应被拒" "$RESP_BODY" "RESPONSE_BINARY"
check_contains "路径敏感段泛化" "$RESP_BODY" "/users/*/orders"
check_not_contains "预览不含手机号明文" "$RESP_BODY" "13800138000"
check_not_contains "预览不含邮箱明文" "$RESP_BODY" "a.b@example.com"
check_not_contains "预览不含卡号明文" "$RESP_BODY" "4111111111111111"
check_not_contains "预览不含身份证明文" "$RESP_BODY" "110101199003072316"
check_ge "脱敏汇总含手机号" "$(jq -r '.stats.maskedKinds.phone // 0' <<<"$RESP_BODY")" 1
check_contains "脱敏汇总含邮箱" "$(jq -r '.stats.maskedKinds | keys | join(",")' <<<"$RESP_BODY")" "email"
check_contains "截断/停用警示" "$RESP_BODY" "默认停用且不设过期"
check_eq "预览零写入" "$(rule_count)" "$COUNT_BEFORE"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env,recordingIds:[999999999]}')"
check_eq "不存在的录制只报 NOT_AVAILABLE" "$(jq -r '.skipped[0].reasonCode' <<<"$RESP_BODY")" "NOT_AVAILABLE"

echo "== 提交：草稿生成、值级脱敏落库、命中返回占位符 =="
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$DEV_ID" \
  --argjson ids "[$REC_USERS_NEW,$REC_ORDER,$REC_REPORT]" '{environmentId:$env,recordingIds:$ids}')"
check_eq "提交返回 200" "$HTTP_STATUS" "200"
check_eq "提交生成 3 条" "$(jq -r '.results | length' <<<"$RESP_BODY")" "3"
check_eq "生成的规则默认停用" "$(jq -r '[.results[].enabled] | all(. == false)' <<<"$RESP_BODY")" "true"
check_eq "规则库新增 3 条" "$(rule_count)" "$((COUNT_BEFORE + 3))"
# results 按扫描顺序（最新在前）返回，按路径取规则 id 而非位置
RULE_USERS="$(jq -r '.results[] | select(.path=="/users/*/orders") | .ruleId' <<<"$RESP_BODY")"
RULE_ORDER="$(jq -r '.results[] | select(.path=="/orders/create") | .ruleId' <<<"$RESP_BODY")"
RULE_REPORT="$(jq -r '.results[] | select(.path=="/report") | .ruleId' <<<"$RESP_BODY")"
check_eq "生成名沿用录制口径" "$(rule_field "$RULE_USERS" '.name')" "录制 GET /users/*/orders"
check_not_contains "落库响应不含手机号明文" "$(rule_field "$RULE_USERS" '.responseBody')" "13800138000"
check_contains "落库响应含占位符" "$(rule_field "$RULE_USERS" '.responseBody')" "<REDACTED:card>"
check_not_contains "敏感响应头被丢弃" "$(rule_field "$RULE_ORDER" '.responseHeaders // ""')" "Set-Cookie"
check_not_contains "含敏感值的自定义头被丢弃" "$(rule_field "$RULE_USERS" '.responseHeaders // ""')" "X-Trace"
check_contains "保留无害响应头" "$(rule_field "$RULE_USERS" '.responseHeaders // ""')" "X-Page"
check_eq "非 JSON 体也按模式脱敏" "$(rule_field "$RULE_REPORT" '.responseBody')" "call <REDACTED:phone> or mail <REDACTED:email> done"

mock_call GET "/users/777/orders" -H "X-Mock-Env: dev"
check_eq "停用草稿不服务流量" "$HTTP_STATUS" "404"
# 启用：PUT 全量请求（从存储的规则映射回来，只翻 enabled）
users_json="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$RULE_USERS" \
  '.[] | select(.id==$id) | {name,path,method,matchHeaders,matchQuery,bodyMatchType,bodyMatchValue,statusCode,contentType,responseBody,responseHeaders,delayMs,priority,enabled:true,environmentId,expiresAt,permanent:true,sourceIps,targetHost,matchBody,responseSequence,matchConditions,faultInjection}')"
call PUT "/api/http-rules/$RULE_USERS" "$users_json"
check_eq "启用草稿成功" "$HTTP_STATUS" "200"
mock_call GET "/users/13800138000/orders" -H "X-Mock-Env: dev"
check_eq "通配段命中原敏感路径" "$HTTP_STATUS" "200"
check_contains "命中体是脱敏模板" "$RESP_BODY" "<REDACTED:phone>"
check_not_contains "命中体不含明文" "$RESP_BODY" "13800138000"
check_contains "命中回显规则 id" "$MOCK_HEADERS" "X-Mock-Rule-Id: $RULE_USERS"

echo "== 冲突策略：skip 稳定、overwrite 只并响应、duplicate 旁路复制 =="
count_now="$(rule_count)"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "[$REC_USERS_NEW]" '{environmentId:$env,recordingIds:$ids}')"
check_eq "重跑默认 skip 不新增" "$HTTP_STATUS" "200"
check_eq "重跑结果为空" "$(jq -r '.results | length' <<<"$RESP_BODY")" "0"
check_contains "重跑提示全部被跳过" "$RESP_BODY" "全部被跳过"
check_eq "规则数不变" "$(rule_count)" "$count_now"
name_before="$(rule_field "$RULE_ORDER" '.name')"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "[$REC_ORDER]" \
  '{environmentId:$env,recordingIds:$ids,conflictStrategy:"overwrite"}')"
check_eq "覆盖策略返回 updated" "$(jq -r '.results[0].action' <<<"$RESP_BODY")" "updated"
check_eq "覆盖不改名称" "$(rule_field "$RULE_ORDER" '.name')" "$name_before"
check_eq "覆盖只并响应体" "$(rule_field "$RULE_ORDER" '.responseBody')" '{"no":"A1"}'
check_eq "覆盖仍保持停用" "$(rule_field "$RULE_ORDER" '.enabled')" "false"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson ids "[$REC_REPORT]" \
  '{environmentId:$env,recordingIds:$ids,conflictStrategy:"duplicate"}')"
check_eq "duplicate 旁路新建" "$(jq -r '.results[0].action' <<<"$RESP_BODY")" "created"
check_contains "duplicate 候选标注副本" "$RESP_BODY" "create-duplicate"
check_eq "规则数 +1" "$(rule_count)" "$((count_now + 1))"

echo "== selector 批量选 =="
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env,selector:{path:"/orders",limit:5}}')"
check_eq "selector 按路径命中" "$(jq -r '.stats.creates' <<<"$RESP_BODY")" "0"
check_contains "selector 命中已有规则报 EXISTING_RULE" "$RESP_BODY" "EXISTING_RULE"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env,selector:{method:"POST"}}')"
check_eq "selector 按方法过滤" "$(jq -r '.stats.requested' <<<"$RESP_BODY")" "1"

echo "== 生产环境只读拒绝 =="
prod_upload="$(jq -nc --arg pc "$PROJECT_CODE" --arg now "$NOW" '{
  projectCode:$pc, environment:"prodrun", agentId:"r2r-agent",
  records:[{method:"GET", path:"/pay/query", status:200, contentType:"application/json",
            responseBody:"{\"phone\":\"13800138000\"}", recordedAt:$now}]}')"
call POST "/api/agent/recordings" "$prod_upload"
check_eq "生产环境录制仍可按 agent 口径入库" "$HTTP_STATUS" "202"
PROD_REC="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/recordings?environment=prodrun" | jq -r '.items[0].id')"
count_before_prod="$(rule_count)"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$PROD_ID" --argjson ids "[$PROD_REC]" '{environmentId:$env,recordingIds:$ids}')"
check_eq "生产环境预览被拒" "$HTTP_STATUS" "400"
check_contains "生产预览说明原因" "$RESP_BODY" "生产环境禁止"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$PROD_ID" --argjson ids "[$PROD_REC]" '{environmentId:$env,recordingIds:$ids}')"
check_eq "生产环境提交被拒" "$HTTP_STATUS" "400"
check_eq "生产拒绝零写入" "$(rule_count)" "$count_before_prod"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
