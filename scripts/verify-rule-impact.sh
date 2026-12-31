#!/usr/bin/env bash
# Isolated end-to-end verification for 规则影响范围：谁在依赖这条规则 (R30).
#
# Starts a temporary H2 backend on a random loopback port, seeds 5 rules on /pay + 1 independent
# rule, creates & activates a scenario referencing the Case rule, drives real mock hits, then reads
# GET /api/projects/{id}/http-rules/{ruleId}/impact for every risk level:
#   Case rule (active scenario + 2 hits) -> HIGH, scenario/competitors/nextActive, 2 trace rows
#   fallback (1 hit, higher-priority active rule before it) -> HIGH, nextActive = low rule
#   low rule (no hits, competitors only) -> MEDIUM, no nextActive
#   disabled high priority -> NONE, "规则已停用"
#   /other (no competitors) -> LOW, explicit "同环境没有其他同 method/path/targetHost 的规则"
# Plus hours window echo / out-of-range 400, unknown & cross-project 404, and read-only check
# (impact reads never write invocation logs).
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[rule-impact] %s\n' "$*"; }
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
check_ne() {
  local desc="$1" actual="$2" unexpected="$3"
  if [[ "$actual" != "$unexpected" ]]; then ok "$desc"; else bad "$desc (unexpected '$unexpected')"; fi
}

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[rule-impact] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[rule-impact] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-rule-impact-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="IMP$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[rule-impact] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[rule-impact] FAIL: backend did not become ready" >&2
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
  out="$(command curl -sS -D "$TMP_DIR/mock.headers" -X "$method" "$BASE/mock/$PROJECT_CODE$path" -H "Host: localhost" "$@" -w $'\n%{http_code}')" || true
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

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"规则影响范围 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[rule-impact] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[rule-impact] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rule-impact] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
log "fixture: project=$PROJECT_ID dev=$DEV_ID"

create_rule() { # create_rule <json> → prints id
  local payload="$1"
  call POST "/api/projects/$PROJECT_ID/http-rules" "$payload"
  if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
    echo "[rule-impact] FAIL: create rule HTTP $HTTP_STATUS: $RESP_BODY" >&2
    exit 1
  fi
  jq -r '.id' <<<"$RESP_BODY"
}
CASE_RULE="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"支付失败 Case",path:"/pay",method:"GET",matchHeaders:{"X-Mock-Case":"declined"},statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":false}",priority:10,
  enabled:true,environmentId:$env,permanent:true}')")"
FALLBACK="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"支付兜底",path:"/pay",method:"GET",statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":true}",priority:5,
  enabled:true,environmentId:$env,permanent:true}')")"
LOW_RULE="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"低优先级兜底",path:"/pay",method:"GET",statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":1}",priority:1,
  enabled:true,environmentId:$env,permanent:true}')")"
DISABLED_HIGH="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"停用的高优先级",path:"/pay",method:"GET",statusCode:200,
  contentType:"application/json",responseBody:"{\"ok\":2}",priority:20,
  enabled:false,environmentId:$env,permanent:true}')")"
OTHER_RULE="$(create_rule "$(jq -nc --argjson env "$DEV_ID" '{
  name:"别的接口",path:"/other",method:"GET",statusCode:200,
  contentType:"application/json",responseBody:"{}",priority:5,
  enabled:true,environmentId:$env,permanent:true}')")"
log "rules: case=$CASE_RULE fallback=$FALLBACK low=$LOW_RULE disabledHigh=$DISABLED_HIGH other=$OTHER_RULE"

echo "== 造流量：场景激活前命中兜底 1 次，激活引用 Case 规则的场景后命中 Case 2 次 =="
mock_call GET "/pay" -H "X-Mock-Env: dev"
check_eq "场景激活前 /pay 命中兜底规则" "$(header_of "$RESP_HEADERS" "X-Mock-Rule-Id")" "$FALLBACK"
call POST "/api/projects/$PROJECT_ID/scenarios" \
  "{\"environmentId\":$DEV_ID,\"name\":\"支付失败\",\"items\":[{\"ruleId\":$CASE_RULE}]}"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rule-impact] FAIL: scenario make HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
