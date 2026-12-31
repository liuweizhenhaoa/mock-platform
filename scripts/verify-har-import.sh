#!/usr/bin/env bash
# Isolated end-to-end verification for HAR 流量文件导入转规则草稿 (backlog R27).
#
# Starts a temporary H2 backend on a random loopback port, then drives HAR preview -> commit ->
# real /mock hit -> skip/overwrite/duplicate strategies -> complex-rule protection -> production
# refusal over HTTP. The preview endpoint must never write; commits must never persist plaintext
# sensitive values (phone / card / e-mail); new rules start disabled. It never contacts or
# restarts the resident 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[har-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[har-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[har-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-har-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="HAR$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[har-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[har-e2e] FAIL: backend did not become ready" >&2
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

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"HAR 导入 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[har-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[har-e2e] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[har-e2e] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"prodrun","name":"prodrun","production":true}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[har-e2e] FAIL: prod env" >&2; exit 1; }
PROD_ID="$(jq -r '.id' <<<"$RESP_BODY")"
log "fixture: project=$PROJECT_ID dev=$DEV_ID prod=$PROD_ID"

rule_count() { command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq 'length'; }
rule_field() { # rule_field <id> <jq>
  command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -r --argjson id "$1" ".[] | select(.id==\$id) | $2"
}
enable_rule() { # enable_rule <id> — PUT full rule with enabled:true
  local body
  body="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$1" \
    '.[] | select(.id==$id) | {name,path,method,matchHeaders,matchQuery,bodyMatchType,bodyMatchValue,statusCode,contentType,responseBody,responseHeaders,delayMs,priority,enabled:true,environmentId,expiresAt,permanent:true,sourceIps,targetHost,matchBody,responseSequence,matchConditions,faultInjection}')"
  call PUT "/api/http-rules/$1" "$body"
}

# ------------------------------------------------------------------ HAR fixtures
# 11 条混合条目：批内重复（保留最后一条）、缺 url、非 http 协议、无响应、base64 二进制、
# 二进制 mime、无 content、合法 POST、站点根路径、脱敏泛化后与候选重复。
cat >"$TMP_DIR/mixed.har" <<'JSON'
{"log":{"version":"1.2","entries":[
 {"request":{"method":"GET","url":"https://api.example.com/users/13800138000/orders?page=1"},
  "response":{"status":200,"content":{"mimeType":"application/json; charset=utf-8","text":"{\"total\":1,\"mobile\":\"13800138000\",\"contact\":\"a.b@example.com\"}"},
  "headers":[{"name":"X-Trace","value":"ref 13800138000"},{"name":"X-Page","value":"2"},{"name":"Set-Cookie","value":"sid=1"}]}},
 {"request":{"method":"GET","url":"https://api.example.com/users/13800138000/orders?page=2"},
  "response":{"status":200,"content":{"mimeType":"application/json; charset=utf-8","text":"{\"total\":2,\"mobile\":\"13900139000\",\"contact\":\"a.b@example.com\"}"},
  "headers":[{"name":"X-Trace","value":"ref 13900139000"},{"name":"X-Page","value":"2"}]}},
 {"request":{"method":"GET"},"response":{"status":200,"content":{"text":"{}"}}},
 {"request":{"method":"GET","url":"wss://api.example.com/socket"},"response":{"status":101,"content":{"mimeType":"application/json","text":"{}"}}},
 {"request":{"method":"GET","url":"https://api.example.com/down"},"response":{"status":0,"content":{"text":""}}},
 {"request":{"method":"GET","url":"https://api.example.com/img"},"response":{"status":200,"content":{"mimeType":"image/png","text":"QUJD","encoding":"base64"}}},
 {"request":{"method":"GET","url":"https://api.example.com/pic"},"response":{"status":200,"content":{"mimeType":"image/png","text":"PNG"}}},
 {"request":{"method":"GET","url":"https://api.example.com/nocontent"},"response":{"status":200}},
 {"request":{"method":"POST","url":"https://api.example.com/orders/create"},
  "response":{"status":201,"content":{"mimeType":"application/json","text":"{\"no\":\"A1\",\"card\":\"4111111111111111\"}"}}},
 {"request":{"method":"GET","url":"https://api.example.com/"},"response":{"status":200,"content":{"mimeType":"text/plain","text":"<html></html>"}}},
 {"request":{"method":"GET","url":"https://api.example.com/users/13700137000/orders"},
  "response":{"status":200,"content":{"mimeType":"application/json","text":"{\"total\":3}"}}}
]}}
JSON

