#!/usr/bin/env bash
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mkdir -p logs

BASE="${BASE_URL:-http://localhost:8081}"
PROJECT_CODE="${MOCK_PROJECT:-DEMO}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-platform-cookie.XXXXXX)"
PASS=0
FAIL=0
cleanup_urls=()

# Every API call in this script is made as the logged-in admin.
curl() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

cleanup() {
  for url in "${cleanup_urls[@]:-}"; do
    curl -X DELETE "$url" >/dev/null 2>&1 || true
  done
  rm -f "$COOKIE_JAR"
}
trap cleanup EXIT

ok() {
  PASS=$((PASS + 1))
  echo "  [PASS] $1"
}

bad() {
  FAIL=$((FAIL + 1))
  echo "  [FAIL] $1"
}

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:180})"; fi
}

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

# Portable millisecond clock: macOS date has no %3N.
now_ms() {
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import time; print(int(time.time() * 1000))'
  else
    perl -MTime::HiRes=time -e 'printf("%d\n", time * 1000)'
  fi
}

echo "== Readiness =="
backend_ready=0
for _ in $(seq 1 60); do
  if command curl -sf "$BASE/api/ready" | grep -q '"status":"READY"'; then
    backend_ready=1
    break
  fi
  sleep 1
done
if [[ "$backend_ready" != "1" ]]; then
  echo "Backend is not ready (schema migrations / seeding incomplete): $(command curl -sS "$BASE/api/ready" 2>/dev/null)"
  exit 1
fi
echo "  ready (migrations and seeding complete)"

echo "== Mode =="
mode_json="$(command curl -sS "$BASE/api/auth/me")"
mode="$(echo "$mode_json" | jq -r '.mode // (if .authenticated then "authenticated" else "authenticated" end)')"
if [[ "$mode" == "local" ]]; then
  ACTOR="$(echo "$mode_json" | jq -r '.username // "local"')"
  echo "  local single-user mode (no login, actor=$ACTOR)"
else
  ACTOR="$ADMIN_USER"
  echo "== Login =="
  login_code="$(command curl -sS -o /tmp/mock-platform-login.json -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login as '$ADMIN_USER' failed with HTTP $login_code: $(cat /tmp/mock-platform-login.json 2>/dev/null)"
    echo "Set MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD to match the backend configuration."
    exit 1
  fi
  if [[ "$(jq -r '.mustChangePassword // false' /tmp/mock-platform-login.json)" == "true" ]]; then
    echo "Account '$ADMIN_USER' must change its password first."
    echo "Use a temporary instance with MOCK_SKIP_PASSWORD_CHANGE=true, or change the password via the UI."
    exit 1
  fi
  echo "  logged in as $ADMIN_USER"
fi

echo "== Health =="
health="$(curl "$BASE/api/health")"
check_contains "backend health endpoint" "$health" '"status":"UP"'

project_id="$(curl "$BASE/api/projects" | jq -r --arg code "$PROJECT_CODE" '.[] | select(.code==$code) | .id' | head -1)"
if [[ -z "$project_id" || "$project_id" == "null" ]]; then
  echo "Project '$PROJECT_CODE' not found. Start the backend to seed it, or create it in the Web UI."
  exit 1
fi
echo "  project $PROJECT_CODE id=$project_id"

# X-Mock-Env is mandatory (no silent default fallback), so every /mock/ call below has to name the
# environment its rules were created in. Ask the platform which one is default instead of guessing.
env_json="$(curl "$BASE/api/projects/$project_id/environments")"
default_env_id="$(echo "$env_json" | jq -r '.[] | select(.isDefault==true) | .id' | head -1)"
ENV_CODE="$(echo "$env_json" | jq -r --arg id "$default_env_id" \
  '.[] | select((.id | tostring) == $id) | .code' | head -1)"
if [[ -z "$ENV_CODE" || "$ENV_CODE" == "null" ]]; then
  echo "No default environment for project '$PROJECT_CODE': $env_json"
  exit 1
fi
echo "  default environment: $ENV_CODE (id=$default_env_id)"

suffix="$RANDOM$RANDOM"

echo "== HTTP mock =="
rule_payload="$(jq -n \
  --arg name "verify-http-$suffix" \
  --arg path "/verify/http-$suffix" \
  --argjson env "$default_env_id" \
  '{name:$name, path:$path, method:"GET", statusCode:200, contentType:"application/json",
    responseBody:"{\"verify\":true}", delayMs:150, priority:0, enabled:true, environmentId:$env}')"
rule_json="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" \
  -H 'Content-Type: application/json' -d "$rule_payload")"
rule_id="$(echo "$rule_json" | jq -r '.id')"
cleanup_urls+=("$BASE/api/http-rules/$rule_id")
check_eq "HTTP rule createdBy recorded" "$(echo "$rule_json" | jq -r '.createdBy')" "$ACTOR"

# Without the header the platform must refuse rather than pick an environment on its own.
noenv="$(curl -w $'\n%{http_code}' "$BASE/mock/$PROJECT_CODE/verify/http-$suffix")"
check_eq "missing X-Mock-Env is refused" "${noenv##*$'\n'}" "400"
check_contains "missing X-Mock-Env says which header" "${noenv%$'\n'*}" 'MISSING_ENV'

start_ms="$(now_ms)"
response="$(curl -w $'\n%{http_code}' -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/$PROJECT_CODE/verify/http-$suffix")"
elapsed_ms="$(( $(now_ms) - start_ms ))"
code="${response##*$'\n'}"
body="${response%$'\n'*}"
check_eq "HTTP mock status" "$code" "200"
check_contains "HTTP mock body" "$body" '"verify":true'
if [[ "$elapsed_ms" -ge 140 ]]; then
  ok "HTTP mock delay applied (${elapsed_ms}ms)"
else
  bad "HTTP mock delay expected >=140ms, got ${elapsed_ms}ms"
fi

headers_dump="$(curl -D - -o /dev/null -H "X-Mock-Env: $ENV_CODE" "$BASE/mock/$PROJECT_CODE/verify/http-$suffix")"
check_contains "mock rule header returned" "$headers_dump" "X-Mock-Rule-Id"

update_payload="$(jq -n \
  --arg name "verify-http-$suffix-updated" \
  --arg path "/verify/http-$suffix" \
  --argjson env "$default_env_id" \
  '{name:$name, path:$path, method:"GET", statusCode:200, contentType:"application/json",
    responseBody:"{\"verify\":true}", delayMs:150, priority:0, enabled:true, environmentId:$env}')"
update_json="$(curl -X PUT "$BASE/api/http-rules/$rule_id" \
  -H 'Content-Type: application/json' -d "$update_payload")"
check_eq "HTTP rule updatedBy recorded" "$(echo "$update_json" | jq -r '.updatedBy')" "$ACTOR"

match_payload="$(jq -n \
  --arg name "verify-match-$suffix" \
  --arg path "/verify/match-$suffix" \
  --argjson env "$default_env_id" \
  '{name:$name, path:$path, method:"GET", statusCode:200, contentType:"application/json",
    responseBody:"{\"matched\":\"header-query\"}", matchQuery:{k:"v"}, matchHeaders:{"X-Verify":"yes"},
    delayMs:0, priority:0, enabled:true, environmentId:$env}')"
match_id="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" \
  -H 'Content-Type: application/json' -d "$match_payload" | jq -r '.id')"
cleanup_urls+=("$BASE/api/http-rules/$match_id")

match_response="$(curl -w $'\n%{http_code}' -H "X-Mock-Env: $ENV_CODE" -H 'X-Verify: yes' \
  "$BASE/mock/$PROJECT_CODE/verify/match-$suffix?k=v")"
check_eq "HTTP header+query match status" "${match_response##*$'\n'}" "200"
check_contains "HTTP header+query match body" "${match_response%$'\n'*}" 'header-query'

miss_response="$(curl -w $'\n%{http_code}' -H "X-Mock-Env: $ENV_CODE" \
  "$BASE/mock/$PROJECT_CODE/verify/match-$suffix?k=v")"
check_eq "HTTP header miss status" "${miss_response##*$'\n'}" "404"
check_contains "HTTP header miss payload" "${miss_response%$'\n'*}" '"matched":false'

unmatched="$(curl -w $'\n%{http_code}' -H "X-Mock-Env: $ENV_CODE" \
  "$BASE/mock/$PROJECT_CODE/verify/not-found-$suffix")"
check_eq "unmatched request status" "${unmatched##*$'\n'}" "404"
check_contains "unmatched request hint" "${unmatched%$'\n'*}" "No mock rule matched"

