#!/usr/bin/env bash
# Isolated end-to-end verification for 场景化 Case 组合 (backlog #2 / R21).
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

log() { printf '[scenarios-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[scenarios-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[scenarios-e2e] FAIL: missing $JAR; build it first" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-scenarios.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="SCN$(date +%H%M%S | tail -5)$$"
SCENARIO_NAME="支付联调"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[scenarios-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[scenarios-e2e] FAIL: backend did not become ready" >&2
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

# ------------------------------------------------------------------ seed
call POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"scenarios gate\",\"description\":\"throwaway\"}"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[scenarios-e2e] FAIL: project create got $HTTP_STATUS ${RESP_BODY:0:200}" >&2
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
check_eq "兜底规则入库 201" "$HTTP_STATUS" "201"
FALLBACK_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "sc-fast" "/api/sc" 10 "fast" '{"tier":"fast","oid":"{{var.orderId}}","missing":"{{var.nope}}"}'
check_eq "fast Case 规则入库 201" "$HTTP_STATUS" "201"
FAST_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "sc-slow" "/api/sc" 11 "slow" '{"tier":"slow"}'
check_eq "slow Case 规则入库 201" "$HTTP_STATUS" "201"
seed_rule "pay-quick" "/api/pay" 10 "quick" '{"pay":"quick"}'
check_eq "另一接口 quick Case 规则入库 201" "$HTTP_STATUS" "201"
QUICK_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"

# 第二个环境 + 独立兜底：验证「当前生效场景」是环境级而不是全局。
call POST "/api/projects/$PROJECT_ID/environments" "{\"code\":\"sit\",\"name\":\"sit env\",\"production\":false}"
check_eq "第二环境创建 201" "$HTTP_STATUS" "201"
SIT_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"sit-fallback\",\"path\":\"/api/sc\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"tier\\\":\\\"base2\\\"}\",\"priority\":0,\"enabled\":true,\"environmentId\":$SIT_ID,\"permanent\":true}"
check_eq "第二环境兜底规则入库 201" "$HTTP_STATUS" "201"

# ------------------------------------------------------------------ 1) CRUD 校验
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏成员\",\"items\":[{\"ruleId\":$FALLBACK_ID}]}"
check_eq "兜底规则不能当成员（400）" "$HTTP_STATUS" "400"
check_contains "400 文案指向可切换 Case" "$RESP_BODY" "不是可切换的 Case"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"空场景\",\"items\":[]}"
check_eq "空成员被拒（400）" "$HTTP_STATUS" "400"
SLOW_ID="$(call GET "/api/projects/$PROJECT_ID/http-rules?environment=$ENV_CODE" "" >/dev/null 2>&1; \
  printf '%s' "$RESP_BODY" | jq -r '[.[] | select(.name=="sc-slow")][0].id')"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"歧义\",\"items\":[{\"ruleId\":$FAST_ID},{\"ruleId\":$SLOW_ID}]}"
check_eq "同一接口两个 Case 被拒（400）" "$HTTP_STATUS" "400"
check_contains "400 文案说明每接口只有一个 Case" "$RESP_BODY" "只能选一个 Case"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"$SCENARIO_NAME\",\"description\":\"下单+支付一条龙\",\"items\":[{\"ruleId\":$FAST_ID},{\"ruleId\":$QUICK_ID}]}"
check_eq "跨接口各选一 Case 创建成功（201）" "$HTTP_STATUS" "201"
SCENARIO_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
check_eq "场景视图成员数 2" "$(printf '%s' "$RESP_BODY" | jq -r '.items | length')" "2"
check_eq "创建后默认未生效" "$(printf '%s' "$RESP_BODY" | jq -r '.active')" "false"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"$SCENARIO_NAME\",\"items\":[{\"ruleId\":$FAST_ID}]}"
check_eq "同环境重名被拒（400）" "$HTTP_STATUS" "400"
check_contains "400 文案提到同名" "$RESP_BODY" "同名"
call GET "/api/projects/$PROJECT_ID/scenarios?environment=$ENV_CODE" ""
check_eq "场景列表长度 1" "$(printf '%s' "$RESP_BODY" | jq -r 'length')" "1"
check_eq "列表成员的规则名回读" "$(printf '%s' "$RESP_BODY" | jq -r '.[0].items[0].ruleName')" "sc-fast"

# 场景变量（R22 起参与运行语义）：保存回读 + 名称/值校验
call PUT "/api/projects/$PROJECT_ID/scenarios/$SCENARIO_ID" \
  "{\"environmentId\":$ENV_ID,\"name\":\"$SCENARIO_NAME\",\"description\":\"下单+支付一条龙\",\"items\":[{\"ruleId\":$FAST_ID},{\"ruleId\":$QUICK_ID}],\"variables\":{\"orderPrefix\":\"R21\",\"orderId\":\"O-777\"}}"
check_eq "编辑（含场景变量）返回 200" "$HTTP_STATUS" "200"
check_eq "variables 原样回读" "$(printf '%s' "$RESP_BODY" | jq -r '.variables.orderId')" "O-777"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏变量名\",\"items\":[{\"ruleId\":$FAST_ID}],\"variables\":{\"9bad name\":\"x\"}}"
check_eq "非法变量名被拒（400）" "$HTTP_STATUS" "400"
check_contains "400 文案指向变量名规则" "$RESP_BODY" "变量名"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"对象变量\",\"items\":[{\"ruleId\":$FAST_ID}],\"variables\":{\"obj\":{\"a\":1}}}"
check_eq "对象值变量被拒（400，联动走成员抽取配置）" "$HTTP_STATUS" "400"
check_contains "400 文案说明值只支持字符串" "$RESP_BODY" "只支持字符串"

# ------------------------------------------------------------------ 2) 激活与运行时注入
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "激活前无头命中兜底 base" "$BODY" '"base"'
mock_hit "$ENV_CODE" /api/sc "fast"; BODY="$RESP_BODY"
check_contains "激活前显式命中占位符保持字面" "$BODY" '{{var.orderId}}'
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$SCENARIO_ID}"
check_eq "启用场景返回 200" "$HTTP_STATUS" "200"
check_eq "返回体指回当前生效场景" "$(printf '%s' "$RESP_BODY" | jq -r '.activeScenarioId')" "$SCENARIO_ID"
call GET "/api/projects/$PROJECT_ID/scenarios?environment=$ENV_CODE" ""
check_eq "列表行同步标注生效中" "$(printf '%s' "$RESP_BODY" | jq -r '.[0].active')" "true"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "激活后无头命中场景 Case（fast）" "$BODY" '"fast"'
check_contains "响应头回显场景选中的 Case" "$MOCK_HDRS" "X-Mock-Case: fast"
check_contains "场景变量渲染进响应 Body" "$BODY" '"oid":"O-777"'
check_contains "未知变量保持字面（拼写可见）" "$BODY" '{{var.nope}}'
check_contains "回显头带生效场景 id" "$MOCK_HDRS" "X-Mock-Scenario-Active: $SCENARIO_ID"
check_contains "回显头列出变量名（升序）" "$MOCK_HDRS" "X-Mock-Scenario-Vars: orderId,orderPrefix"
mock_hit "$ENV_CODE" /api/pay; BODY="$RESP_BODY"
check_contains "场景没显式请求的接口也按场景选 Case" "$BODY" '"quick"'
mock_hit "$ENV_CODE" /api/sc "slow"; BODY="$RESP_BODY"
check_contains "显式 X-Mock-Case 头永远优先于场景" "$BODY" '"slow"'
mock_hit "$ENV_CODE" /api/sc "fast"; BODY="$RESP_BODY"
check_contains "显式头只豁免注入不豁免变量渲染" "$BODY" '"oid":"O-777"'
mock_hit "sit" /api/sc; BODY="$RESP_BODY"
check_contains "同项目其他环境不受影响（按环境生效）" "$BODY" '"base2"'
config_get "$ENV_CODE"
check_eq "SDK config 下发 scenario 名" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.name')" "$SCENARIO_NAME"
check_eq "SDK config scenario 成员指回规则" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.items[0].ruleId')" "$FAST_ID"
check_eq "SDK config scenario 成员带 Case 名" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.items[0].case')" "fast"
check_eq "SDK config scenario 下发变量" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.variables.orderId')" "O-777"

# ------------------------------------------------------------------ 3) 生产闸门（对不属于本环境的场景）
call POST "/api/projects/$PROJECT_ID/environments" "{\"code\":\"prod\",\"name\":\"prod env\",\"production\":true}"
check_eq "生产环境创建 201" "$HTTP_STATUS" "201"
call GET "/api/projects/$PROJECT_ID/environments" ""
PROD_ID="$(printf '%s' "$RESP_BODY" | jq -r '[.[] | select(.code=="prod")][0].id')"
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"prod-rule\",\"path\":\"/api/never\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{}\",\"priority\":5,\"enabled\":false,\"environmentId\":$PROD_ID,\"permanent\":true}"
check_eq "生产环境连停用态新规则都拒绝（400）" "$HTTP_STATUS" "400"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=prod" "{\"scenarioId\":$SCENARIO_ID}"
check_eq "dev 场景不能在生产环境启用（400）" "$HTTP_STATUS" "400"
check_contains "400 文案解释场景归属" "$RESP_BODY" "不属于环境"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=prod" '{"scenarioId":null}'
check_eq "生产环境允许「停用」动作（200）" "$HTTP_STATUS" "200"

# ------------------------------------------------------------------ 4) 停用、成员失效与删除回落
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" '{"scenarioId":null}'
check_eq "停用场景返回 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "停用后回到兜底 base" "$BODY" '"base"'
check_eq "停用后不再回显场景头" \
  "$([[ "$MOCK_HDRS" == *"X-Mock-Scenario-Active"* ]] && echo yes || echo no)" "no"
config_get "$ENV_CODE"
check_eq "停用后 config 不再下发 scenario" "$(printf '%s' "$RESP_BODY" | jq -r 'has("scenario")')" "false"

call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$SCENARIO_ID}"
check_eq "再次启用返回 200" "$HTTP_STATUS" "200"
call PUT "/api/http-rules/$FAST_ID" \
  "{\"name\":\"sc-fast\",\"path\":\"/api/sc\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"tier\\\":\\\"fast\\\"}\",\"matchHeaders\":{\"X-Mock-Case\":\"fast\"},\"priority\":10,\"enabled\":false,\"environmentId\":$ENV_ID,\"permanent\":true}"
check_eq "停用成员规则返回 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_eq "成员被停用后自然回落兜底（200 而非 404）" "$HTTP_STATUS" "200"
check_contains "停用成员回落服务的是兜底响应" "$BODY" '"base"'
call GET "/api/projects/$PROJECT_ID/scenarios?environment=$ENV_CODE" ""
check_eq "场景列表标注失效成员" "$(printf '%s' "$RESP_BODY" | jq -r '.[0].items[0].enabled')" "false"
call DELETE "/api/projects/$PROJECT_ID/scenarios/$SCENARIO_ID" ""
check_eq "删除场景返回 200" "$HTTP_STATUS" "200"
call GET "/api/projects/$PROJECT_ID/scenarios?environment=$ENV_CODE" ""
check_eq "删除后列表为空" "$(printf '%s' "$RESP_BODY" | jq -r 'length')" "0"
mock_hit "$ENV_CODE" /api/sc; BODY="$RESP_BODY"
check_contains "删除生效场景后环境回到无场景（兜底服务）" "$BODY" '"base"'

# ------------------------------------------------------------------ 5) R23 响应字段抽取
seed_rule "ex-src" "/api/exsrc" 10 "src" '{"data":{"orderId":"O-EX-1","nested":{"sku":"S-7"}}}'
SRC_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "ex-use" "/api/exuse" 10 "use" '{"paid":"{{var.orderId}}","sku":"{{var.sku}}","ghost":"{{var.ghost}}"}'
USE_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "ex-broken" "/api/exbroken" 10 "broken" '{"data":{}}'
BROKEN_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
seed_rule "ex-raw" "/api/exraw" 10 "raw" 'not-a-json-body'
RAW_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"

# 非法抽取配置：路径语法、变量名、同成员重名、单成员条数
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏抽取路径\",\"items\":[{\"ruleId\":$SRC_ID,\"extract\":[{\"var\":\"v\",\"from\":\"data[*].id\"}]}]}"
check_eq "通配路径被拒（400）" "$HTTP_STATUS" "400"
check_contains "400 文案说明点号+下标语法" "$RESP_BODY" "抽取路径"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"坏抽取变量名\",\"items\":[{\"ruleId\":$SRC_ID,\"extract\":[{\"var\":\"9bad!\",\"from\":\"a.b\"}]}]}"
check_eq "抽取变量名沿用静态变量口径（400）" "$HTTP_STATUS" "400"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"重名抽取\",\"items\":[{\"ruleId\":$SRC_ID,\"extract\":[{\"var\":\"v\",\"from\":\"a\"},{\"var\":\"v\",\"from\":\"b\"}]}]}"
check_eq "同成员抽取变量重名被拒（400）" "$HTTP_STATUS" "400"
check_contains "400 文案提到重复" "$RESP_BODY" "重复"
ELEVEN="$(node -e 'const r=[];for(let i=1;i<=11;i++)r.push(JSON.stringify({var:"v"+i,from:"a"+i}));process.stdout.write("["+r.join(",")+"]")')"
scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"抽取超条数\",\"items\":[{\"ruleId\":$SRC_ID,\"extract\":$ELEVEN}]}"
check_eq "单成员超过 10 条被拒（400）" "$HTTP_STATUS" "400"

scenario_post "{\"environmentId\":$ENV_ID,\"name\":\"抽取联动\",\"variables\":{\"orderId\":\"STATIC-777\"},\"items\":["\
"{\"ruleId\":$SRC_ID,\"extract\":[{\"var\":\"orderId\",\"from\":\"data.orderId\"},{\"var\":\"sku\",\"from\":\"data.nested.sku\"}]},"\
"{\"ruleId\":$USE_ID},{\"ruleId\":$BROKEN_ID,\"extract\":[{\"var\":\"orderId\",\"from\":\"data.orderId\"}]},"\
"{\"ruleId\":$RAW_ID,\"extract\":[{\"var\":\"orderId\",\"from\":\"data.orderId\"}]}]}"
check_eq "带抽取配置的场景创建成功（201）" "$HTTP_STATUS" "201"
EX_SCENARIO_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
check_eq "抽取配置随场景持久化回读" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].extract | length')" "2"
check_eq "抽取路径原样回读" "$(printf '%s' "$RESP_BODY" | jq -r '.items[0].extract[1].from')" "data.nested.sku"

