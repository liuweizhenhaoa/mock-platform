#!/usr/bin/env bash
# Isolated API gate for 重复规则检测 (R33): GET /api/projects/{id}/http-rules/duplicates?environment=dev.
# Seeds one project + dev/ops environments with identical, shadowed, same-response, clean, case-only and
# JSON-body-order rules; asserts summary counts, group membership, ordering (winner before target),
# disabled rules ignored, environment isolation, 400/404 boundaries and read-only behaviour.
# Requirements: backend jar, java, curl, jq, node (free port), Optional: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[duplicate-rules] %s\n' "$*"; }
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

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[duplicate-rules] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[duplicate-rules] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-duplicate-rules-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="DUP$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then kill "$BACKEND_PID" >/dev/null 2>&1 || true; wait "$BACKEND_PID" >/dev/null 2>&1 || true; fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then printf '[duplicate-rules] kept temporary directory: %s\n' "$TMP_DIR"; else rm -rf "$TMP_DIR"; fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (db $TMP_DIR/mockdb), project $PROJECT_CODE"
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
if [[ "$ready" != "1" ]]; then tail -40 "$TMP_DIR/backend.log" >&2; echo "[duplicate-rules] FAIL: backend not ready" >&2; exit 1; fi

HTTP_STATUS=""
RESP_BODY=""
call() {
  local method="$1" path="$2" body="$3" out
  out="$(command curl -sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' ${body:+-d "$body"} -w $'\n%{http_code}')" \
    || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"重复规则检测 E2E"}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[duplicate-rules] FAIL: project HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
PROJECT_ID="$(jq -r '.id' <<<"$RESP_BODY")"
[[ "$PROJECT_ID" != "null" && -n "$PROJECT_ID" ]] || { echo "[duplicate-rules] FAIL: project id missing" >&2; exit 1; }

make_env() {
  call POST "/api/projects/$PROJECT_ID/environments" "$(jq -nc --arg code "$1" '{code:$code,name:$code,production:false}')"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[duplicate-rules] FAIL: env $1 HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
  jq -r '.id' <<<"$RESP_BODY"
}
DEV_ID="$(make_env dev)"
OPS_ID="$(make_env ops)"

# make_rule <name> <envId> <path> <priority> <responseBody> [extraJsonWithoutLeadingComma]
RULE_EXTRA=""
make_rule() {
  local name="$1" env="$2" path="$3" prio="$4" resp="$5" extra="${6:-}"
  local payload
  payload="$(jq -nc --arg name "$name" --argjson env "$env" --arg path "$path" --argjson prio "$prio" \
    --arg resp "$resp" --arg extra "$extra" \
    '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
      responseBody:$resp,priority:$prio,environmentId:$env,permanent:true}
      + (if ($extra | length) > 0 then ($extra | fromjson) else {} end)')"
  call POST "/api/projects/$PROJECT_ID/http-rules" "$payload"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[duplicate-rules] FAIL: rule $name HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
  jq -r '.id' <<<"$RESP_BODY"
}

# /dup：条件完全相同（含一条停用规则不参与）
R1="$(make_rule "重复一号" "$DEV_ID" "/dup" 10 '{"v":1}')"
R2="$(make_rule "重复二号" "$DEV_ID" "/dup" 5 '{"v":2}')"
make_rule "停用重复" "$DEV_ID" "/dup" 1 '{"v":3}' '{"enabled":false}' >/dev/null
# /shadow：更宽且优先级更高
R4="$(make_rule "宽规则" "$DEV_ID" "/shadow" 10 '{"shadow":false}')"
R5="$(make_rule "窄规则" "$DEV_ID" "/shadow" 6 '{"shadow":true}' '{"matchHeaders":{"x-flag":"1"}}')"
# /same：条件不同、响应相同
R6="$(make_rule "同响应一" "$DEV_ID" "/same" 10 '{"same":true}' '{"matchHeaders":{"x-a":"1"}}')"
R7="$(make_rule "同响应二" "$DEV_ID" "/same" 5 '{"same":true}' '{"matchHeaders":{"x-b":"2"}}')"
# /clean：条件不同、响应不同
make_rule "干净一" "$DEV_ID" "/clean" 10 '{"c":1}' '{"matchHeaders":{"x-one":"1"}}' >/dev/null
make_rule "干净二" "$DEV_ID" "/clean" 5 '{"c":2}' '{"matchHeaders":{"x-two":"2"}}' >/dev/null
# /case：请求头名大小写 + 响应体 JSON 字段顺序不同仍算完全相同
R10="$(make_rule "大小写一" "$DEV_ID" "/case" 10 '{"a":1,"b":2}' '{"matchHeaders":{"X-Key":"1"}}')"
R11="$(make_rule "大小写二" "$DEV_ID" "/case" 5 '{"b":2,"a":1}' '{"matchHeaders":{"x-key":"1"}}')"
# /body：JSON 请求体字段顺序不同仍算完全相同
R12="$(make_rule "体一" "$DEV_ID" "/body" 10 '{"ok":true}' '{"bodyMatchType":"JSON","bodyMatchValue":"{\"a\":1,\"b\":2}"}')"
R13="$(make_rule "体二" "$DEV_ID" "/body" 5 '{"ok":false}' '{"bodyMatchType":"JSON","bodyMatchValue":"{\"b\":2,\"a\":1}"}')"
# 另一环境单条规则，独立统计
make_rule "其他环境" "$OPS_ID" "/dup" 10 '{"v":1}' >/dev/null