# The workbench reads one endpoint for everything above, so check the numbers it will show as the
# requests are still fresh.
echo "== 24h hit aggregation =="
stats_json="$(curl "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=$ENV_CODE")"
check_eq "hit stats window defaults to 24h" "$(echo "$stats_json" | jq -r '.windowHours')" "24"
check_eq "hit stats counts the hits of the rule just called" \
  "$(echo "$stats_json" | jq -r --argjson id "$rule_id" '[.rules[]? | select(.ruleId==$id)][0].hits // "none"')" "2"
check_eq "hit stats folds those hits into the interface" \
  "$(echo "$stats_json" | jq -r --arg key "GET /verify/http-$suffix" '[.endpoints[]? | select(.key==$key)][0].hits // "none"')" "2"
check_contains "hit stats keeps the misses on their concrete url" \
  "$(echo "$stats_json" | jq -c --arg path "/verify/not-found-$suffix" '[.paths[]? | select(.path==$path)][0]')" 'NO_RULE'
check_eq "hit stats rejects a window outside 1-720h" \
  "$(curl -o /dev/null -w '%{http_code}' "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=$ENV_CODE&hours=0")" "400"
check_eq "hit stats refuses an environment that does not exist" \
  "$(curl -o /dev/null -w '%{http_code}' "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=no-such-env-$suffix")" "404"

# 两条正确性口径要在真实平台上成立：Case 有没有被认领由后端说，顶栏合计要和可见卡片对得上。
claim_path="/verify/claim-$suffix"
claim_fallback_id="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "verify-claim-fb-$suffix" --arg path "$claim_path" --argjson env "$default_env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"answer\":\"fallback\"}",priority:0,enabled:true,environmentId:$env}')" | jq -r '.id')"
cleanup_urls+=("$BASE/api/http-rules/$claim_fallback_id")
claim_case_id="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "verify-claim-case-$suffix" --arg path "$claim_path" --argjson env "$default_env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"answer\":\"ready\"}",matchHeaders:{"X-Mock-Case":"ready"},
          priority:20,enabled:true,environmentId:$env}')" | jq -r '.id')"
cleanup_urls+=("$BASE/api/http-rules/$claim_case_id")

# The marker the platform can honour, and one that names a Case nobody defined.
curl -o /dev/null -H "X-Mock-Env: $ENV_CODE" -H 'X-Mock-Case: ready' "$BASE/mock/$PROJECT_CODE$claim_path"
claimed_by_fallback="$(curl -H "X-Mock-Env: $ENV_CODE" -H 'X-Mock-Case: nope-xyz' "$BASE/mock/$PROJECT_CODE$claim_path")"
check_contains "an unknown Case is answered by the fallback, not a 404" "$claimed_by_fallback" '"answer":"fallback"'

claim_stats="$(curl "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=$ENV_CODE")"
verdict() { # verdict <stats json> <rule id> -> claimed | unclaimed | none
  echo "$1" | jq -r --argjson id "$2" '[.rules[]? | select(.ruleId==$id)][0]
    | if . == null then "missing-row"
      elif .lastCaseClaimed == true then "claimed"
      elif .lastCaseClaimed == false then "unclaimed"
      else "none" end'
}
check_eq "hit stats says a named Case was claimed by that rule" \
  "$(verdict "$claim_stats" "$claim_case_id")" "claimed"
check_eq "hit stats names the answering rule's own Case" \
  "$(echo "$claim_stats" | jq -r --argjson id "$claim_case_id" '[.rules[]? | select(.ruleId==$id)][0].lastCaseName // "none"')" "ready"
check_eq "hit stats points out that the fallback took a marker nobody owns" \
  "$(verdict "$claim_stats" "$claim_fallback_id")" "unclaimed"
check_contains "hit stats keeps the asked-for Case next to the verdict" \
  "$(echo "$claim_stats" | jq -r --argjson id "$claim_fallback_id" '[.rules[]? | select(.ruleId==$id)][0].lastCaseHeader // "none"')" "nope-xyz"
check_eq "a miss reports no verdict instead of blaming the fallback" \
  "$(echo "$claim_stats" | jq -r --arg path "/verify/not-found-$suffix" \
     '[.paths[]? | select(.path==$path)][0] | has("lastCaseClaimed")')" "false"
check_eq "an unattributed miss row has no Case owner" \
  "$(echo "$claim_stats" | jq -r --arg path "/verify/not-found-$suffix" '[.paths[]? | select(.path==$path)][0] | if .lastCaseName == null then "none" else "named" end')" "none"

curl -o /dev/null -X DELETE "$BASE/api/http-rules/$claim_case_id"
orphan_stats="$(curl "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=$ENV_CODE")"
check_eq "a deleted rule keeps no row of its own in the aggregation" \
  "$(echo "$orphan_stats" | jq -r --argjson id "$claim_case_id" '[.rules[]? | select(.ruleId==$id)] | length')" "0"
check_eq "its past hits are disclosed on their own line" \
  "$(echo "$orphan_stats" | jq -r '.totals.orphanHits >= 1')" "true"
check_eq "the bar total equals the visible interface cards" \
  "$(echo "$orphan_stats" | jq -r '.totals.hits == ([.endpoints[]?.hits] | add // 0)')" "true"
check_eq "the bar total equals the sum of the rule rows underneath it" \
  "$(echo "$orphan_stats" | jq -r '.totals.hits == ([.rules[]?.hits] | add // 0)')" "true"

echo "== Cache mock =="
curl -X PUT "$BASE/api/projects/$project_id/cache" -H 'Content-Type: application/json' \
  -d '{"key":"verify:cache","value":"v1","ttlSeconds":2}' >/dev/null
found="$(curl "$BASE/api/projects/$project_id/cache/item?key=verify:cache" | jq -r '.found')"
check_eq "cache hit before TTL" "$found" "true"
sleep 3
found="$(curl "$BASE/api/projects/$project_id/cache/item?key=verify:cache" | jq -r '.found')"
check_eq "cache expired after TTL" "$found" "false"
curl -X PUT "$BASE/api/projects/$project_id/cache" -H 'Content-Type: application/json' \
  -d '{"key":"verify:cache","value":"v2","ttlSeconds":0}' >/dev/null
deleted="$(curl -X DELETE "$BASE/api/projects/$project_id/cache/item?key=verify:cache" | jq -r '.deleted')"
check_eq "cache delete" "$deleted" "true"
found="$(curl "$BASE/api/projects/$project_id/cache/item?key=verify:cache" | jq -r '.found')"
check_eq "cache miss after delete" "$found" "false"

echo "== MQ mock =="
topic_payload="$(jq -n --arg name "verify-topic-$suffix" '{name:$name, description:"verification topic"}')"
topic_id="$(curl -X POST "$BASE/api/projects/$project_id/mq/topics" \
  -H 'Content-Type: application/json' -d "$topic_payload" | jq -r '.id')"
cleanup_urls+=("$BASE/api/mq/topics/$topic_id")

rule_payload='{"name":"ping reply","matchType":"CONTAINS","matchValue":"ping","replyBody":"{\"pong\":true}","delayMs":0,"enabled":true}'
curl -X POST "$BASE/api/mq/topics/$topic_id/rules" \
  -H 'Content-Type: application/json' -d "$rule_payload" >/dev/null

publish_result="$(curl -X POST "$BASE/api/mq/topics/$topic_id/publish" \
  -H 'Content-Type: application/json' -d '{"content":"ping","headers":{"traceId":"t-1"}}')"
check_eq "MQ auto reply" "$(echo "$publish_result" | jq -r '.replies[0].content')" '{"pong":true}'

consumed="$(curl -X POST "$BASE/api/mq/topics/$topic_id/consume")"
check_eq "MQ consume pending produced message" "$(echo "$consumed" | jq 'length')" "1"

no_reply="$(curl -X POST "$BASE/api/mq/topics/$topic_id/publish" \
  -H 'Content-Type: application/json' -d '{"content":"other"}')"
check_eq "MQ no rule matched -> no reply" "$(echo "$no_reply" | jq '.replies | length')" "0"

message_count="$(curl "$BASE/api/mq/topics/$topic_id/messages" | jq 'length')"
if [[ "$message_count" -ge 3 ]]; then
  ok "MQ message records persisted (${message_count})"
else
  bad "MQ message records expected >=3, got ${message_count}"
fi

echo "== Java method mock (agent) =="
if MOCK_SERVER="$BASE" MOCK_PROJECT="$PROJECT_CODE" \
    "$ROOT/scripts/demo-method.sh" > logs/verify-method.log 2>&1; then
  demo_output="$(cat logs/verify-method.log)"
  check_contains "agent demo RESULT PASS" "$demo_output" "RESULT: PASS"
  check_contains "instance method mocked" "$demo_output" "getUser(\"1\") -> User{id='1', name='Mocked Alice', age=18}"
  check_contains "static method mocked" "$demo_output" 'greeting("agent") -> "Hello from mock platform"'