SCENARIO_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call PUT "/api/projects/$PROJECT_ID/scenarios/active?environment=dev" "{\"scenarioId\":$SCENARIO_ID}"
check_eq "激活场景返回 200" "$HTTP_STATUS" "200"
for _ in 1 2; do
  mock_call GET "/pay" -H "X-Mock-Env: dev"
  check_eq "激活后 /pay 命中 Case 规则" "$(header_of "$RESP_HEADERS" "X-Mock-Rule-Id")" "$CASE_RULE"
done

echo "== Case 规则（生效场景引用 + 2 次命中）→ 影响较高 =="
LOGS_BEFORE="$(log_total)"
call GET "/api/projects/$PROJECT_ID/http-rules/$CASE_RULE/impact" ""
check_eq "影响范围返回 200" "$HTTP_STATUS" "200"
check_eq "riskLevel=HIGH" "$(jq -r '.riskLevel' <<<"$RESP_BODY")" "HIGH"
check_eq "riskLabel=影响较高" "$(jq -r '.riskLabel' <<<"$RESP_BODY")" "影响较高"
check_eq "active=true" "$(jq -r '.active' <<<"$RESP_BODY")" "true"
check_eq "environment=dev" "$(jq -r '.environment' <<<"$RESP_BODY")" "dev"
check_contains "summary 说明生效场景引用" "$(jq -r '.summary' <<<"$RESP_BODY")" "当前生效场景「支付失败」正在引用"
check_contains "summary 说明 24h 命中 2 次" "$(jq -r '.summary' <<<"$RESP_BODY")" "近 24 小时命中 2 次"
check_contains "summary 点名接管规则" "$(jq -r '.summary' <<<"$RESP_BODY")" "#${FALLBACK}「支付兜底」"
check_eq "traffic.windowHours=24" "$(jq -r '.traffic.windowHours' <<<"$RESP_BODY")" "24"
check_eq "traffic.hits=2" "$(jq -r '.traffic.hits' <<<"$RESP_BODY")" "2"
check_eq "traffic.faultHits=0" "$(jq -r '.traffic.faultHits' <<<"$RESP_BODY")" "0"
check_eq "traffic.lastHitAt 非空" "$(jq -r '.traffic.lastHitAt != null' <<<"$RESP_BODY")" "true"
check_eq "traffic.recent 2 条 trace 证据" "$(jq -r '.traffic.recent | length' <<<"$RESP_BODY")" "2"
check_eq "recent[0] 请求行 GET /pay" "$(jq -r '.traffic.recent[0].method + " " + .traffic.recent[0].path' <<<"$RESP_BODY")" "GET /pay"
check_ne "recent[0] 带追踪号" "$(jq -r '.traffic.recent[0].traceId // ""' <<<"$RESP_BODY")" ""
check_eq "scenarios 列出 1 个场景" "$(jq -r '.scenarios | length' <<<"$RESP_BODY")" "1"
check_eq "场景 id 一致" "$(jq -r '.scenarios[0].id' <<<"$RESP_BODY")" "$SCENARIO_ID"
check_eq "场景标注 current=true" "$(jq -r '.scenarios[0].current' <<<"$RESP_BODY")" "true"
check_eq "currentScenario.name=支付失败" "$(jq -r '.currentScenario.name' <<<"$RESP_BODY")" "支付失败"
check_eq "competitors 列出 3 条同接口规则" "$(jq -r '.competitors | length' <<<"$RESP_BODY")" "3"
check_eq "competitors[0] 为停用的高优先级" "$(jq -r '.competitors[0].ruleId' <<<"$RESP_BODY")" "$DISABLED_HIGH"
check_eq "停用规则不算先匹配" "$(jq -r '.competitors[0].evaluatedBefore' <<<"$RESP_BODY")" "false"
check_eq "competitors[1] 为兜底" "$(jq -r '.competitors[1].ruleId' <<<"$RESP_BODY")" "$FALLBACK"
check_eq "competitors[2] 为低优先级" "$(jq -r '.competitors[2].ruleId' <<<"$RESP_BODY")" "$LOW_RULE"
check_eq "nextActive 为兜底规则" "$(jq -r '.nextActive.ruleId' <<<"$RESP_BODY")" "$FALLBACK"
check_contains "warnings 首条说明命中与接管" "$(jq -r '.warnings[0]' <<<"$RESP_BODY")" "近 24 小时命中 2 次"
check_contains "warnings 首条点名接管规则" "$(jq -r '.warnings[0]' <<<"$RESP_BODY")" "#${FALLBACK}「支付兜底」"
check_contains "warnings 说明当前生效场景依赖" "$(jq -r '.warnings[1]' <<<"$RESP_BODY")" "当前生效场景「支付失败」引用了这条规则"