# 首条：GET /users/*/orders（脱敏）+ POST /orders/create（脱敏卡号）
cat >"$TMP_DIR/first.har" <<'JSON'
{"log":{"version":"1.2","entries":[
 {"request":{"method":"GET","url":"https://api.example.com/users/13800138000/orders"},
  "response":{"status":200,"content":{"mimeType":"application/json","text":"{\"total\":2,\"mobile\":\"13900139000\"}"},
  "headers":[{"name":"X-Page","value":"2"},{"name":"Set-Cookie","value":"sid=1"}]}},
 {"request":{"method":"POST","url":"https://api.example.com/orders/create"},
  "response":{"status":201,"content":{"mimeType":"application/json","text":"{\"no\":\"A1\",\"card\":\"4111111111111111\"}"}}}
]}}
JSON

cat >"$TMP_DIR/seq.har" <<'JSON'
{"log":{"version":"1.2","entries":[
 {"request":{"method":"GET","url":"https://api.example.com/seq/cycle"},
  "response":{"status":200,"content":{"mimeType":"application/json","text":"{\"i\":9}"}}}
]}}
JSON

har_body() { # har_body <envId> <harFile> [strategy]
  jq -nc --argjson env "$1" --argjson har "$(cat "$2")" --arg st "${3:-}" \
    '{environmentId:$env,har:$har} + (if $st == "" then {} else {conflictStrategy:$st} end)'
}

PREVIEW_PATH="/api/projects/$PROJECT_ID/recordings/har/preview"
IMPORT_PATH="/api/projects/$PROJECT_ID/recordings/har/import"

echo "== 请求与格式校验 =="
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env}')"
check_eq "缺 har 被拒" "$HTTP_STATUS" "400"
check_contains "缺 har 文案" "$RESP_BODY" "HAR 文件格式不合法"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env,har:{log:{}}}')"
check_eq "缺 entries 被拒" "$HTTP_STATUS" "400"
check_contains "缺 entries 文案" "$RESP_BODY" "log.entries"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env,har:{log:{entries:[]}}}')"
check_eq "空 entries 被拒" "$HTTP_STATUS" "400"
check_contains "空 entries 文案" "$RESP_BODY" "log.entries 为空"
big_har="$(jq -nc '[range(1;202) | {request:{method:"GET",url:("https://api.example.com/x/" + tostring)},response:{status:200,content:{mimeType:"application/json",text:"{}"}}}]')"
call POST "$PREVIEW_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson e "$big_har" '{environmentId:$env,har:{log:{entries:$e}}}')"
check_eq "超过 200 条被拒" "$HTTP_STATUS" "400"
check_contains "批量上限提示" "$RESP_BODY" "最多导入 200 条"
call POST "$PREVIEW_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/first.har" merge)"
check_eq "非法冲突策略被拒" "$HTTP_STATUS" "400"
check_contains "冲突策略列出合法值" "$RESP_BODY" "skip / overwrite / duplicate"
call POST "$PREVIEW_PATH" "$(jq -nc '{har:{log:{entries:[{request:{url:"https://a.com/x"},response:{status:200,content:{text:"{}"}}}]}}}')"
check_eq "缺 environmentId 被拒" "$HTTP_STATUS" "400"

echo "== 预览：逐条跳过、值级脱敏、路径泛化、批内去重、零写入 =="
COUNT_BEFORE="$(rule_count)"
call POST "$PREVIEW_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/mixed.har")"
check_eq "预览返回 200" "$HTTP_STATUS" "200"
check_eq "dryRun 标记" "$(jq -r '.dryRun' <<<"$RESP_BODY")" "true"
check_eq "来源标记 har" "$(jq -r '.source' <<<"$RESP_BODY")" "har"
check_eq "默认策略 skip" "$(jq -r '.conflictStrategy' <<<"$RESP_BODY")" "skip"
check_eq "扫描 11 条" "$(jq -r '.stats.requested' <<<"$RESP_BODY")" "11"
check_eq "候选 2 条" "$(jq -r '.stats.creates' <<<"$RESP_BODY")" "2"
check_eq "跳过 9 条" "$(jq -r '.stats.skipped' <<<"$RESP_BODY")" "9"
check_eq "候选一：脱敏泛化路径" "$(jq -r '.candidates[0].path' <<<"$RESP_BODY")" "/users/*/orders"
check_eq "候选一：HAR 命名口径" "$(jq -r '.candidates[0].name' <<<"$RESP_BODY")" "HAR GET /users/*/orders"
check_eq "批内重复保留最后一条（entryIndex=2）" "$(jq -r '.candidates[0].entryIndex' <<<"$RESP_BODY")" "2"
check_eq "候选一内容类型已去 charset" "$(jq -r '.candidates[0].contentType' <<<"$RESP_BODY")" "application/json"
check_eq "候选二：POST 201" "$(jq -r '.candidates[1].method + " " + (.candidates[1].statusCode|tostring)' <<<"$RESP_BODY")" "POST 201"
for code in INVALID_ENTRY UNSUPPORTED_URL NO_RESPONSE RESPONSE_BINARY RESPONSE_SKIPPED INVALID_PATH BATCH_DUPLICATE; do
  check_contains "跳过原因码 $code" "$RESP_BODY" "\"$code\""