else
  bad "agent demo exit code non-zero"
  tail -30 logs/verify-method.log
fi

echo "== Call logs =="
logs="$(curl "$BASE/api/projects/$project_id/logs?size=200")"
for type in HTTP METHOD MQ CACHE; do
  check_contains "call log type $type" "$logs" "\"type\":\"$type\""
done

echo "== Frontend unit tests =="
mkdir -p logs
if (cd "$ROOT/frontend" && npm test > "../logs/verify-frontend-tests.log" 2>&1); then
  ok "frontend vitest suite"
else
  bad "frontend vitest suite"
  tail -40 logs/verify-frontend-tests.log
fi

echo "== Admin console production build =="
# The console is what people actually operate; a template that cannot compile must fail the gate.
console_build_log="$ROOT/logs/verify-console-build.log"
if (cd "$ROOT/frontend" && npm run build > "../logs/verify-console-build.log" 2>&1); then
  ok "console vite build"
else
  bad "console vite build"
  tail -40 "$console_build_log"
fi

echo "== Admin console 「按接口」Case workbench =="
# Isolated by design: a temporary H2 backend plus `vite preview` on random ports, so this gate says
# nothing about the resident 8081/5173. Best-effort: it prints SKIP and exits 0 without a Chrome binary.
cases_ui_log="$ROOT/logs/verify-frontend-cases-ui.log"
if bash "$ROOT/scripts/ui_frontend_cases_smoke.sh" > "$cases_ui_log" 2>&1; then
  ok "Case workbench aggregates, writes a plain marker rule and answers it (CDP)"
else
  bad "Case workbench aggregates, writes a plain marker rule and answers it (CDP)"
  tail -30 "$cases_ui_log"
fi

echo "== Admin console 时间趋势弹窗（五档窗口） =="
# Round-5 delivery, now a permanent gate (five window presets since round 15): isolated backend +
# vite preview + headless Chrome over CDP (skips cleanly without Chrome). Pins the trend dialog end
# to end: entry, 60-minute and 7-day bars, human-worded totals with the fault phrase, legend, and
# the 「只看故障注入」 drill landing on /logs?fault=true with the filter applied and only the
# fault row listed.
trend_ui_log="$ROOT/logs/verify-frontend-trend-ui.log"
if bash "$ROOT/scripts/ui_frontend_trend_smoke.sh" > "$trend_ui_log" 2>&1; then
  ok "趋势弹窗：入口、五档切换（60 分钟柱/7 天柱）、故障提示文案、下钻日志页 fault 过滤 (CDP)"
else
  bad "趋势弹窗：入口、五档切换（60 分钟柱/7 天柱）、故障提示文案、下钻日志页 fault 过滤 (CDP)"
  tail -30 "$trend_ui_log"
fi

echo "== Admin console 方法规则试推演（规则侧入口） =="
# Round-16 delivery: the method-rules workbench gains a 试推演 entry in the editor's 「更多」 menu.
# This pins the whole click path over CDP: entry, CONTAINS/EQUALS-aware arg prefill, environment
# landing on the rule's own env, the hit answer rendered like the log-replay row, the miss answer
# with per-candidate reasons, and the read-only promise (still zero METHOD logs afterwards).
method_eval_ui_log="$ROOT/logs/verify-frontend-method-evaluate-ui.log"
if bash "$ROOT/scripts/ui_frontend_method_evaluate_smoke.sh" > "$method_eval_ui_log" 2>&1; then
  ok "方法试推演：入口、预填参数/环境、命中/暂不命中答案、候选原因、零日志 (CDP)"
else
  bad "方法试推演：入口、预填参数/环境、命中/暂不命中答案、候选原因、零日志 (CDP)"
  tail -30 "$method_eval_ui_log"
fi

echo "== Admin console CACHE 日志替代验证（重放读取 / 深链 / 写拒绝） =="
# Round-17 delivery: the replay engine's CACHE branch shows up in the logs console. This pins the
# click path over CDP: get rows offer 「重放读取」 whose re-read leaves one new CACHE log and renders
# the 原始记录 → 现在 comparison, the dialog deep-links into the cache workbench with the key
# pre-filtered in the search box, and set rows offer 「为何不能重放」 whose refusal row carries the
# key's current state and writes nothing.
cache_replay_ui_log="$ROOT/logs/verify-frontend-cache-replay-ui.log"
if bash "$ROOT/scripts/ui_frontend_cache_replay_smoke.sh" > "$cache_replay_ui_log" 2>&1; then
  ok "CACHE 替代验证：get 重读留新日志、深链按 key 预填工作台、写拒绝带现状且不写日志 (CDP)"
else
  bad "CACHE 替代验证：get 重读留新日志、深链按 key 预填工作台、写拒绝带现状且不写日志 (CDP)"
  tail -30 "$cache_replay_ui_log"
fi

echo "== Admin console Overview 调用趋势（hit-trend 同源读数） =="
# Round-19 delivery: the Overview trend chart and the 近 1 小时命中率 card read the same hit-trend
# endpoint as the workbench dialog (minute/hour/day windows) instead of bucketing the newest 200
# logs client-side. Over CDP this pins: legend and card numbers equal the endpoint totals (hit /
# miss / fault), 24-hour and 7-day modes render 24/7 bars, the tooltip carries the fault line, and
# fresh traffic shows up after reload.
overview_trend_ui_log="$ROOT/logs/verify-frontend-overview-trend-ui.log"
if bash "$ROOT/scripts/ui_frontend_overview_trend_smoke.sh" > "$overview_trend_ui_log" 2>&1; then
  ok "Overview 趋势与命中率卡走服务端 hit-trend，两档柱数与故障读数正确 (CDP)"
else
  bad "Overview 趋势与命中率卡走服务端 hit-trend，两档柱数与故障读数正确 (CDP)"
  tail -30 "$overview_trend_ui_log"
fi

echo "== OpenAPI 契约同步 API (isolated) =="
# Round-20 delivery: the coverage dialog's 一键同步 turns missing/extra rows into scoped writes.
# Isolated backend proves create-missing + idempotent re-sync, drift stays in pendingReview until
# updateChanged is opted in, extra rules get disabled (never deleted), and the guards (no action
# checked, broken doc, production environment, cross-project environment) reject without writes.
contract_sync_log="$ROOT/logs/verify-contract-sync.log"
if bash "$ROOT/scripts/verify-contract-sync.sh" > "$contract_sync_log" 2>&1; then
  ok "契约同步：补缺失/漂移需确认/停用文档外不删除/生产与跨项目拒绝 (isolated)"
else
  bad "契约同步：补缺失/漂移需确认/停用文档外不删除/生产与跨项目拒绝 (isolated)"
  tail -40 "$contract_sync_log"
fi

echo "== Admin console OpenAPI 覆盖率弹窗（一键同步契约差异） =="
# CDP half of the R20 delivery: inject the document into the coverage dialog, sync with only
# 补缺失 (no confirm dialog, direct run), then with 停用文档外 (must confirm), and assert the
# alert counts, the auto re-analysis (缺失归零), backend-side create/disable evidence and the
# all-unchecked front-end guard.
contract_sync_ui_log="$ROOT/logs/verify-frontend-contract-sync-ui.log"
if bash "$ROOT/scripts/ui_frontend_contract_sync_smoke.sh" > "$contract_sync_ui_log" 2>&1; then
  ok "覆盖率弹窗一键同步：默认勾选、二次确认、结果回读与后端核账一致 (CDP)"
else
  bad "覆盖率弹窗一键同步：默认勾选、二次确认、结果回读与后端核账一致 (CDP)"
  tail -30 "$contract_sync_ui_log"
fi

echo "== 场景化 Case 组合 API (isolated) =="
# Round-21 delivery: 场景 packs one Case per endpoint and the environment activates it wholesale.
# Isolated backend proves CRUD validation (fallback is not a Case, one Case per endpoint, unique
# name), activation switching header-less /mock answers with X-Mock-Case echo, explicit-header
# precedence, per-environment isolation, the additive config `scenario` block, disabled members
# falling back to the default Case (never 404), production activation rejection and delete clearing
# the environment reference.
scenarios_log="$ROOT/logs/verify-scenarios.log"
if bash "$ROOT/scripts/verify-scenarios.sh" > "$scenarios_log" 2>&1; then
  ok "场景打包/整套切换/显式头优先/成员失效回落/config 下发/生产拒绝启用 (isolated)"