mock_hit "$ENV_CODE" /api/exsrc "src"; BODY="$RESP_BODY"
check_eq "启用前抽取配置完全不生效" \
  "$([[ "$MOCK_HDRS" == *"X-Mock-Scenario-Extract"* ]] && echo yes || echo no)" "no"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$EX_SCENARIO_ID}"
check_eq "启用抽取场景返回 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/exuse; BODY="$RESP_BODY"
check_contains "抽取发生前消费步只见静态值" "$BODY" '"paid":"STATIC-777"'
check_contains "未定义变量保持字面" "$BODY" '{{var.ghost}}'
mock_hit "$ENV_CODE" /api/exsrc; BODY="$RESP_BODY"
check_contains "来源步回显抽取结果（升序 ok）" "$MOCK_HDRS" "X-Mock-Scenario-Extract: orderId=ok,sku=ok"
mock_hit "$ENV_CODE" /api/exuse; BODY="$RESP_BODY"
check_contains "动态抽取值覆盖同名静态值" "$BODY" '"paid":"O-EX-1"'
check_contains "新抽取变量裸点号可读" "$BODY" '"sku":"S-7"'
check_contains "消费步变量名清单并入抽取变量" "$MOCK_HDRS" "X-Mock-Scenario-Vars: orderId,sku"
mock_hit "$ENV_CODE" /api/exbroken; BODY="$RESP_BODY"
check_contains "路径断裂记 fail 且不产生变量" "$MOCK_HDRS" "X-Mock-Scenario-Extract: orderId=fail:not-found"
mock_hit "$ENV_CODE" /api/exuse; BODY="$RESP_BODY"
check_contains "抽取失败保留旧值（不清空）" "$BODY" '"paid":"O-EX-1"'
mock_hit "$ENV_CODE" /api/exraw; BODY="$RESP_BODY"
check_contains "非 JSON 响应记 fail:not-json" "$MOCK_HDRS" "X-Mock-Scenario-Extract: orderId=fail:not-json"
config_get "$ENV_CODE"
check_eq "config 下发的是当前生效值（动态覆盖静态）" "$(printf '%s' "$RESP_BODY" | jq -r '.scenario.variables.orderId')" "O-EX-1"
# 调用日志的 diagnostics 证据：来源步 extractions、消费步 extractedNames
sleep 1
call GET "/api/projects/$PROJECT_ID/logs?matched=true&ruleId=$RAW_ID&page=0&size=1" ""
RAW_DIAG="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.extractions[0] | "\(.var)=\(.status)"')"
check_eq "来源步日志 diagnostics 记录 extractions" "$RAW_DIAG" "orderId=fail:not-json"
call GET "/api/projects/$PROJECT_ID/logs?matched=true&ruleId=$USE_ID&page=0&size=1" ""
USE_NAMES="$(printf '%s' "$RESP_BODY" | jq -r '.content[0].diagnostics | fromjson | .scenario.extractedNames')"
check_contains "消费步日志 diagnostics 记录 extractedNames" "$USE_NAMES" "orderId"
# 重新启用即清空（内存联动状态从干净开始）
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" "{\"scenarioId\":$EX_SCENARIO_ID}"
check_eq "重新启用抽取场景返回 200" "$HTTP_STATUS" "200"
mock_hit "$ENV_CODE" /api/exuse; BODY="$RESP_BODY"
check_contains "重新启用后动态值已清空回到静态视图" "$BODY" '"paid":"STATIC-777"'
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=$ENV_CODE" '{"scenarioId":null}'
call DELETE "/api/projects/$PROJECT_ID/scenarios/$EX_SCENARIO_ID" ""
check_eq "抽取场景可正常删除（200）" "$HTTP_STATUS" "200"

# 跨项目隔离
call POST /api/projects "{\"code\":\"${PROJECT_CODE}X\",\"name\":\"scenarios gate other\",\"description\":\"throwaway\"}"
OTHER_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call GET "/api/projects/$OTHER_ID/scenarios?environment=$ENV_CODE" ""
check_eq "别的项目查不到本项目场景（空列表或环境不存在被兜底）" "$([[ "$HTTP_STATUS" == "200" ]] && printf '%s' "$RESP_BODY" | jq -r 'length' || echo "$HTTP_STATUS")" "0"

log "scenario gate result: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" == "0" ]] || exit 1
printf '[scenarios-e2e] OK\n'