done
check_eq "批内重复指向保留条目" "$(jq -r '[.skipped[] | select(.reasonCode=="BATCH_DUPLICATE" and .keptEntryIndex!=null)][0].keptEntryIndex' <<<"$RESP_BODY")" "2"
check_contains "脱敏汇总含手机号" "$(jq -r '.stats.maskedKinds | keys | join(",")' <<<"$RESP_BODY")" "phone"
check_contains "脱敏汇总含邮箱" "$(jq -r '.stats.maskedKinds | keys | join(",")' <<<"$RESP_BODY")" "email"
check_contains "脱敏汇总含卡号" "$(jq -r '.stats.maskedKinds | keys | join(",")' <<<"$RESP_BODY")" "card"
check_not_contains "预览不含手机号明文" "$RESP_BODY" "13800138000"
check_not_contains "预览不含第二条手机号明文" "$RESP_BODY" "13900139000"
check_not_contains "预览不含邮箱明文" "$RESP_BODY" "a.b@example.com"
check_not_contains "预览不含卡号明文" "$RESP_BODY" "4111111111111111"
check_contains "路径泛化有警示" "$RESP_BODY" "路径中的敏感段已泛化为 * 通配段"
check_contains "默认停用提示" "$RESP_BODY" "默认停用且不设过期"
check_eq "预览零写入" "$(rule_count)" "$COUNT_BEFORE"

echo "== 提交：生成停用草稿、脱敏落库、启用后真实命中 =="
call POST "$IMPORT_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/first.har" skip)"
check_eq "提交返回 200" "$HTTP_STATUS" "200"
check_eq "dryRun=false" "$(jq -r '.dryRun' <<<"$RESP_BODY")" "false"
check_eq "生成 2 条" "$(jq -r '.results | length' <<<"$RESP_BODY")" "2"
check_eq "新规则默认停用" "$(jq -r '[.results[].enabled] | all(. == false)' <<<"$RESP_BODY")" "true"
check_eq "规则库 +2" "$(rule_count)" "$((COUNT_BEFORE + 2))"
RULE_USERS="$(jq -r '.results[] | select(.path=="/users/*/orders") | .ruleId' <<<"$RESP_BODY")"
RULE_ORDER="$(jq -r '.results[] | select(.path=="/orders/create") | .ruleId' <<<"$RESP_BODY")"
check_eq "HAR 命名落库" "$(rule_field "$RULE_USERS" '.name')" "HAR GET /users/*/orders"
check_eq "目标服务写入 targetHost" "$(rule_field "$RULE_USERS" '.targetHost')" "api.example.com"
check_contains "落库响应含手机号占位符" "$(rule_field "$RULE_USERS" '.responseBody')" "<REDACTED:phone>"
check_not_contains "落库响应不含手机号明文" "$(rule_field "$RULE_USERS" '.responseBody')" "13800138000"
check_not_contains "敏感响应头 Set-Cookie 被丢弃" "$(rule_field "$RULE_USERS" '.responseHeaders // ""')" "Set-Cookie"
check_contains "保留无害响应头 X-Page" "$(rule_field "$RULE_USERS" '.responseHeaders // ""')" "X-Page"
check_contains "POST 规则卡号已脱敏" "$(rule_field "$RULE_ORDER" '.responseBody')" "<REDACTED:card>"
check_not_contains "POST 规则不含卡号明文" "$(rule_field "$RULE_ORDER" '.responseBody')" "4111111111111111"
check_not_contains "提交响应不含卡号明文" "$RESP_BODY" "4111111111111111"
check_not_contains "提交响应不含手机号明文" "$RESP_BODY" "13900139000"

mock_call GET "/users/123/orders" -H "X-Mock-Env: dev"
check_eq "停用草稿不服务流量" "$HTTP_STATUS" "404"
enable_rule "$RULE_USERS"
check_eq "启用草稿成功" "$HTTP_STATUS" "200"
mock_call GET "/users/13800138000/orders" -H "X-Mock-Env: dev"
check_eq "通配路径接住原敏感路径" "$HTTP_STATUS" "200"
check_contains "命中回显规则 id" "$MOCK_HEADERS" "X-Mock-Rule-Id: $RULE_USERS"
check_contains "命中体是脱敏模板" "$RESP_BODY" "<REDACTED:phone>"
check_not_contains "命中体不含手机号明文" "$RESP_BODY" "13900139000"
enable_rule "$RULE_ORDER"
check_eq "启用 POST 规则成功" "$HTTP_STATUS" "200"

