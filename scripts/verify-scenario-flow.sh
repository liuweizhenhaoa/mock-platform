#!/usr/bin/env bash
# Isolated end-to-end verification for 场景步骤编排（顺序约束 / 条件 / 循环，R26).
#
# Starts a temporary H2 backend on a random loopback port, then drives the whole
# 「多接口 Case → 打包场景 → 整套切换 + 变量联动」flow over HTTP: scenario CRUD validation (fallback
# rule is not a Case, one Case per endpoint, unique name, variable name/value rules), per-environment
# activation, runtime Case injection for header-less /mock traffic, explicit X-Mock-Case precedence,
# {{var.x}} rendering into the response body, scenario echo headers (id + var names), the
# `scenario.variables` block in the SDK config payload, graceful fallback when a member rule is
# disabled, per-environment isolation and the production activation guard. R23 adds response-field
# extraction: per-member extract config, dynamic variable override of static values, failure
# semantics (fail:not-found / fail:not-json keep the old value), the X-Mock-Scenario-Extract echo
# header and the extractions/extractedNames evidence in invocation-log diagnostics.
# It never contacts or restarts the resident 8081 / 5173 services.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1, JAR=/path/to.jar.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[scenario-flow] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[scenario-flow] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[scenario-flow] FAIL: missing $JAR; build it first" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-scenario-flow.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="SCF$(date +%H%M%S | tail -5)$$"
SCENARIO_NAME="支付联调"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[scenario-flow] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[scenario-flow] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
MOCK_HDRS=""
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
mock_hit() { # mock_hit <env-code> <path> [case-header] -> sets RESP_BODY + HTTP_STATUS + MOCK_HDRS
  # bash 3.2 在 set -u 下拒绝展开空数组，这里干脆不用数组：可选头走两个分支。
  local env="$1" path="$2" caseHdr="${3:-}" out url
  url="$BASE/mock/$PROJECT_CODE$path"
  if [[ -n "$caseHdr" ]]; then
    out="$(command curl -sS -D "$TMP_DIR/hdrs.txt" "$url" -H "X-Mock-Env: $env" -H "X-Mock-Case: $caseHdr" -w $'\n%{http_code}')" \
      || { HTTP_STATUS="000"; MOCK_HDRS=""; RESP_BODY=""; return; }
  else
    out="$(command curl -sS -D "$TMP_DIR/hdrs.txt" "$url" -H "X-Mock-Env: $env" -w $'\n%{http_code}')" \
      || { HTTP_STATUS="000"; MOCK_HDRS=""; RESP_BODY=""; return; }
  fi
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  MOCK_HDRS="$(cat "$TMP_DIR/hdrs.txt")"
}
config_get() { # config_get <env-code>
  call GET "/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=$1" ""
}
scenario_post() { # scenario_post <body>
  call POST "/api/projects/$PROJECT_ID/scenarios" "$1"
}

call POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"scenario flow gate\",\"description\":\"throwaway\"}"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[scenario-flow] FAIL: project create got $HTTP_STATUS ${RESP_BODY:0:200}" >&2
  exit 1
fi
PROJECT_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call GET "/api/projects/$PROJECT_ID/environments" ""
ENV_ID="$(printf '%s' "$RESP_BODY" | jq -r '.[0].id')"
ENV_CODE="$(printf '%s' "$RESP_BODY" | jq -r '.[0].code')"
log "project=$PROJECT_ID env=$ENV_ID/$ENV_CODE"

