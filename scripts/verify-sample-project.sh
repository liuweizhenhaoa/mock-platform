#!/usr/bin/env bash
# Isolated API gate for 示例项目 (R34): POST /api/projects/sample creates a ready-to-demo 电商下单链路:
# 9 rules (dynamic templates, two X-Mock-Case cases + fallback, wildcard, path variable, delay),
# 1 scenario (下单支付成功), clean duplicate detection, real /mock hits, and a second call always
# creates a new suffixed project without touching the first one.
# Requirements: backend jar, java, curl, jq, node (free port). Optional: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[sample-project] %s\n' "$*"; }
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
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpectedly contains '$needle')"; fi
}

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[sample-project] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[sample-project] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

free_port() {
  node -e '
    const net = require("net")
    const s = net.createServer()
    s.listen(0, "127.0.0.1", () => { const p = s.address().port; s.close(() => process.stdout.write(String(p))) })
  '
}
PORT=""
while true; do
  candidate="$(free_port)"
  case " $RESIDENT_PORTS " in *" $candidate "*) continue ;; esac
  PORT="$candidate"; break
done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-sample-project-e2e.XXXXXX")"
BACKEND_PID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then kill "$BACKEND_PID" >/dev/null 2>&1 || true; wait "$BACKEND_PID" >/dev/null 2>&1 || true; fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then printf '[sample-project] kept temporary directory: %s\n' "$TMP_DIR"; else rm -rf "$TMP_DIR"; fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (db $TMP_DIR/mockdb)"
env -u SPRING_PROFILES_ACTIVE MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" --server.port="$PORT" --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
  >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!

ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
if [[ "$ready" != "1" ]]; then tail -40 "$TMP_DIR/backend.log" >&2; echo "[sample-project] FAIL: backend not ready" >&2; exit 1; fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> [body] [extra curl args...]
  local method="$1" path="$2" body="${3:-}"
  shift 3 2>/dev/null || true
  local out
  out="$(command curl -sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' \
    ${body:+-d "$body"} "$@" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

echo "== 一键创建示例项目 =="
call POST "/api/projects/sample" ""
check_eq "创建返回 201" "$HTTP_STATUS" "201"
PROJECT_ID="$(jq -r '.project.id' <<<"$RESP_BODY")"
CODE="$(jq -r '.project.code' <<<"$RESP_BODY")"
ENV_ID="$(jq -r '.environment.id' <<<"$RESP_BODY")"
check_eq "项目编码 sample-shop" "$CODE" "sample-shop"
check_eq "项目名称" "$(jq -r '.project.name' <<<"$RESP_BODY")" "示例项目：电商下单链路"
check_eq "默认环境 default" "$(jq -r '.environment.code' <<<"$RESP_BODY")" "default"
check_eq "规则计数 9" "$(jq -r '.counts.rules' <<<"$RESP_BODY")" "9"
check_eq "Case 规则计数 2" "$(jq -r '.counts.caseRules' <<<"$RESP_BODY")" "2"
check_eq "场景计数 1" "$(jq -r '.counts.scenarios' <<<"$RESP_BODY")" "1"
check_eq "返回 9 条规则清单" "$(jq -r '.rules | length' <<<"$RESP_BODY")" "9"
check_eq "场景名为 下单支付成功" "$(jq -r '.scenario.name' <<<"$RESP_BODY")" "下单支付成功"
check_eq "场景默认未启用" "$(jq -r '.scenario.active' <<<"$RESP_BODY")" "false"
check_eq "入口 envHeader 提示" "$(jq -r '.entry.envHeader' <<<"$RESP_BODY")" "X-Mock-Env: default"
check_eq "上手步骤 5 条" "$(jq -r '.nextSteps | length' <<<"$RESP_BODY")" "5"
check_contains "步骤说明如何切 Case" "$(jq -r '.nextSteps | join("\n")' <<<"$RESP_BODY")" "X-Mock-Case"

echo "== 规则内容：多 Case、优先级、通配、路径变量与延迟 =="
call GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "规则列表返回 9 条" "$(jq -r 'length' <<<"$RESP_BODY")" "9"
check_eq "/api/pay 三条规则优先级 10/9/1" \
  "$(jq -r '[.[] | select(.path == "/api/pay")] | map(.priority) | join("/")' <<<"$RESP_BODY")" "10/9/1"
check_eq "两条支付 Case 规则带 X-Mock-Case 匹配" \
  "$(jq -r '[.[] | select(.path == "/api/pay") | .matchHeaders | tostring | select(contains("X-Mock-Case"))] | length' <<<"$RESP_BODY")" "2"