get_dups() { # get_dups <env or empty>
  local url="$BASE/api/projects/$PROJECT_ID/http-rules/duplicates"
  [[ -n "${1:-}" ]] && url="$url?environment=$1"
  RESP_BODY="$(command curl -sS "$url" -w $'\n%{http_code}')"
  HTTP_STATUS="${RESP_BODY##*$'\n'}"
  RESP_BODY="${RESP_BODY%$'\n'*}"
}
group_of() { # group_of <path> → prints group json or empty
  jq -c --arg p "$1" '.groups[] | select(.path == $p)' <<<"$RESP_BODY"
}

echo "== dev 汇总 =="
get_dups dev
check_eq "dev 返回 200" "$HTTP_STATUS" "200"
check_eq "回显环境" "$(jq -r '.environment' <<<"$RESP_BODY")" "dev"
check_eq "规则总数 13（含停用 1）" "$(jq -r '.summary.rules' <<<"$RESP_BODY")" "13"
check_eq "生效规则 12" "$(jq -r '.summary.active' <<<"$RESP_BODY")" "12"
check_eq "停用 / 过期 1 条未参与" "$(jq -r '.summary.inactive' <<<"$RESP_BODY")" "1"
check_eq "问题分组 5 组" "$(jq -r '.summary.groups' <<<"$RESP_BODY")" "5"
check_eq "完全重复 3（/dup /case /body）" "$(jq -r '.summary.identical' <<<"$RESP_BODY")" "3"
check_eq "被遮蔽 1（/shadow）" "$(jq -r '.summary.shadowed' <<<"$RESP_BODY")" "1"
check_eq "响应相同 1（/same）" "$(jq -r '.summary.sameResponse' <<<"$RESP_BODY")" "1"
check_eq "问题总数 5" "$(jq -r '.summary.findings' <<<"$RESP_BODY")" "5"
check_eq "clean=false" "$(jq -r '.summary.clean' <<<"$RESP_BODY")" "false"
check_eq "无问题的 /clean 不进入分组" "$(jq -r '[.groups[] | select(.path == "/clean")] | length' <<<"$RESP_BODY")" "0"

echo "== /dup 完全重复：先命中者 R1，永不命中者 R2 =="
DUP_GROUP="$(group_of /dup)"
check_eq "分组 ruleCount=2（停用规则不计）" "$(jq -r '.ruleCount' <<<"$DUP_GROUP")" "2"
check_eq "分组仅 1 条发现" "$(jq -r '.findings | length' <<<"$DUP_GROUP")" "1"
check_eq "类型 IDENTICAL" "$(jq -r '.findings[0].type' <<<"$DUP_GROUP")" "IDENTICAL"
check_eq "级别 warn" "$(jq -r '.findings[0].level' <<<"$DUP_GROUP")" "warn"
check_eq "winner 是高优先级 R1" "$(jq -r '.findings[0].winner.ruleId' <<<"$DUP_GROUP")" "$R1"
check_eq "winner 优先级 10" "$(jq -r '.findings[0].winner.priority' <<<"$DUP_GROUP")" "10"
check_eq "target 是低优先级 R2" "$(jq -r '.findings[0].target.ruleId' <<<"$DUP_GROUP")" "$R2"
check_eq "无条件规则条件摘要" "$(jq -r '.findings[0].winner.conditionSummary' <<<"$DUP_GROUP")" "无条件（同接口最宽）"
check_contains "原因点名两条规则" "$(jq -r '.findings[0].reason' <<<"$DUP_GROUP")" "#$R1"
check_contains "原因说明永不命中" "$(jq -r '.findings[0].reason' <<<"$DUP_GROUP")" "永远不会被选中"
check_contains "建议点名被遮蔽规则" "$(jq -r '.findings[0].suggestion' <<<"$DUP_GROUP")" "#$R2"
check_eq "空目标主机不输出缺省字符串" "$(jq -r '.targetHost // "absent"' <<<"$DUP_GROUP")" "absent"