seed_rule() { # seed_rule <name> <path> <priority> <case-or-empty> <body-json>
  local name="$1" path="$2" prio="$3" case="$4" body="$5" headers='{}'
  [[ -n "$case" ]] && headers="{\"X-Mock-Case\":\"$case\"}"
  call POST "/api/projects/$PROJECT_ID/http-rules" \
    "{\"name\":\"$name\",\"path\":\"$path\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":$(printf '%s' "$body" | jq -Rs .),\"matchHeaders\":$headers,\"priority\":$prio,\"enabled\":true,\"environmentId\":$ENV_ID,\"permanent\":true}"
}
seed_rule "sc-fallback" "/api/sc" 0 "" '{"tier":"base"}'
check_eq "兜底规则 /api/sc 入库 201" "$HTTP_STATUS" "201"
seed_rule "sc-fast" "/api/sc" 10 "fast" '{"tier":"fast","oid":"{{var.orderId}}"}'
check_eq "fast Case 规则入库 201" "$HTTP_STATUS" "201"
FAST_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "pay-base" "/api/pay" 0 "" '{"tier":"pay-base"}'
check_eq "兜底规则 /api/pay 入库 201" "$HTTP_STATUS" "201"
PAY_BASE_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "pay-quick" "/api/pay" 10 "quick" '{"tier":"quick"}'
check_eq "quick Case 规则入库 201" "$HTTP_STATUS" "201"
QUICK_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "done-base" "/api/done" 0 "" '{"tier":"done-base"}'
check_eq "兜底规则 /api/done 入库 201" "$HTTP_STATUS" "201"
seed_rule "done-ok" "/api/done" 10 "ok" '{"tier":"done"}'
check_eq "ok Case 规则入库 201" "$HTTP_STATUS" "201"
OK_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"

# ------------------------------------------------------------------ 1) 校验
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏编排\",\"items\":[{\"ruleId\":$FAST_ID}],\"orchestration\":{\"mode\":\"weird\"}}"
check_eq "非法编排模式 400" "$HTTP_STATUS" "400"
check_contains "400 文案指出编排模式" "$RESP_BODY" "步骤编排模式"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"自由循环\",\"items\":[{\"ruleId\":$FAST_ID}],\"orchestration\":{\"mode\":\"free\",\"loop\":true}}"
check_eq "free + loop 被拒 400" "$HTTP_STATUS" "400"
check_contains "400 文案指出循环只属 ordered" "$RESP_BODY" "循环"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏条件名\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"9bad\",\"op\":\"exists\"}}]}"
check_eq "非法条件变量名 400" "$HTTP_STATUS" "400"
check_contains "400 文案指出条件变量名" "$RESP_BODY" "条件变量名"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏算子\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"tier\",\"op\":\"like\",\"value\":\"x\"}}]}"
check_eq "非法条件算子 400" "$HTTP_STATUS" "400"
check_contains "400 文案列出合法算子" "$RESP_BODY" "equals / notEquals / exists / notExists"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"缺值\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"tier\",\"op\":\"equals\"}}]}"
check_eq "equals 缺比较值 400" "$HTTP_STATUS" "400"
check_contains "400 文案要求比较值" "$RESP_BODY" "需要提供比较值"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"多值\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"tier\",\"op\":\"exists\",\"value\":\"x\"}}]}"
check_eq "exists 带比较值 400" "$HTTP_STATUS" "400"
check_contains "400 文案说明不接受比较值" "$RESP_BODY" "不接受比较值"

# 默认（未传 orchestration）→ 视图规范化 free / loop=false
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"默认自由\",\"items\":[{\"ruleId\":$FAST_ID}]}"
check_eq "默认自由场景创建 201" "$HTTP_STATUS" "201"
FREE_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
check_eq "视图默认 orchestration.mode=free" "$(printf '%s' "$RESP_BODY" | jq -r '.orchestration.mode')" "free"
check_eq "视图默认 orchestration.loop=false" "$(printf '%s' "$RESP_BODY" | jq -r '.orchestration.loop')" "false"

# ------------------------------------------------------------------ 2) 有序 + 循环主链路
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"顺序循环\",\"items\":[{\"ruleId\":$FAST_ID},{\"ruleId\":$QUICK_ID},{\"ruleId\":$OK_ID}],\"orchestration\":{\"mode\":\"ordered\",\"loop\":true}}"
check_eq "有序循环场景创建 201" "$HTTP_STATUS" "201"
ORD_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
check_eq "编排回读 mode=ordered" "$(printf '%s' "$RESP_BODY" | jq -r '.orchestration.mode')" "ordered"
check_eq "编排回读 loop=true" "$(printf '%s' "$RESP_BODY" | jq -r '.orchestration.loop')" "true"
check_eq "成员顺序按 items 下标 0=fast" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].caseName')" "fast"
check_eq "成员顺序按 items 下标 1=quick" "$(printf '%s' "$RESP_BODY" | jq -r '.items[1].caseName')" "quick"
check_eq "成员顺序按 items 下标 2=ok" "$(printf '%s' "$RESP_BODY" | jq -r '.items[2].caseName')" "ok"