else
  bad "场景打包/整套切换/显式头优先/成员失效回落/config 下发/生产拒绝启用 (isolated)"
  tail -40 "$scenarios_log"
fi

echo "== 场景步骤编排 API (isolated) =="
# Round-26 delivery: scenarios learned ordered steps (items order as step order), loop back to step 1,
# and per-member conditions evaluated on merged static+extracted variables. Drives validation 400s,
# ordered waiting/passed/injected/done headers, loop wrap, explicit-header precedence without cursor
# advance, diagnostics step evidence, re-activation/edit cursor reset, member conditions and
# extracted-value-driven conditions on a throwaway backend.
flow_log="$ROOT/logs/verify-scenario-flow.log"
if bash "$ROOT/scripts/verify-scenario-flow.sh" > "$flow_log" 2>&1; then
  ok "场景步骤编排：顺序约束/循环/条件门控/回显头/日志证据/重置与校验 (isolated)"
else
  bad "场景步骤编排：顺序约束/循环/条件门控/回显头/日志证据/重置与校验 (isolated)"
  tail -40 "$flow_log"
fi

echo "== Admin console 场景切换页 =="
# CDP half of the R21 delivery: the 场景切换 page must seed via API but drive everything in the
# browser — empty state, editor listing only Case-bearing endpoints, one Case per endpoint picks,
# required-name guard, activation banner with member chips, real header-less /mock answers,
# explicit-header fallback, edit re-fill, deactivate, disabled-member warning and the production
# page refusing activation.
scenarios_ui_log="$ROOT/logs/verify-frontend-scenarios-ui.log"
if bash "$ROOT/scripts/ui_frontend_scenarios_smoke.sh" > "$scenarios_ui_log" 2>&1; then
  ok "场景切换页：编辑器勾选、启用横幅、真实注入、失效提示与生产禁用一致 (CDP)"
else
  bad "场景切换页：编辑器勾选、启用横幅、真实注入、失效提示与生产禁用一致 (CDP)"
  tail -30 "$scenarios_ui_log"
fi

echo "== Admin console 场景步骤编排与成员条件 (CDP) =="
# Round-26 console half: the 场景切换 editor gains a step-orchestration section (free/ordered,
# loop toggle, member order up/down) and per-member condition rows; drives the whole flow in the
# browser and re-checks runtime step headers / fallbacks / loop wrap / edit back-fill over HTTP.
flow_ui_log="$ROOT/logs/verify-frontend-scenario-flow-ui.log"
if bash "$ROOT/scripts/ui_frontend_scenario_flow_smoke.sh" > "$flow_ui_log" 2>&1; then
  ok "场景步骤编排页：顺序/循环/条件编辑、运行时回显与回落、编辑回填一致 (CDP)"
else
  bad "场景步骤编排页：顺序/循环/条件编辑、运行时回显与回落、编辑回填一致 (CDP)"
  tail -30 "$flow_ui_log"
fi

echo "== Batch mock API (isolated) =="
# Isolated temporary H2 backend on random loopback ports: never touches the resident 8081 data.
batch_api_log="$ROOT/logs/verify-batch-mock.log"
if bash "$ROOT/scripts/verify-batch-mock.sh" > "$batch_api_log" 2>&1; then
  ok "batch preview/create/conditions/response, root wildcard, production guard and atomic rollback"
else
  bad "batch preview/create/conditions/response, root wildcard, production guard and atomic rollback"
  tail -40 "$batch_api_log"
fi

echo "== 调用日志重放 API (isolated) =="
# Round-4 delivery, now a permanent gate: isolated backend on a random port proving the full
# replay contract — HTTP live replay (new log + masked headers), fault-reset replay framing,
# MQ republish, METHOD dry-run (incl. disabled-rule explanation), batch mixed outcomes and
# the 1..50 validation limits.
replay_log="$ROOT/logs/verify-log-replay.log"
if bash "$ROOT/scripts/verify-log-replay.sh" > "$replay_log" 2>&1; then
  ok "日志重放：HTTP 实时/MQ 重发/METHOD dry-run/故障措辞/批量混合/上限校验 (isolated)"
else
  bad "日志重放：HTTP 实时/MQ 重发/METHOD dry-run/故障措辞/批量混合/上限校验 (isolated)"
  tail -40 "$replay_log"
fi

echo "== Admin console 批量 Mock 向导 =="
# Isolated backend + vite preview + headless Chrome over CDP; skips cleanly when Chrome is absent.
batch_ui_log="$ROOT/logs/verify-frontend-batch-mock-ui.log"
if bash "$ROOT/scripts/ui_frontend_batch_mock_smoke.sh" > "$batch_ui_log" 2>&1; then
  ok "批量 Mock wizard S1~S4, wildcard flag, 加条件/改响应, conflict dialog, draft, OpenAPI list, prod guard (CDP)"
else
  bad "批量 Mock wizard S1~S4, wildcard flag, 加条件/改响应, conflict dialog, draft, OpenAPI list, prod guard (CDP)"
  tail -30 "$batch_ui_log"
fi

echo "== HAR 流量文件导入 API (isolated) =="
# Round-27 delivery: browser DevTools HAR (log.entries) -> disabled rule drafts. Isolated backend
# proving shape/limit validation, per-entry skip codes (INVALID_ENTRY / UNSUPPORTED_URL /
# NO_RESPONSE / RESPONSE_BINARY / RESPONSE_SKIPPED / INVALID_PATH), value-level masking + path
# wildcard segments, in-batch dedupe keeping the last entry, preview zero-write, disabled drafts
# that serve masked bodies once enabled, skip/overwrite/duplicate strategies, complex-rule
# overwrite refusal and the production refusal on both endpoints.
har_log="$ROOT/logs/verify-har-import.log"
if bash "$ROOT/scripts/verify-har-import.sh" > "$har_log" 2>&1; then
  ok "HAR 导入：格式校验、逐条跳过原因、脱敏泛化、批内去重、预检零写入与三策略 (isolated)"
else
  bad "HAR 导入：格式校验、逐条跳过原因、脱敏泛化、批内去重、预检零写入与三策略 (isolated)"
  tail -40 "$har_log"
fi

echo "== 命中追踪 API (isolated) =="
# Round-28 delivery: a miss is never silent. The /mock 404 body carries nearest candidates,
# hint, candidateTotal and fallbackToReal, response headers expose miss reason and candidate
# count, and GET /api/projects/{id}/trace/{traceId} explains hit/miss (incl. MISSING_ENV and
# empty-env NO_RULE) read-only, by platform trace id or caller X-Trace-Id, with 404/400 guards.
trace_log="$ROOT/logs/verify-request-trace.log"
if bash "$ROOT/scripts/verify-request-trace.sh" > "$trace_log" 2>&1; then
  ok "命中追踪：未命中候选提示/诊断头、按追踪号解释命中与未命中、空环境与缺环境头、只读校验 (isolated)"
else
  bad "命中追踪：未命中候选提示/诊断头、按追踪号解释命中与未命中、空环境与缺环境头、只读校验 (isolated)"
  tail -40 "$trace_log"
fi

echo "== mock.config.json validation & import wizard platform answer (isolated) =="
# Round-32 delivery: GET /api/mock-client/config is what the wizard's alignment step compares against:
# literal enabled rules -> paths, wildcard rules -> patterns (ascending), disabled rules excluded,
# empty env answers enabled=true with empty arrays, production and unknown targets answer
# enabled=false with readable messages and no paths, and add/edit/disable/delete/lockstep updates
# show up on the next read.
config_import_log="$ROOT/logs/verify-config-import.log"
if bash "$ROOT/scripts/verify-config-import.sh" > "$config_import_log" 2>&1; then
  ok "配置导入向导对齐源：paths/patterns 聚合、停用与生产不下发、未知目标不枚举、规则变更实时反映 (isolated)"
else
  bad "配置导入向导对齐源：paths/patterns 聚合、停用与生产不下发、未知目标不枚举、规则变更实时反映 (isolated)"
  tail -40 "$config_import_log"
fi

echo "== Backup / restore drill (isolated) =="
# Round-37 delivery: the drill exports every project from a throwaway SOURCE instance into a
# timestamped archive dir (+SHA256SUMS), validates each bundle, dry-runs and executes the import
# on a second ISOLATED restore target, and reconciles rule counts between source and restored.
# Nothing ever touches resident 8081.
backup_drill_log="$ROOT/logs/verify-backup-restore-drill.log"
if bash "$ROOT/scripts/verify-backup-restore-drill.sh" > "$backup_drill_log" 2>&1; then
  ok "备份恢复演练：全项目导出存档 + 校验和、隔离实例 dry-run/导入恢复、源与恢复规则数一致 (isolated)"