echo "== 兜底规则（1 次命中，被更高优先级 Case 先匹配）→ 影响较高 =="
call GET "/api/projects/$PROJECT_ID/http-rules/$FALLBACK/impact" ""
check_eq "兜底规则 riskLevel=HIGH" "$(jq -r '.riskLevel' <<<"$RESP_BODY")" "HIGH"
check_eq "兜底规则 hits=1" "$(jq -r '.traffic.hits' <<<"$RESP_BODY")" "1"
check_eq "兜底规则 scenarios 为空" "$(jq -r '.scenarios | length' <<<"$RESP_BODY")" "0"
check_eq "兜底规则无 currentScenario" "$(jq -r '.currentScenario // "none"' <<<"$RESP_BODY")" "none"
check_eq "Case 规则先于兜底匹配" "$(jq -r "[.competitors[] | select(.ruleId==$CASE_RULE)][0].evaluatedBefore" <<<"$RESP_BODY")" "true"
check_eq "兜底停用后由低优先级接管" "$(jq -r '.nextActive.ruleId' <<<"$RESP_BODY")" "$LOW_RULE"
check_contains "summary 说明停用后由低优先级接管" "$(jq -r '.summary' <<<"$RESP_BODY")" "#${LOW_RULE}「低优先级兜底」"
check_contains "warnings 点名更高优先级规则" "$(jq -r '.warnings | join(" | ")' <<<"$RESP_BODY")" "同接口有 1 条更高优先级生效规则先于它匹配"
check_contains "warnings 点名 Case 规则" "$(jq -r '.warnings | join(" | ")' <<<"$RESP_BODY")" "#${CASE_RULE}「支付失败 Case」"

echo "== 低优先级规则（无命中、仅竞争）→ 有一定影响，无后续规则接管 =="
call GET "/api/projects/$PROJECT_ID/http-rules/$LOW_RULE/impact" ""
check_eq "低优先级 riskLevel=MEDIUM" "$(jq -r '.riskLevel' <<<"$RESP_BODY")" "MEDIUM"
check_eq "低优先级 riskLabel=有一定影响" "$(jq -r '.riskLabel' <<<"$RESP_BODY")" "有一定影响"
check_eq "低优先级 hits=0" "$(jq -r '.traffic.hits' <<<"$RESP_BODY")" "0"
check_eq "低优先级无 nextActive" "$(jq -r '.nextActive // "none"' <<<"$RESP_BODY")" "none"
check_contains "summary 说明无命中无引用" "$(jq -r '.summary' <<<"$RESP_BODY")" "近 24 小时没有命中，也没有场景引用"
check_contains "summary 说明无后续规则接管" "$(jq -r '.summary' <<<"$RESP_BODY")" "同接口没有后续生效规则可接管"
check_contains "warnings 说明 2 条更高优先级规则" "$(jq -r '.warnings | join(" | ")' <<<"$RESP_BODY")" "同接口有 2 条更高优先级生效规则先于它匹配"