call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$ORD_ID}"
check_eq "启用有序场景 200" "$HTTP_STATUS" "200"

mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "未轮到第 2 步：回落兜底应答" "$BODY" '"pay-base"'
check_contains "未轮到第 2 步：回显 2/3:waiting" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/3:waiting"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "第 1 步命中 fast" "$BODY" '"fast"'
check_contains "第 1 步回显 1/3:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/3:injected"
check_contains "第 1 步注入 Case 头" "$MOCK_HDRS" "X-Mock-Case: fast"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "重复第 1 步：回落兜底" "$BODY" '"base"'
check_contains "重复第 1 步：回显 1/3:passed" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/3:passed"
mock_hit "$ENV_CODE" /api/done; BODY="$RESP_BODY"
check_contains "跳过第 2 步直接第 3 步：回落兜底" "$BODY" '"done-base"'
check_contains "跳过第 2 步：回显 3/3:waiting" "$MOCK_HDRS" "X-Mock-Scenario-Step: 3/3:waiting"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "第 2 步命中 quick" "$BODY" '"quick"'
check_contains "第 2 步回显 2/3:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/3:injected"
mock_hit "$ENV_CODE" /api/done; BODY="$RESP_BODY"
check_contains "第 3 步命中 done" "$BODY" '"done"'
check_contains "第 3 步回显 3/3:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 3/3:injected"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "循环：走完回到第 1 步再次命中 fast" "$BODY" '"fast"'
check_contains "循环：回显 1/3:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/3:injected"

# 显式 X-Mock-Case 优先且不推进游标（此刻期望第 2 步 pay）
mock_hit "$ENV_CODE" /api/done "ok"; BODY="$RESP_BODY"
check_contains "显式头直接命中 ok" "$BODY" '"done"'
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "显式头未推进游标：第 2 步仍注入 quick" "$BODY" '"quick"'
check_contains "第 2 步回显 2/3:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/3:injected"

# 日志 diagnostics：waiting 的失败回落记录步骤证据
call GET "/api/projects/$PROJECT_ID/logs?matched=true&ruleId=$PAY_BASE_ID&page=0&size=1" ""
DIAG_OUTCOME="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.step.outcome')"
DIAG_INDEX="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.step.index')"
DIAG_EXPECTED="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.step.expected')"
DIAG_LOOP="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.step.loop')"
check_eq "日志证据 outcome=waiting" "$DIAG_OUTCOME" "waiting"
check_eq "日志证据 index=2（1 基）" "$DIAG_INDEX" "2"
check_eq "日志证据 expected=1（1 基）" "$DIAG_EXPECTED" "1"
check_eq "日志证据 loop=true" "$DIAG_LOOP" "true"
call GET "/api/projects/$PROJECT_ID/logs?matched=true&ruleId=$FAST_ID&page=0&size=1" ""
DIAG_INJ="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario | "\(.injectedCase)/\(.step.outcome)"')"
check_eq "日志证据 注入成员记录 injectedCase 与步骤结果" "$DIAG_INJ" "fast/injected"

# 停用→重新启用：游标清空
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" '{"scenarioId":null}'
check_eq "停用场景 200" "$HTTP_STATUS" "200"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$ORD_ID}"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "重新启用：游标清零，第 2 步回到 waiting" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/3:waiting"

# config 下发编排块与步骤序号
config_get "$ENV_CODE"
check_eq "config 下发 orchestration.mode" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.orchestration.mode')" "ordered"
check_eq "config 下发 orchestration.loop" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.orchestration.loop')" "true"
check_eq "config 成员带 step=1" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.items[0].step')" "1"
check_eq "config 成员带 step=3" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.items[2].step')" "3"