else
  bad "备份恢复演练：全项目导出存档 + 校验和、隔离实例 dry-run/导入恢复、源与恢复规则数一致 (isolated)"
  tail -40 "$backup_drill_log"
fi

echo "== Self monitor API (isolated) =="
# Round-36 delivery: GET /api/self-check is unauthenticated and read-only; every check
# (database / invocationLog / ruleVersions / recycleBin) degrades independently, and real
# /mock hit + miss traffic shows up in the last-hour counters.
self_monitor_log="$ROOT/logs/verify-self-monitor.log"
if bash "$ROOT/scripts/verify-self-monitor.sh" > "$self_monitor_log" 2>&1; then
  ok "自监控端点：免登录只读、四项检查独立容错、最近 1 小时命中与未命中计数 (isolated)"
else
  bad "自监控端点：免登录只读、四项检查独立容错、最近 1 小时命中与未命中计数 (isolated)"
  tail -40 "$self_monitor_log"
fi

echo "== Contract drift status API (isolated) =="
# Round-35 delivery: contract sync saves the latest OpenAPI snapshot; GET /http-rules/contract/status
# re-checks snapshot vs current rules without re-upload (missing / drift / extra / ok), 400/404
# boundaries, read-only.
contract_drift_log="$ROOT/logs/verify-contract-drift.log"
if bash "$ROOT/scripts/verify-contract-drift.sh" > "$contract_drift_log" 2>&1; then
  ok "契约漂移主动提示：快照保存、缺失/不一致/文档外三类、参数边界与只读 (isolated)"
else
  bad "契约漂移主动提示：快照保存、缺失/不一致/文档外三类、参数边界与只读 (isolated)"
  tail -40 "$contract_drift_log"
fi

echo "== Duplicate & shadowed rule detection API (isolated) =="
# Round-33 delivery: GET /api/projects/{id}/http-rules/duplicates?environment=dev finds identical rules
# (same conditions incl. header-name case and JSON key order, winner = priority desc/id asc),
# rules shadowed by a broader higher-precedence rule, and distinct rules with identical responses;
# disabled rules are excluded, environments are isolated, missing environment 400 / unknown env 404,
# and the check is read-only.
duplicate_rules_log="$ROOT/logs/verify-duplicate-rules.log"
if bash "$ROOT/scripts/verify-duplicate-rules.sh" > "$duplicate_rules_log" 2>&1; then
  ok "重复规则检测：完全重复/被遮蔽/响应相同三类、停用不参与、环境隔离、参数边界与只读 (isolated)"
else
  bad "重复规则检测：完全重复/被遮蔽/响应相同三类、停用不参与、环境隔离、参数边界与只读 (isolated)"
  tail -40 "$duplicate_rules_log"
fi

echo "== Sample project API (isolated) =="
# Round-34 delivery: POST /api/projects/sample creates the 电商下单链路 demo — 9 rules (dynamic
# templates, X-Mock-Case success/declined + fallback, wildcard, path variable, delay), 1 scenario,
# clean duplicate detection, real /mock hits for every branch, and a second call creates a new
# suffixed project without touching the first one.
sample_project_log="$ROOT/logs/verify-sample-project.log"
if bash "$ROOT/scripts/verify-sample-project.sh" > "$sample_project_log" 2>&1; then
  ok "示例项目：一键创建 9 条规则 + 1 个场景、真实 /mock 多 Case 命中、重复检测无问题、二次创建不冲突 (isolated)"
else
  bad "示例项目：一键创建 9 条规则 + 1 个场景、真实 /mock 多 Case 命中、重复检测无问题、二次创建不冲突 (isolated)"
  tail -40 "$sample_project_log"
fi

echo "== Rule owner + expiry reminders API (isolated) =="
# Round-31 delivery: PUT /api/http-rules/{id}/owner trims / clears / stays idempotent / rejects
# 65 chars (400) and unknown rules (404); normal updates keep the owner and clones inherit it.
# GET /api/projects/{id}/http-rules/expiry-reminders?environment=dev&days=7 lists expired (within
# the window) + enabled upcoming rules sorted by expiresAt with state/hoursLeft, owner fallback
# RULE -> ENVIRONMENT -> PROJECT, byOwner grouping, days=1/30 windows, days 0/91 400, missing
# environment 400, unknown environment 404, and is read-only (rules + logs unchanged).
rule_owner_log="$ROOT/logs/verify-rule-owner-expiry.log"
if bash "$ROOT/scripts/verify-rule-owner-expiry.sh" > "$rule_owner_log" 2>&1; then
  ok "规则责任人 + 过期提醒：责任人设置/清除/继承、窗口内已过期与即将到期、责任人回退与分组、参数校验与只读 (isolated)"
else
  bad "规则责任人 + 过期提醒：责任人设置/清除/继承、窗口内已过期与即将到期、责任人回退与分组、参数校验与只读 (isolated)"
  tail -40 "$rule_owner_log"
fi

echo "== Rule impact API (isolated) =="
# Round-30 delivery: before disabling/editing/deleting a rule, answer "who depends on this rule" —
# in-environment scenario references (current vs inactive), same-interface competitors ordered by
# real match precedence (priority desc, id asc) with the takeover rule, recent N-hour hits with up
# to 3 trace rows, deterministic risk level HIGH/MEDIUM/LOW/NONE, hours window echo/400, 404 guards
# and read-only (no new invocation logs).
rule_impact_log="$ROOT/logs/verify-rule-impact.log"
if bash "$ROOT/scripts/verify-rule-impact.sh" > "$rule_impact_log" 2>&1; then
  ok "规则影响范围：场景引用、同接口接管次序、近期命中、风险等级、窗口参数、只读校验 (isolated)"
else
  bad "规则影响范围：场景引用、同接口接管次序、近期命中、风险等级、窗口参数、只读校验 (isolated)"
  tail -40 "$rule_impact_log"
fi

echo "== 录制批量转规则 API (isolated) =="
# R24 delivery, permanent gate: isolated backend proving the recordings->rules contract end to
# end — preview never writes, value-pattern masking (phone/ID/Luhn card/email) with wildcard path
# segments, in-batch dedupe to the newest recording, binary refusal, disabled drafts that only
# serve masked bodies once enabled, skip/overwrite/duplicate strategies, selector filtering and
# the production refusal on both endpoints.
rec2rules_log="$ROOT/logs/verify-recordings-to-rules.log"
if bash "$ROOT/scripts/verify-recordings-to-rules.sh" > "$rec2rules_log" 2>&1; then
  ok "录制批量转规则：预检零写入、值级脱敏、三策略、selector、命中占位符与生产拒绝 (isolated)"
else
  bad "录制批量转规则：预检零写入、值级脱敏、三策略、selector、命中占位符与生产拒绝 (isolated)"
  tail -40 "$rec2rules_log"
fi

echo "== gRPC mock API (isolated) ==" # R44
# R44 delivery: opt-in gRPC server (mock.grpc.enabled=true, port mock.grpc.port) on a separate
# port serves /pkg.Service/Method HTTP rules as byte-marshalled unary gRPC methods (no proto
# needed). Text and base64: payloads, priority/path/method matching, grpc-status header errors,
# bad base64, disabled/unregistered methods, project/env/production guards, refresh after rule
# deletion, and GRPC invocation logs.
grpc_log="$ROOT/logs/verify-grpc-mock.log"
if bash "$ROOT/scripts/verify-grpc-mock.sh" > "$grpc_log" 2>&1; then
  ok "gRPC mock：文本/base64 响应、优先级与方法过滤、grpc-status 错误、守卫状态码、刷新重建、调用日志 (isolated)"
else
  bad "gRPC mock：文本/base64 响应、优先级与方法过滤、grpc-status 错误、守卫状态码、刷新重建、调用日志 (isolated)"
  tail -40 "$grpc_log"
fi

echo "== WebSocket mock API (isolated) ==" # R43
# R43 delivery: /mock-ws/{projectCode}/{env}?path=/room/1 serves WebSocket via tomcat-embed-websocket
# (no new dependency). Unmatched messages echo; ANY/GET rules render the response body as a message
# template ({{request.body}}/{{request.path}}/{{request.method}}); wildcard paths cover sub-paths;
# POST-only rules stay HTTP; unknown project/env and production env close with 1003 + reason codes;
# >64KB closes with 1009 MOCK_MESSAGE_TOO_LARGE; invocation logs record matched/miss WS rows.
ws_log="$ROOT/logs/verify-websocket-mock.log"
if bash "$ROOT/scripts/verify-websocket-mock.sh" > "$ws_log" 2>&1; then
  ok "WebSocket mock：模板回复与回显、通配路径、方法过滤、守卫关闭码与原因、超限 1009、调用日志 (isolated)"