echo "== 停用的高优先级规则 → 无流量影响 =="
call GET "/api/projects/$PROJECT_ID/http-rules/$DISABLED_HIGH/impact" ""
check_eq "停用规则 riskLevel=NONE" "$(jq -r '.riskLevel' <<<"$RESP_BODY")" "NONE"
check_eq "停用规则 riskLabel=无流量影响" "$(jq -r '.riskLabel' <<<"$RESP_BODY")" "无流量影响"
check_eq "停用规则 active=false" "$(jq -r '.active' <<<"$RESP_BODY")" "false"
check_contains "summary 说明当前未生效" "$(jq -r '.summary' <<<"$RESP_BODY")" "当前未生效"
check_contains "warnings 首条说明规则已停用" "$(jq -r '.warnings[0]' <<<"$RESP_BODY")" "规则已停用"

echo "== 独立接口规则 → 影响较低 =="
call GET "/api/projects/$PROJECT_ID/http-rules/$OTHER_RULE/impact" ""
check_eq "独立接口 riskLevel=LOW" "$(jq -r '.riskLevel' <<<"$RESP_BODY")" "LOW"
check_eq "独立接口 riskLabel=影响较低" "$(jq -r '.riskLabel' <<<"$RESP_BODY")" "影响较低"
check_eq "独立接口 competitors 为空" "$(jq -r '.competitors | length' <<<"$RESP_BODY")" "0"
check_contains "warnings 说明同环境没有同接口规则" "$(jq -r '.warnings | join(" | ")' <<<"$RESP_BODY")" "同环境没有其他同 method/path/targetHost 的规则"

echo "== 统计窗口与错误分支 =="
call GET "/api/projects/$PROJECT_ID/http-rules/$CASE_RULE/impact?hours=1" ""
check_eq "hours=1 正常返回" "$HTTP_STATUS" "200"
check_eq "windowHours 回显 1" "$(jq -r '.traffic.windowHours' <<<"$RESP_BODY")" "1"
check_contains "summary 随窗口改写" "$(jq -r '.summary' <<<"$RESP_BODY")" "近 1 小时命中 2 次"
call GET "/api/projects/$PROJECT_ID/http-rules/$CASE_RULE/impact?hours=168" ""
check_eq "hours=168 正常返回" "$HTTP_STATUS" "200"
call GET "/api/projects/$PROJECT_ID/http-rules/$CASE_RULE/impact?hours=0" ""
check_eq "hours=0 返回 400" "$HTTP_STATUS" "400"
check_contains "hours=0 提示范围" "$(jq -r '.message' <<<"$RESP_BODY")" "1 到 168"
call GET "/api/projects/$PROJECT_ID/http-rules/$CASE_RULE/impact?hours=169" ""
check_eq "hours=169 返回 400" "$HTTP_STATUS" "400"

call GET "/api/projects/$PROJECT_ID/http-rules/999999/impact" ""
check_eq "未知规则 404" "$HTTP_STATUS" "404"
check_contains "未知规则提示不属于该项目" "$(jq -r '.message' <<<"$RESP_BODY")" "不存在或不属于该项目"

call POST "/api/projects" "$(jq -nc --arg code "${PROJECT_CODE}O" '{code:$code,name:"其它项目"}')"
OTHER_PROJECT="$(jq -r '.id // empty' <<<"$RESP_BODY")"
call GET "/api/projects/$OTHER_PROJECT/http-rules/$CASE_RULE/impact" ""
check_eq "跨项目规则 404" "$HTTP_STATUS" "404"

check_eq "影响范围查询只读：调用日志总数不变" "$(log_total)" "$LOGS_BEFORE"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