echo "== /shadow 被遮蔽 =="
SHADOW_GROUP="$(group_of /shadow)"
check_eq "类型 SHADOWED" "$(jq -r '.findings[0].type' <<<"$SHADOW_GROUP")" "SHADOWED"
check_eq "winner 是宽规则 R4" "$(jq -r '.findings[0].winner.ruleId' <<<"$SHADOW_GROUP")" "$R4"
check_eq "target 是窄规则 R5" "$(jq -r '.findings[0].target.ruleId' <<<"$SHADOW_GROUP")" "$R5"
check_contains "窄规则条件摘要含请求头" "$(jq -r '.findings[0].target.conditionSummary' <<<"$SHADOW_GROUP")" "x-flag"
check_contains "窄规则响应摘要" "$(jq -r '.findings[0].target.responseBrief' <<<"$SHADOW_GROUP")" "shadow"
check_contains "建议提示优先级" "$(jq -r '.findings[0].suggestion' <<<"$SHADOW_GROUP")" "优先级"

echo "== /same 响应相同 =="
SAME_GROUP="$(group_of /same)"
check_eq "类型 SAME_RESPONSE" "$(jq -r '.findings[0].type' <<<"$SAME_GROUP")" "SAME_RESPONSE"
check_eq "级别 info" "$(jq -r '.findings[0].level' <<<"$SAME_GROUP")" "info"
check_eq "winner 是 R6" "$(jq -r '.findings[0].winner.ruleId' <<<"$SAME_GROUP")" "$R6"
check_eq "target 是 R7" "$(jq -r '.findings[0].target.ruleId' <<<"$SAME_GROUP")" "$R7"
check_contains "原因说明响应配置完全相同" "$(jq -r '.findings[0].reason' <<<"$SAME_GROUP")" "响应配置完全相同"

echo "== 大小写与 JSON 字段顺序不敏感 =="
CASE_GROUP="$(group_of /case)"
check_eq "/case 判为 IDENTICAL" "$(jq -r '.findings[0].type' <<<"$CASE_GROUP")" "IDENTICAL"
check_eq "/case winner 是 R10" "$(jq -r '.findings[0].winner.ruleId' <<<"$CASE_GROUP")" "$R10"
check_eq "/case target 是 R11" "$(jq -r '.findings[0].target.ruleId' <<<"$CASE_GROUP")" "$R11"
BODY_GROUP="$(group_of /body)"
check_eq "/body 判为 IDENTICAL" "$(jq -r '.findings[0].type' <<<"$BODY_GROUP")" "IDENTICAL"
check_eq "/body winner 是 R12" "$(jq -r '.findings[0].winner.ruleId' <<<"$BODY_GROUP")" "$R12"
check_eq "/body target 是 R13" "$(jq -r '.findings[0].target.ruleId' <<<"$BODY_GROUP")" "$R13"

echo "== 环境隔离、参数边界与只读 =="
get_dups ops
check_eq "ops 环境返回 200" "$HTTP_STATUS" "200"
check_eq "ops 只统计自己的 1 条规则" "$(jq -r '.summary.rules' <<<"$RESP_BODY")" "1"
check_eq "ops 无问题分组" "$(jq -r '.summary.groups' <<<"$RESP_BODY")" "0"
check_eq "ops clean=true" "$(jq -r '.summary.clean' <<<"$RESP_BODY")" "true"
check_eq "ops groups 为空数组" "$(jq -r '.groups | length' <<<"$RESP_BODY")" "0"

get_dups ""
check_eq "缺 environment 返回 400" "$HTTP_STATUS" "400"
get_dups nope
check_eq "未知环境返回 404" "$HTTP_STATUS" "404"

call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""
check_eq "检测后规则仍是 13 条（只读）" "$(jq -r 'length' <<<"$RESP_BODY")" "13"
check_eq "被遮蔽规则仍保持启用与原优先级" \
  "$(jq -r --argjson id "$R5" '.[] | select(.id == $id) | "\(.enabled):\(.priority)"' <<<"$RESP_BODY")" "true:6"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