else
  bad "WebSocket mock：模板回复与回显、通配路径、方法过滤、守卫关闭码与原因、超限 1009、调用日志 (isolated)"
  tail -40 "$ws_log"
fi

echo "== SSE 流式 mock API (isolated) ==" # R42
# R42 delivery: rules with Content-Type text/event-stream stream real SSE — the body splits into
# event frame templates on blank lines, each frame re-rendered per event ({{seq}}/{{now}} fresh),
# flushed per frame. X-Mock-Sse-Count / X-Mock-Sse-Interval are the allowlisted rule headers;
# defaults echo back; non-SSE rules stay single-shot; faults still take precedence.
sse_log="$ROOT/logs/verify-sse-mock.log"
if bash "$ROOT/scripts/verify-sse-mock.sh" > "$sse_log" 2>&1; then
  ok "SSE 流式 mock：逐帧渲染 flush、事件数循环取模、间隔计时、默认回显、非 SSE 单帧、404 不受影响 (isolated)"
else
  bad "SSE 流式 mock：逐帧渲染 flush、事件数循环取模、间隔计时、默认回显、非 SSE 单帧、404 不受影响 (isolated)"
  tail -40 "$sse_log"
fi

echo "== GraphQL mock API (isolated) ==" # R41
# R41 delivery: the new GRAPHQL_OPERATION match condition selects rules by the request's GraphQL
# operation name — POST body operationName field takes precedence, then the query text; GET uses
# query params. Anonymous operations resolve to an empty name, non-GraphQL payloads only match
# notExists, mismatches surface CONDITIONS_MISMATCH with the parsed operation name.
gql_log="$ROOT/logs/verify-graphql-mock.log"
if bash "$ROOT/scripts/verify-graphql-mock.sh" > "$gql_log" 2>&1; then
  ok "GraphQL mock：操作名选规则（POST 字段/query 文本、GET 参数）、匿名操作、非 GraphQL notExists、诊断与保存校验 (isolated)"
else
  bad "GraphQL mock：操作名选规则（POST 字段/query 文本、GET 参数）、匿名操作、非 GraphQL notExists、诊断与保存校验 (isolated)"
  tail -40 "$gql_log"
fi

echo "== 录制转方法级规则 API (isolated) ==" # R40
# R40 delivery: one recording's response body becomes a JVM method-level rule draft
# (source=RECORDING, disabled, UNVERIFIED). Preview validates ownership/body usability and never
# writes; commit honors the R25-style idempotency key (replay / fingerprint 409); production
# environments are refused on both endpoints; method-rule list confirms returnJson provenance.
r2m_log="$ROOT/logs/verify-recording-method-rule.log"
if bash "$ROOT/scripts/verify-recording-method-rule.sh" > "$r2m_log" 2>&1; then
  ok "录制转方法规则：预检零写入、无响应体/非 JSON 拒绝、停用草稿、幂等回放与指纹 409、生产拒绝 (isolated)"
else
  bad "录制转方法规则：预检零写入、无响应体/非 JSON 拒绝、停用草稿、幂等回放与指纹 409、生产拒绝 (isolated)"
  tail -40 "$r2m_log"
fi

echo "== 批量转规则提交端点幂等键 (isolated) =="
# Round-25 delivery: the commit endpoint accepts an optional idempotencyKey. First keyed commit
# stores the response snapshot in the same transaction as the rule writes; same-key reruns replay
# it without creating duplicates (even under duplicate strategy), same key + different request
# fingerprint is 409, preview never consumes keys, and environments are isolated.
idem_rules_log="$ROOT/logs/verify-to-rules-idempotency.log"
if bash "$ROOT/scripts/verify-to-rules-idempotency.sh" > "$idem_rules_log" 2>&1; then
  ok "批量转规则幂等键：同键回放不重复生成、同键换参 409、预检不占键、环境隔离 (isolated)"
else
  bad "批量转规则幂等键：同键回放不重复生成、同键换参 409、预检不占键、环境隔离 (isolated)"
  tail -40 "$idem_rules_log"
fi

echo "== Admin console 录制批量转规则向导 =="
# CDP half of the R24 delivery: everything through the browser on the 流量录制 page — batch
# checkbox mode, wizard scope/strategy/masking copy, preview stats without plaintext, commit to
# disabled drafts (re-checked over API), skip re-run with the commit button disabled, the
# overwrite-merge strategy, selector bulk pick and the production page refusing the entry.
rec2rules_ui_log="$ROOT/logs/verify-frontend-recordings-to-rules-ui.log"
if bash "$ROOT/scripts/ui_frontend_recordings_to_rules_smoke.sh" > "$rec2rules_ui_log" 2>&1; then
  ok "录制转规则向导：批量勾选、预检脱敏、草稿停用、skip/覆盖、selector 与生产禁用一致 (CDP)"
else
  bad "录制转规则向导：批量勾选、预检脱敏、草稿停用、skip/覆盖、selector 与生产禁用一致 (CDP)"
  tail -30 "$rec2rules_ui_log"
fi

echo "== Admin console GraphQL 操作条件 (CDP) ==" # R41
# Round-41 console half: the rule create wizard gains a GRAPHQL_OPERATION condition source —
# the field input collapses to 操作名自动解析, the value saves with field=null, and real /mock
# traffic hits the UI-created rule via GET operationName / query text and a POST twin rule.
gql_ui_log="$ROOT/logs/verify-frontend-graphql-condition-ui.log"
if bash "$ROOT/scripts/ui_frontend_graphql_condition_smoke.sh" > "$gql_ui_log" 2>&1; then
  ok "GraphQL 操作条件：条件源下拉、操作名自动解析、保存落库、真实 /mock 命中 (CDP)"
else
  bad "GraphQL 操作条件：条件源下拉、操作名自动解析、保存落库、真实 /mock 命中 (CDP)"
  tail -30 "$gql_ui_log"
fi

echo "== Admin console 录制转方法规则对话框 (CDP) ==" # R40
# Round-40 console half: the 流量录制 page detail gains 转方法规则 → wizard (class/method/args) →
# preview draft without writes → commit creates the source=RECORDING disabled rule and jumps to
# the method-rules page. Disabled button for skipped-body recordings and in production.
r2m_ui_log="$ROOT/logs/verify-frontend-recording-method-rule-ui.log"
if bash "$ROOT/scripts/ui_frontend_recording_method_rule_smoke.sh" > "$r2m_ui_log" 2>&1; then
  ok "录制转方法规则对话框：填类名/方法名、预检、生成跳转、无响应体与生产禁用一致 (CDP)"
else
  bad "录制转方法规则对话框：填类名/方法名、预检、生成跳转、无响应体与生产禁用一致 (CDP)"
  tail -30 "$r2m_ui_log"
fi

echo "== Admin console 导入 HAR 生成规则 (CDP) =="
# Round-27 console half: the 流量录制 page gains an 导入 HAR entry + three-step wizard (HAR paste /
# file, conflict strategy, preview stats & skip reasons, commit result). Over CDP it pins local
# JSON validation, preview without plaintext or writes, disabled drafts re-checked over API,
# skip re-run disabling the commit button, overwrite merging only response fields, the real
# /mock hit returning masked placeholders and the production page disabling the entry.
har_ui_log="$ROOT/logs/verify-frontend-har-import-ui.log"
if bash "$ROOT/scripts/ui_frontend_har_import_smoke.sh" > "$har_ui_log" 2>&1; then
  ok "HAR 导入向导：本地校验、预检脱敏、草稿停用、覆盖策略、命中占位符与生产禁用一致 (CDP)"
else
  bad "HAR 导入向导：本地校验、预检脱敏、草稿停用、覆盖策略、命中占位符与生产禁用一致 (CDP)"
  tail -30 "$har_ui_log"
fi

echo "== Admin console 命中追踪与追踪解释 (CDP) =="
# Round-28 console half: the debug console miss card lists nearest candidates with failure
# reasons and a 追踪解释 entry; the trace dialog explains miss/hit (nearest, full candidates,
# unknown/empty trace errors, requery) and the logs page header exposes the same lookup.
trace_ui_log="$ROOT/logs/verify-frontend-request-trace-ui.log"
if bash "$ROOT/scripts/ui_frontend_request_trace_smoke.sh" > "$trace_ui_log" 2>&1; then
  ok "命中追踪页：未命中候选提示、追踪解释弹窗（未命中/命中/校验）与调用日志入口一致 (CDP)"