echo "== 冲突策略：skip 稳定、overwrite 只并响应、复杂规则拒覆盖、duplicate 旁路副本 =="
call POST "$IMPORT_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/first.har" skip)"
check_eq "重跑默认 skip 返回 200" "$HTTP_STATUS" "200"
check_eq "重跑结果为空" "$(jq -r '.results | length' <<<"$RESP_BODY")" "0"
check_eq "全部报 EXISTING_RULE" "$(jq -r '[.skipped[].reasonCode] | all(. == "EXISTING_RULE")' <<<"$RESP_BODY")" "true"
check_eq "跳过明细带已有规则 id" "$(jq -r '.skipped[0].existingRuleId' <<<"$RESP_BODY")" "$RULE_USERS"
check_contains "重跑提示没有可写入" "$RESP_BODY" "没有可写入"

# 既有复杂规则（响应序列）位于同一 host 的 /seq/cycle：overwrite 必须拒覆盖
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc --argjson env "$DEV_ID" '{
  name:"既有序列规则",path:"/seq/cycle",method:"GET",statusCode:200,contentType:"application/json",
  responseBody:"{\"i\":0}",responseSequence:{mode:"loop",steps:[{statusCode:200,responseBody:"{\"i\":1}"}]},
  priority:5,enabled:true,environmentId:$env,permanent:true,targetHost:"api.example.com"}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[har-e2e] FAIL: create complex rule $HTTP_STATUS $RESP_BODY" >&2; exit 1; }
SEQ_RULE="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "$IMPORT_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/seq.har" overwrite)"
check_eq "复杂规则覆盖被跳过" "$HTTP_STATUS" "200"
check_eq "跳过原因 EXISTING_COMPLEX" "$(jq -r '.skipped[0].reasonCode' <<<"$RESP_BODY")" "EXISTING_COMPLEX"
check_eq "跳过明细带复杂规则名" "$(jq -r '.skipped[0].existingRuleName' <<<"$RESP_BODY")" "既有序列规则"
check_eq "复杂规则保持原样" "$(rule_field "$SEQ_RULE" '.responseBody')" '{"i":0}'

cat >"$TMP_DIR/order.har" <<'JSON'
{"log":{"version":"1.2","entries":[
 {"request":{"method":"POST","url":"https://api.example.com/orders/create"},
  "response":{"status":202,"content":{"mimeType":"text/plain","text":"new body"}}}
]}}
JSON
ORDER_NAME_BEFORE="$(rule_field "$RULE_ORDER" '.name')"
call POST "$IMPORT_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/order.har" overwrite)"
check_eq "覆盖策略返回 updated" "$HTTP_STATUS" "200"
check_eq "动作 updated" "$(jq -r '.results[0].action' <<<"$RESP_BODY")" "updated"
check_eq "覆盖命中已有规则 id" "$(jq -r '.results[0].ruleId' <<<"$RESP_BODY")" "$RULE_ORDER"
check_eq "覆盖不替换名称" "$(rule_field "$RULE_ORDER" '.name')" "$ORDER_NAME_BEFORE"
check_eq "覆盖只并响应体" "$(rule_field "$RULE_ORDER" '.responseBody')" "new body"
check_eq "覆盖状态码更新" "$(rule_field "$RULE_ORDER" '.statusCode')" "202"
check_eq "覆盖保留启用状态" "$(rule_field "$RULE_ORDER" '.enabled')" "true"

COUNT_DUP_BEFORE="$(rule_count)"
call POST "$IMPORT_PATH" "$(har_body "$DEV_ID" "$TMP_DIR/order.har" duplicate)"
check_eq "duplicate 返回 200" "$HTTP_STATUS" "200"
check_eq "候选标注 create-duplicate" "$(jq -r '.candidates[0].action' <<<"$RESP_BODY")" "create-duplicate"
check_eq "duplicate 旁路新建" "$(jq -r '.results[0].action' <<<"$RESP_BODY")" "created"
check_eq "duplicate 副本停用" "$(jq -r '.results[0].enabled' <<<"$RESP_BODY")" "false"
check_eq "规则数 +1" "$(rule_count)" "$((COUNT_DUP_BEFORE + 1))"
check_eq "已有规则未被改动" "$(rule_field "$RULE_ORDER" '.responseBody')" "new body"

echo "== 生产环境只读拒绝 =="
count_before_prod="$(rule_count)"
call POST "$PREVIEW_PATH" "$(har_body "$PROD_ID" "$TMP_DIR/order.har")"
check_eq "生产环境预检被拒" "$HTTP_STATUS" "400"
check_contains "生产预检说明原因" "$RESP_BODY" "生产环境禁止"
call POST "$IMPORT_PATH" "$(har_body "$PROD_ID" "$TMP_DIR/order.har")"
check_eq "生产环境提交被拒" "$HTTP_STATUS" "400"
check_eq "生产拒绝零写入" "$(rule_count)" "$count_before_prod"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