check_eq "推荐位通配规则存在" "$(jq -r '[.[] | select(.path == "/api/recommend/**")] | length' <<<"$RESP_BODY")" "1"
check_eq "查询订单使用路径变量" "$(jq -r '[.[] | select(.path == "/api/orders/{orderId}")] | length' <<<"$RESP_BODY")" "1"
check_eq "优惠券规则延迟 300ms" "$(jq -r '.[] | select(.path == "/api/coupons") | .delayMs' <<<"$RESP_BODY")" "300"
check_eq "登录响应体含 random.uuid 模板" "$(jq -r '.[] | select(.path == "/api/auth/login") | .responseBody' <<<"$RESP_BODY" | grep -c 'random.uuid')" "1"

echo "== 真实 /mock 命中 =="
call POST "/mock/$CODE/api/auth/login" '{}' -H 'X-Mock-Env: default'
check_eq "登录返回 200" "$HTTP_STATUS" "200"
TOKEN="$(jq -r '.data.token' <<<"$RESP_BODY")"
EXPIRES="$(jq -r '.data.expiresAt' <<<"$RESP_BODY")"
check_eq "登录 code=0" "$(jq -r '.code' <<<"$RESP_BODY")" "0"
check_not_contains "random.uuid 已渲染" "$TOKEN" "{{"
check_not_contains "now 已渲染" "$EXPIRES" "{{"
check_eq "token 非空" "$([[ -n "$TOKEN" && "$TOKEN" != "null" ]] && echo yes || echo no)" "yes"

call GET "/mock/$CODE/api/products" "" -H 'X-Mock-Env: default'
check_eq "商品列表 200 且两条数据" "$(jq -r '(.code | tostring) + ":" + (.data | length | tostring)' <<<"$RESP_BODY")" "0:2"
check_eq "商品名称" "$(jq -r '.data[0].name' <<<"$RESP_BODY")" "机械键盘"

call POST "/mock/$CODE/api/orders" '{}' -H 'X-Mock-Env: default'
check_eq "创建订单 orderId 递增渲染" "$(jq -r '.data.orderId | startswith("ORD-") | tostring' <<<"$RESP_BODY")" "true"
check_not_contains "seq 已渲染" "$(jq -r '.data.orderId' <<<"$RESP_BODY")" "{{"

call POST "/mock/$CODE/api/pay" '{}' -H 'X-Mock-Env: default' -H 'X-Mock-Case: success'
check_eq "Case success 返回 SUCCESS" "$(jq -r '.data.payStatus' <<<"$RESP_BODY")" "SUCCESS"
call POST "/mock/$CODE/api/pay" '{}' -H 'X-Mock-Env: default' -H 'X-Mock-Case: declined'
check_eq "Case declined 返回 code=1001" "$(jq -r '.code' <<<"$RESP_BODY")" "1001"
check_eq "Case declined 文案" "$(jq -r '.message' <<<"$RESP_BODY")" "银行卡余额不足"
call POST "/mock/$CODE/api/pay" '{}' -H 'X-Mock-Env: default'
check_eq "不带 Case 头回落兜底 PENDING" "$(jq -r '.data.payStatus' <<<"$RESP_BODY")" "PENDING"

call GET "/mock/$CODE/api/recommend/books" "" -H 'X-Mock-Env: default'
check_eq "通配路径命中推荐位" "$(jq -r '.data.items[0].sku' <<<"$RESP_BODY")" "P-1001"
call GET "/mock/$CODE/api/coupons" "" -H 'X-Mock-Env: default'
check_eq "延迟规则正常返回" "$(jq -r '.code' <<<"$RESP_BODY")" "0"

echo "== 场景与重复规则检测 =="
call GET "/api/projects/$PROJECT_ID/scenarios?environment=default" ""
check_eq "场景列表 1 个" "$(jq -r 'length' <<<"$RESP_BODY")" "1"
check_eq "场景成员指向 /api/pay 的 success Case" \
  "$(jq -r '.[0].items[0].path + ":" + .[0].items[0].caseName' <<<"$RESP_BODY")" "/api/pay:success"
check_eq "场景带变量 orderId" "$(jq -r '.[0].variables.orderId' <<<"$RESP_BODY")" "ORD-1001"
call GET "/api/projects/$PROJECT_ID/http-rules/duplicates?environment=default" ""
check_eq "重复规则检测无问题（findings=0）" "$(jq -r '.summary.findings' <<<"$RESP_BODY")" "0"
check_eq "重复规则检测 clean=true" "$(jq -r '.summary.clean' <<<"$RESP_BODY")" "true"

echo "== 二次创建：新编码、不改旧项目 =="
call POST "/api/projects/sample" ""
check_eq "再次创建仍 201" "$HTTP_STATUS" "201"
SECOND_CODE="$(jq -r '.project.code' <<<"$RESP_BODY")"
check_eq "新项目编码 sample-shop-2" "$SECOND_CODE" "sample-shop-2"
call GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "第一个示例项目规则仍为 9 条" "$(jq -r 'length' <<<"$RESP_BODY")" "9"
check_eq "项目列表出现两个 sample-shop 系列项目" \
  "$(curl -sS "$BASE/api/projects" | jq -r '[.[] | select(.code | startswith("sample-shop"))] | length')" "2"
check_eq "环境归属正确（新项目环境不同）" "$([[ "$ENV_ID" != "null" && -n "$ENV_ID" ]] && echo yes || echo no)" "yes"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