else
  bad "命中追踪页：未命中候选提示、追踪解释弹窗（未命中/命中/校验）与调用日志入口一致 (CDP)"
  tail -30 "$trace_ui_log"
fi



echo "== Sample project button (CDP) =="
# Round-34 console half: 项目页「创建示例项目」按钮 → 提示条与自动进入示例项目 → 规则页（按规则视图）
# 展示 9 条示例规则 → 场景页展示「下单支付成功」→ 真实 /mock 请求按 X-Mock-Case 返回三种结果。
sample_project_ui_log="$ROOT/logs/verify-frontend-sample-project-ui.log"
if bash "$ROOT/scripts/ui_frontend_sample_project_smoke.sh" > "$sample_project_ui_log" 2>&1; then
  ok "示例项目按钮：一键创建并进入项目、规则/场景页可见、真实 /mock 动态模板与多 Case 命中 (CDP)"
else
  bad "示例项目按钮：一键创建并进入项目、规则/场景页可见、真实 /mock 动态模板与多 Case 命中 (CDP)"
  tail -30 "$sample_project_ui_log"
fi



echo "== Dynamic token insert chips (CDP) =="
# Round-39 console half: 新建规则向导第 2 步的占位符速查与一键插入 chips——速查覆盖
# random/now/seq/request 上下文，点击 chip 把占位符插入响应体光标位置。
token_ui_log="$ROOT/logs/verify-frontend-template-tokens-ui.log"
if bash "$ROOT/scripts/ui_frontend_template_tokens_smoke.sh" > "$token_ui_log" 2>&1; then
  ok "动态占位符速查与一键插入：chips 8 个、点击插入响应体 (CDP)"
else
  bad "动态占位符速查与一键插入：chips 8 个、点击插入响应体 (CDP)"
  tail -30 "$token_ui_log"
fi

echo "== Contract drift dialog (CDP) =="
# Round-35 console half: 规则分析 → 契约漂移检查：同步后契约一致 → 经 API 制造漂移后「重新检查」
# 三类问题 → 不一致行「打开规则」进编辑器。
contract_drift_ui_log="$ROOT/logs/verify-frontend-contract-drift-ui.log"
if bash "$ROOT/scripts/ui_frontend_contract_drift_smoke.sh" > "$contract_drift_ui_log" 2>&1; then
  ok "契约漂移检查弹窗：一致判定、三类漂移计数、重新检查、打开规则进编辑器 (CDP)"
else
  bad "契约漂移检查弹窗：一致判定、三类漂移计数、重新检查、打开规则进编辑器 (CDP)"
  tail -30 "$contract_drift_ui_log"
fi

echo "== Duplicate rules dialog (CDP) =="
# Round-33 console half: 规则分析 → 重复规则检测：汇总计数、三类问题卡片（胜出/被遮蔽规则与条件摘要、
# 原因与建议）、无问题分组不列出、重新检测、打开规则进编辑器。
duplicate_rules_ui_log="$ROOT/logs/verify-frontend-duplicate-rules-ui.log"
if bash "$ROOT/scripts/ui_frontend_duplicate_rules_smoke.sh" > "$duplicate_rules_ui_log" 2>&1; then
  ok "重复规则检测弹窗：三类问题、汇总计数、原因与建议、重新检测、打开规则进编辑器 (CDP)"
else
  bad "重复规则检测弹窗：三类问题、汇总计数、原因与建议、重新检测、打开规则进编辑器 (CDP)"
  tail -30 "$duplicate_rules_ui_log"
fi

echo "== HTTP Mock expiry reminder dialog (CDP) =="
# Round-31 console half: 规则分析「到期提醒」打开弹窗，默认 7 天展示已过期 + 即将到期规则与责任人回退
# （环境责任人 / 规则责任人）及分组；1 天 / 30 天窗口切换；「打开规则」带责任人进编辑器并改责任人保存；
# 重新打开提醒显示新责任人。
expiry_ui_log="$ROOT/logs/verify-frontend-expiry-reminder-ui.log"
if bash "$ROOT/scripts/ui_frontend_expiry_reminder_smoke.sh" > "$expiry_ui_log" 2>&1; then
  ok "到期提醒弹窗：7/1/30 天窗口、责任人回退与分组、打开规则、改责任人保存后回显一致 (CDP)"
else
  bad "到期提醒弹窗：7/1/30 天窗口、责任人回退与分组、打开规则、改责任人保存后回显一致 (CDP)"
  tail -30 "$expiry_ui_log"
fi

echo "== HTTP Mock rule impact dialog (CDP) =="
# Round-30 console half: 按接口 Case 行 / 按规则行菜单 / 编辑器「更多」三个入口打开同一影响范围弹窗，
# 展示风险等级、结论、流量窗口切换、场景引用、同接口接管规则、最近命中证据与提示清单。
rule_impact_ui_log="$ROOT/logs/verify-frontend-rule-impact-ui.log"
if bash "$ROOT/scripts/ui_frontend_rule_impact_smoke.sh" > "$rule_impact_ui_log" 2>&1; then
  ok "规则影响范围弹窗：按接口/按规则/编辑器三入口，风险等级、场景引用、接管规则与窗口切换一致 (CDP)"
else
  bad "规则影响范围弹窗：按接口/按规则/编辑器三入口，风险等级、场景引用、接管规则与窗口切换一致 (CDP)"
  tail -30 "$rule_impact_ui_log"
fi

echo "== Frontend SDK unit tests =="
if (cd "$ROOT/mock-frontend-sdk" && npm test > "../logs/verify-sdk-tests.log" 2>&1); then
  ok "mock-frontend-sdk node --test suite"
else
  bad "mock-frontend-sdk node --test suite"
  tail -40 logs/verify-sdk-tests.log
fi

echo "== Frontend SDK npx scaffold + framework proxy templates + upgrade hint =="
sdk_scaffold_log="$ROOT/logs/verify-sdk-scaffold.log"
if bash "$ROOT/scripts/verify-sdk-scaffold.sh" > "$sdk_scaffold_log" 2>&1; then
  ok "npx mock-frontend-sdk init/check: offline+online paths, proxy templates, upgrade hint (97 checks)"
else
  bad "npx mock-frontend-sdk init/check: offline+online paths, proxy templates, upgrade hint"
  tail -40 "$sdk_scaffold_log"
fi

echo "== Frontend SDK production build smoke =="
sdk_build_log="$ROOT/logs/verify-sdk-build-smoke.log"
if bash "$ROOT/scripts/verify-frontend-sdk-build.sh" > "$sdk_build_log" 2>&1; then
  ok "SDK stripped from a real vite build"
else
  bad "SDK stripped from a real vite build"
  tail -40 "$sdk_build_log"
fi

echo "== Frontend SDK production guard (docs integration + CDP) =="
# Isolated backend + minimal Vite app built straight from the docs + headless Chrome: dev hit,
# production build capture (no /mock rewrite, no X-Mock-* headers), and the runtime env guard.
sdk_guard_log="$ROOT/logs/verify-sdk-prod-guard.log"
if bash "$ROOT/scripts/verify-frontend-sdk-prod-guard.sh" > "$sdk_guard_log" 2>&1; then
  ok "SDK docs integration, dev hit, production build non-interception and runtime environment guard (CDP)"
else
  bad "SDK docs integration, dev hit, production build non-interception and runtime environment guard (CDP)"
  tail -40 "$sdk_guard_log"
fi

echo "== Admin console 前端接入 page =="
# Best-effort: the harness prints SKIP and exits 0 when no Chrome binary is available.
onboard_ui_log="$ROOT/logs/verify-frontend-onboard-ui.log"
if bash "$ROOT/scripts/ui_frontend_onboard_smoke.sh" > "$onboard_ui_log" 2>&1; then
  ok "前端接入 page renders, generates and copies the real config (CDP)"
else
  bad "前端接入 page renders, generates and copies the real config (CDP)"
  tail -30 "$onboard_ui_log"
fi


echo "== mock.config.json import wizard card (CDP) =="
# Round-32 console half: 前端接入页「mock.config.json 校验与导入向导」——SDK 同口径一次列出全部错误、
# 与平台当前答案对齐作用域与路径覆盖、文件选择与粘贴同一校验、规范化预览与复制、清空重置。
config_import_ui_log="$ROOT/logs/verify-frontend-config-import-ui.log"
if bash "$ROOT/scripts/ui_frontend_config_import_smoke.sh" > "$config_import_ui_log" 2>&1; then
  ok "配置导入向导：样例行通过并对齐、非法 JSON、多错误清单、缺失路径阻塞、通配覆盖、文件选择规范化、复制与清空 (CDP)"