# ------------------------------------------------------------------ 3) 不循环：走完 done
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"一次到底\",\"items\":[{\"ruleId\":$FAST_ID},{\"ruleId\":$QUICK_ID}],\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}"
check_eq "不循环有序场景创建 201" "$HTTP_STATUS" "201"
FIN_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$FIN_ID}"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "1/2 命中并注入" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/2:injected"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "2/2 命中并注入" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/2:injected"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "走完后第 1 步回落兜底" "$BODY" '"base"'
check_contains "走完后回显 1/2:done" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/2:done"
# 编辑保存重置游标（重排顺序：quick 变第 1 步）
call PUT "/api/projects/$PROJECT_ID/scenarios/$FIN_ID" "{\"name\":\"一次到底\",\"items\":[{\"ruleId\":$QUICK_ID},{\"ruleId\":$FAST_ID}],\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}"
check_eq "编辑有序场景 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "编辑后新第 1 步（quick）立即可命中" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/2:injected"
check_contains "编辑后新第 1 步返回 quick" "$BODY" '"quick"'

# ------------------------------------------------------------------ 4) 条件门控
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"带条件\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"tier\",\"op\":\"equals\",\"value\":\"vip\"}},{\"ruleId\":$QUICK_ID,\"when\":{\"var\":\"orderId\",\"op\":\"exists\"}}],\"variables\":{\"tier\":\"gold\"}}"
check_eq "带条件场景创建 201" "$HTTP_STATUS" "201"
CND_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
check_eq "条件回读 when.var" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].when.var')" "tier"
check_eq "条件回读 when.op" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].when.op')" "equals"
check_eq "条件回读 when.value" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].when.value')" "vip"
check_eq "exists 条件不带 value 字段" "$(printf '%s' "$RESP_BODY" | jq -r '.items[1].when | has("value")')" "false"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$CND_ID}"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "条件不满足（tier=gold ≠ vip）：回落兜底" "$BODY" '"base"'
check_contains "条件不满足：回显 1/2:condition-false" "$MOCK_HDRS" "X-Mock-Scenario-Step: 1/2:condition-false"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "exists 条件不满足（无 orderId）：回落兜底" "$BODY" '"pay-base"'
check_contains "exists 条件不满足：回显 2/2:condition-false" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/2:condition-false"
# 改条件为匹配：tier == gold 注入；orderId notExists 注入
call PUT "/api/projects/$PROJECT_ID/scenarios/$CND_ID" "{\"name\":\"带条件\",\"items\":[{\"ruleId\":$FAST_ID,\"when\":{\"var\":\"tier\",\"op\":\"equals\",\"value\":\"gold\"}},{\"ruleId\":$QUICK_ID,\"when\":{\"var\":\"orderId\",\"op\":\"notExists\"}}],\"variables\":{\"tier\":\"gold\"}}"
check_eq "条件修改保存 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "equals 条件满足：注入 fast" "$BODY" '"fast"'
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "notExists 条件满足：注入 quick" "$BODY" '"quick"'

# 条件读取前一步抽取的动态变量（顺序模式第 2 步 when orderId equals O-77）
seed_rule "src-case" "/api/src" 10 "src" '{"orderId":"O-77"}'
check_eq "来源步 Case 规则入库 201" "$HTTP_STATUS" "201"
SRC_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"抽取条件联动\",\"items\":[{\"ruleId\":$SRC_ID,\"extract\":[{\"var\":\"orderId\",\"from\":\"orderId\"}]},{\"ruleId\":$QUICK_ID,\"when\":{\"var\":\"orderId\",\"op\":\"equals\",\"value\":\"O-77\"}}],\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}"
check_eq "抽取条件联动场景创建 201" "$HTTP_STATUS" "201"
CHAIN_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$CHAIN_ID}"
mock_hit "$ENV_CODE" /api/src; BODY="$RESP_BODY"
check_contains "联动第 1 步：抽取 orderId=ok 且注入" "$MOCK_HDRS" "X-Mock-Scenario-Extract: orderId=ok"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "联动第 2 步：条件用抽取值满足后注入 quick" "$BODY" '"quick"'
check_contains "联动第 2 步：回显 2/2:injected" "$MOCK_HDRS" "X-Mock-Scenario-Step: 2/2:injected"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