else
  bad "配置导入向导：样例行通过并对齐、非法 JSON、多错误清单、缺失路径阻塞、通配覆盖、文件选择规范化、复制与清空 (CDP)"
  tail -30 "$config_import_ui_log"
fi

echo "== Interface multi-Case switching (X-Mock-Case) =="
# Phase 1 promise: the platform needs no new entity, and the SDK really drives it end to end.
cases_log="$ROOT/logs/verify-frontend-cases.log"
if bash "$ROOT/scripts/verify-frontend-cases.sh" > "$cases_log" 2>&1; then
  ok "Case switching works against the live platform and strips from the build"
else
  bad "Case switching works against the live platform and strips from the build"
  tail -40 "$cases_log"
fi

echo "== Shipped SDK example project =="
# The example is what a first-time integrator copies, so it has to run from the files in git.
example_log="$ROOT/logs/verify-frontend-example.log"
if bash "$ROOT/scripts/verify-frontend-example.sh" > "$example_log" 2>&1; then
  ok "examples/basic-vite runs and builds as shipped"
else
  bad "examples/basic-vite runs and builds as shipped"
  tail -40 "$example_log"
fi

echo "== 环境一键迁移 API (isolated) =="
# Round-10a delivery, now a permanent gate: isolated backend proving the dryRun preview, the
# hand-rule move with serving under the new code, conflict reporting and the refusal rules.
migrate_log="$ROOT/logs/verify-env-migrate.log"
if bash "$ROOT/scripts/verify-env-migrate.sh" > "$migrate_log" 2>&1; then
  ok "环境迁移：预览/迁移生效/遮蔽冲突/生产与自身拒绝/幂等 (isolated)"
else
  bad "环境迁移：预览/迁移生效/遮蔽冲突/生产与自身拒绝/幂等 (isolated)"
  tail -40 "$migrate_log"
fi

echo "== Admin console 环境一键迁移向导 (isolated UI) =="
# Round-11 delivery: the wizard's preview-first gating, inline production refusal, shadow
# conflict list, stale-preview relock and the executed move, all through the real page (CDP).
# Skips cleanly when Chrome is absent; the resident 8081/5173 services are never contacted.
env_migrate_ui_log="$ROOT/logs/verify-env-migrate-ui.log"
if bash "$ROOT/scripts/ui_frontend_env_migrate_smoke.sh" > "$env_migrate_ui_log" 2>&1; then
  ok "迁移向导：预览门槛/生产拒绝/遮蔽冲突/留守说明/改码重锁/执行迁移与接口复核 (CDP)"
else
  bad "迁移向导：预览门槛/生产拒绝/遮蔽冲突/留守说明/改码重锁/执行迁移与接口复核 (CDP)"
  tail -30 "$env_migrate_ui_log"
fi

echo "== 批量回滚台账持久化 (isolated restart) =="
# Round-12 delivery: the pre-batch snapshots now live in mock_batch_undo_ledger. The gate kills
# and restarts the isolated backend against the same file DB, then requires preview/undo to still
# work, consumed batches to stay consumed and the ledger to trim to the newest 20.
undo_ledger_log="$ROOT/logs/verify-batch-undo-ledger.log"
if bash "$ROOT/scripts/verify-batch-undo-ledger.sh" > "$undo_ledger_log" 2>&1; then
  ok "回滚台账：真实重启后预览/回滚可用、消耗即删、仅留最近 20 批 (isolated)"
else
  bad "回滚台账：真实重启后预览/回滚可用、消耗即删、仅留最近 20 批 (isolated)"
  tail -40 "$undo_ledger_log"
fi

echo "== 响应序列单步故障 (isolated) =="
# Round-13 delivery: a sequence step may carry its own 超时/断连; an explicit none step answers in
# full even while the rule is faulted, a bare step inherits the rule. The gate hits a real socket
# (truncation contract), then checks persistence, validation wording, logs and the export bundle.
seq_step_fault_log="$ROOT/logs/verify-seq-step-fault.log"
if bash "$ROOT/scripts/verify-seq-step-fault.sh" > "$seq_step_fault_log" 2>&1; then
  ok "序列单步故障：覆盖/抑制/继承三态真实断连实测与落库导出往返 (isolated)"
else
  bad "序列单步故障：覆盖/抑制/继承三态真实断连实测与落库导出往返 (isolated)"
  tail -40 "$seq_step_fault_log"
fi

echo "== 应急全停候选分页 (isolated restart) =="
# Round-14 delivery: the legacy emergency-stop candidate list used to be capped at 50 per category
# with no way to see the rest. This boots an isolated backend, fakes a pre-upgrade (membership-less)
# stop by rewriting the activity detail with the H2 CLI across a real restart, then proves the
# summary exposes honest totals, the new paged endpoint covers everything past the preview without
# dupes, illegal page params are refused, post-stop edits stay excluded, confirming the full set
# restores every rule, and a fresh tracked stop needs no pages. The resident 8081/DEMO are untouched.
emergency_candidates_log="$ROOT/logs/verify-emergency-candidates.log"
if bash "$ROOT/scripts/verify-emergency-candidates.sh" > "$emergency_candidates_log" 2>&1; then
  ok "应急全停候选分页：截断标记/整表分页/越界拒绝/确认后全量恢复 (isolated restart)"
else
  bad "应急全停候选分页：截断标记/整表分页/越界拒绝/确认后全量恢复 (isolated restart)"
  tail -40 "$emergency_candidates_log"
fi

echo "== 趋势多档窗口 (isolated restart) =="
# Round-15 delivery: the hit-trend endpoint used to speak only hour (24 bars) and minute (60 bars).
# This boots an isolated backend, backdates two hit rows by 2 and 8 days with the H2 CLI across a
# real restart, then proves the hour view still honors its contract at longer windows, the new day
# view folds UTC calendar days with zero-filled bars whose sums equal the totals, 7d/30d windows
# include what shorter ones drop, drill filters follow, and illegal windows are refused with the
# three-word message. The resident 8081/DEMO are untouched.
trend_windows_log="$ROOT/logs/verify-hit-trend-windows.log"
if bash "$ROOT/scripts/verify-hit-trend-windows.sh" > "$trend_windows_log" 2>&1; then
  ok "趋势多档窗口：分钟/小时/自然日五档折叠与越界拒绝 (isolated restart)"
else
  bad "趋势多档窗口：分钟/小时/自然日五档折叠与越界拒绝 (isolated restart)"
  tail -40 "$trend_windows_log"
fi

echo "== 方法规则试推演端点 (isolated) =="
# Round-16 delivery: POST /api/projects/{id}/method-rules/evaluate answers "would this call hit
# right now, which rule, and why not" through the shared dry-run engine with no recorded log or
# agent traffic. This drives it end to end on a throwaway backend: hit fields, candidate order and
# per-rule failure reasons, NO_RULE plainness, per-environment scoping, validation 400s, the
# zero-log read-only promise, and that flipping a rule's state changes the next answer.
method_eval_log="$ROOT/logs/verify-method-rule-evaluate.log"
if bash "$ROOT/scripts/verify-method-rule-evaluate.sh" > "$method_eval_log" 2>&1; then
  ok "方法试推演端点：命中/未命中候选说明/环境隔离/越界拒绝/全程零日志 (isolated)"
else
  bad "方法试推演端点：命中/未命中候选说明/环境隔离/越界拒绝/全程零日志 (isolated)"
  tail -40 "$method_eval_log"
fi

echo "== CACHE 日志重放替代验证路径 (isolated) =="
# Round-17 delivery: POST /logs/replay learned a CACHE branch. get logs replay as a live re-read
# through the same CacheService the workbench uses (so TTL/expiry answers come from real state and
# a new log lands in the chain), set/delete/flush refuse with the key's CURRENT state + next step,
# unknown legacy targets and production environments refuse with their own codes. Drives it end to
# end on a throwaway backend, batch mix included.
cache_replay_log="$ROOT/logs/verify-cache-replay-alternative.log"
if bash "$ROOT/scripts/verify-cache-replay-alternative.sh" > "$cache_replay_log" 2>&1; then
  ok "CACHE 重放门禁：get 重读留新日志/TTL 对照/KEY_NOT_FOUND/写拒绝带现状/生产拒绝/批量混排 (isolated)"
else
  bad "CACHE 重放门禁：get 重读留新日志/TTL 对照/KEY_NOT_FOUND/写拒绝带现状/生产拒绝/批量混排 (isolated)"
  tail -40 "$cache_replay_log"
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
