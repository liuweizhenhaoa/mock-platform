#!/usr/bin/env bash
# Isolated end-to-end verification for the Batch Mock wizard.
#
# Starts a temporary H2 backend on a random loopback port, drives preview -> atomic create ->
# real /mock hit -> batch conditions/response -> rollback / root catch-all / production refusals
# over HTTP, prints PASS/FAIL counts and always removes its temporary directory. It never contacts
# or restarts the resident 8081 / 5173 services.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1, E2E_REQUIRE_JAR=0 (default requires the jar).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[batch-mock-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[batch-mock-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[batch-mock-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-batch-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="BME$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[batch-mock-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[batch-mock-e2e] FAIL: backend did not become ready" >&2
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

project_payload="$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"批量 Mock 隔离 E2E"}')"
call POST "/api/projects" "$project_payload"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[batch-mock-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[batch-mock-e2e] FAIL: project id missing: $RESP_BODY" >&2; exit 1; }

call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[batch-mock-e2e] FAIL: create dev env $HTTP_STATUS $RESP_BODY" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"prodtest","name":"prodtest","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[batch-mock-e2e] FAIL: create prodtest env $HTTP_STATUS $RESP_BODY" >&2; exit 1; }
PRODTEST_ID="$(jq -r '.id' <<<"$RESP_BODY")"
log "fixture: project=$PROJECT_ID dev=$DEV_ID prodtest=$PRODTEST_ID"

rule_count() {
  command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq 'length'
}

echo "== TC-01/02 prefix wizard: normalize, preview, idempotent atomic create, real hit =="
preview_payload="$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, method:"any",
  range:{type:"prefix", pathPrefix:"  /api/pay/  "},
  conditions:[{source:"HEADER",field:"X-Mock-Case",operator:"equals",value:"v1"}],
  response:{statusCode:200,contentType:"application/json",responseBody:"{\"code\":0,\"message\":\"ok\",\"data\":{\"batch\":true}}"},
  priority:0, enabled:true, permanent:true
}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" "$preview_payload"
check_eq "prefix preview returns 200" "$HTTP_STATUS" "200"
check_eq "prefix preview builds 1 wildcard rule" "$(jq -r '.count' <<<"$RESP_BODY")" "1"
check_eq "prefix is normalized to /api/pay/**" "$(jq -r '.rules[0].path' <<<"$RESP_BODY")" "/api/pay/**"
check_eq "default method is ANY" "$(jq -r '.rules[0].method' <<<"$RESP_BODY")" "ANY"
check_eq "default name follows prefix" "$(jq -r '.rules[0].name' <<<"$RESP_BODY")" "/api/pay 前缀 Mock"
check_eq "environmentCode echoed" "$(jq -r '.environmentCode' <<<"$RESP_BODY")" "dev"
PREVIEW_RULES="$(jq -c '.rules' <<<"$RESP_BODY")"
create_payload="$(jq -nc --argjson rules "$PREVIEW_RULES" '{rules:$rules}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$create_payload" -H 'Idempotency-Key: e2e-pay-1'
check_eq "prefix batch create returns 201" "$HTTP_STATUS" "201"
check_eq "one rule created" "$(jq -r '.count' <<<"$RESP_BODY")" "1"
check_eq "first create is not a replay" "$(jq -r '.replayed' <<<"$RESP_BODY")" "false"
PAY_RULE_ID="$(jq -r '.created[0].id' <<<"$RESP_BODY")"
check_eq "created rule persisted" "$(rule_count)" "1"
PAY_BODY="$(jq -r '.created[0].responseBody' <<<"$RESP_BODY")"
check_eq "created rule has unified response" "$PAY_BODY" '{"code":0,"message":"ok","data":{"batch":true}}'

mock_call GET "/api/pay/orders/1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1'
check_eq "wildcard rule hits with condition header" "$HTTP_STATUS" "200"
check_contains "hit response header marks HIT" "$MOCK_HEADERS" "X-Mock-Result: HIT"
check_contains "hit response echoes rule id" "$MOCK_HEADERS" "X-Mock-Rule-Id: $PAY_RULE_ID"
check_contains "hit body is the unified JSON" "$RESP_BODY" '"batch":true'

mock_call GET "/api/pay/orders/1" -H "X-Mock-Env: dev"
check_eq "missing condition header is a 404 miss" "$HTTP_STATUS" "404"
check_contains "missing condition reports CONDITIONS_MISMATCH" "$RESP_BODY" "CONDITIONS_MISMATCH"
check_contains "missing condition returns matched false" "$RESP_BODY" '"matched":false'

mock_call GET "/api/pay/orders/1" -H 'X-Mock-Case: v1'
check_eq "missing X-Mock-Env is refused" "$HTTP_STATUS" "400"
check_contains "missing env explains MISSING_ENV" "$RESP_BODY" "MISSING_ENV"

mock_call GET "/orders/1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1'
check_eq "path outside prefix is 404 NO_RULE" "$HTTP_STATUS" "404"
check_contains "outside prefix reports NO_RULE" "$RESP_BODY" "NO_RULE"

call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" "$preview_payload"
check_eq "repeat preview still 200" "$HTTP_STATUS" "200"
check_eq "repeat preview reports existing conflict" "$(jq -r '.conflicts[0].reason // ""' <<<"$RESP_BODY")" "existing"
check_eq "repeat preview reports overlap" "$(jq -r '.overlaps | length' <<<"$RESP_BODY")" "1"

call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$create_payload"
check_eq "duplicate batch create is refused with 409" "$HTTP_STATUS" "409"
check_contains "409 explains nothing was written" "$RESP_BODY" "未写入任何规则"
check_eq "refused duplicate leaves rule count unchanged" "$(rule_count)" "1"

call POST "/api/projects/$PROJECT_ID/http-rules/batch?force=true" "$(jq -nc --argjson rules "$PREVIEW_RULES" '{rules:$rules}')"
check_eq "explicit force creates a duplicate copy" "$HTTP_STATUS" "201"
check_eq "force added one copy" "$(rule_count)" "2"
force_copy_id="$(jq -r '.created[0].id' <<<"$RESP_BODY")"
check_eq "force did not overwrite the original rule" \
  "$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -r --argjson id "$PAY_RULE_ID" '.[] | select(.id==$id) | .responseBody')" \
  "$PAY_BODY"
# Keep only the original for later condition/response checks.
command curl -sS -X DELETE "$BASE/api/http-rules/$force_copy_id" >/dev/null
check_eq "cleanup duplicate leaves original" "$(rule_count)" "1"

echo "== Idempotent replay and key reuse =="
idem_preview_payload="$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, method:"GET", range:{type:"prefix", pathPrefix:"/api/idem"},
  priority:0, enabled:true, permanent:true
}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" "$idem_preview_payload"
idem_rules="$(jq -c '.rules' <<<"$RESP_BODY")"
idem_create="$(jq -nc --argjson rules "$idem_rules" '{rules:$rules}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$idem_create" -H 'Idempotency-Key: e2e-idem-1'
check_eq "first idempotent create 201" "$HTTP_STATUS" "201"
idem_rule_id="$(jq -r '.created[0].id' <<<"$RESP_BODY")"
count_after_idem="$(rule_count)"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$idem_create" -H 'Idempotency-Key: e2e-idem-1'
check_eq "idempotent replay returns 201" "$HTTP_STATUS" "201"
check_eq "replay flag is true" "$(jq -r '.replayed' <<<"$RESP_BODY")" "true"
check_eq "replay returns same rule id" "$(jq -r '.created[0].id' <<<"$RESP_BODY")" "$idem_rule_id"
check_eq "replay creates no extra rule" "$(rule_count)" "$count_after_idem"
changed_idem="$(jq -nc --argjson rules "$idem_rules" '{rules:($rules | map(.name = .name + " 改名"))}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$changed_idem" -H 'Idempotency-Key: e2e-idem-1'
check_eq "same idempotency key with different payload is rejected" "$HTTP_STATUS" "400"
check_contains "key reuse explains the mismatch" "$RESP_BODY" "幂等键"

echo "== TC-03 interface list preview/create, dedupe, draft stays silent =="
iface_payload="$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, method:"GET",
  range:{type:"interfaces", interfaces:[
    {method:"GET", path:"/api/orders/{id}", name:"查询订单", statusCode:201, responseBody:"{\"orderId\":42}"},
    {method:"get", path:"/api/orders/{id}", name:"重复接口", responseBody:"{\"dup\":true}"},
    {method:"POST", path:"/api/refund", name:"退款", statusCode:202, responseBody:"{\"refunded\":true}"}
  ]},
  conditions:[{source:"HEADER",field:"X-Mock-Case",operator:"equals",value:"iface"}],
  priority:10, enabled:true, permanent:true
}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" "$iface_payload"
check_eq "interface preview 200" "$HTTP_STATUS" "200"
check_eq "duplicate interface deduped to 2 rules" "$(jq -r '.count' <<<"$RESP_BODY")" "2"
check_contains "dedupe warning present" "$RESP_BODY" "去重 1 个重复接口"
check_eq "per-interface status/body preserved (201)" "$(jq -r '.rules[0].statusCode' <<<"$RESP_BODY")" "201"
check_eq "per-interface body preserved" "$(jq -r '.rules[0].responseBody' <<<"$RESP_BODY")" '{"orderId":42}'
check_eq "per-interface method/path normalized" "$(jq -r '.rules[1].method + " " + .rules[1].path' <<<"$RESP_BODY")" "POST /api/refund"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$(jq -nc --argjson rules "$(jq -c '.rules' <<<"$RESP_BODY")" '{rules:$rules}')" -H 'Idempotency-Key: e2e-iface-1'
check_eq "interface batch create 201" "$HTTP_STATUS" "201"
ORDER_RULE_ID="$(jq -r '.created[0].id' <<<"$RESP_BODY")"
REFUND_RULE_ID="$(jq -r '.created[1].id' <<<"$RESP_BODY")"
mock_call GET "/api/orders/42" -H "X-Mock-Env: dev" -H 'X-Mock-Case: iface'
check_eq "exact template interface hits" "$HTTP_STATUS" "201"
check_eq "exact interface returns its response" "$RESP_BODY" '{"orderId":42}'
mock_call POST "/api/refund" -H "X-Mock-Env: dev" -H 'X-Mock-Case: iface' -H 'Content-Type: application/json' -d '{}'
check_eq "exact POST interface hits (202)" "$HTTP_STATUS" "202"
check_contains "exact POST returns its response" "$RESP_BODY" '"refunded":true'
mock_call GET "/api/orders/42" -H "X-Mock-Env: dev"
check_eq "interface rule without condition 404" "$HTTP_STATUS" "404"
check_contains "condition miss reason" "$RESP_BODY" "CONDITIONS_MISMATCH"

draft_payload="$(jq -nc --argjson env "$DEV_ID" '{
  environmentId:$env, method:"GET", range:{type:"prefix", pathPrefix:"/api/draft"},
  priority:0, enabled:false, permanent:true
}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" "$draft_payload"
check_eq "draft preview 200" "$HTTP_STATUS" "200"
check_eq "draft preview marks enabled false" "$(jq -r '.rules[0].enabled' <<<"$RESP_BODY")" "false"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" "$(jq -nc --argjson rules "$(jq -c '.rules' <<<"$RESP_BODY")" '{rules:$rules}')"
check_eq "draft batch create 201" "$HTTP_STATUS" "201"
DRAFT_RULE_ID="$(jq -r '.created[0].id' <<<"$RESP_BODY")"
mock_call GET "/api/draft/anything" -H "X-Mock-Env: dev"
check_eq "draft rule does not answer traffic" "$HTTP_STATUS" "404"
check_contains "draft miss is NO_RULE" "$RESP_BODY" "NO_RULE"

echo "== Root catch-all / broad prefix / invalid prefix =="
count_before_root="$(rule_count)"
for bad_path in '/**' '/*' '/{id}' '/'; do
  call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" \
    "$(jq -nc --argjson env "$DEV_ID" --arg p "$bad_path" '{environmentId:$env, range:{type:"prefix", pathPrefix:$p}}')"
  check_eq "preview rejects root catch-all $bad_path" "$HTTP_STATUS" "400"
  check_contains "root $bad_path explains the rewrite hint" "$RESP_BODY" "不支持根级通配"
  check_contains "root $bad_path suggests /api/**" "$RESP_BODY" "/api/**"
done
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" \
  "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env, range:{type:"prefix", pathPrefix:"/api"}}')"
check_eq "single-segment prefix allowed" "$HTTP_STATUS" "200"
check_contains "single-segment prefix warns broad" "$RESP_BODY" "比较宽"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" \
  "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env, range:{type:"prefix", pathPrefix:"/api?x=1"}}')"
check_eq "prefix with query rejected" "$HTTP_STATUS" "400"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" \
  "$(jq -nc --argjson env "$DEV_ID" '{environmentId:$env, range:{type:"prefix", pathPrefix:"/api/{id}"}}')"
check_eq "prefix with placeholder rejected" "$HTTP_STATUS" "400"
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$DEV_ID" '{name:"root direct",path:"/**",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{}",environmentId:$env,permanent:true,enabled:true}')"
check_eq "single rule create also rejects /**" "$HTTP_STATUS" "400"
check_contains "single rule root explains the hint" "$RESP_BODY" "不支持根级通配"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" \
  "$(jq -nc --argjson env "$DEV_ID" '{rules:[{name:"batch root",path:"/**",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{}",environmentId:$env,permanent:true,enabled:true}]}')"
check_eq "batch create rejects root rule" "$HTTP_STATUS" "400"
check_eq "root rejections wrote nothing" "$(rule_count)" "$count_before_root"

echo "== Batch conditions: dry-run shadow, AND append, real traffic =="
# Precise rule seeded so the broad /api/pay/** is shadowed in the dry-run warning.
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$DEV_ID" '{name:"pay exact shadow",path:"/api/pay/exact",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"exact\":\"shadow\"}",environmentId:$env,priority:0,permanent:true,enabled:true}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || bad "seed shadow rule failed: $HTTP_STATUS $RESP_BODY"
SHADOW_RULE_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

cond_dry="$(jq -nc --argjson ids "[$PAY_RULE_ID,$ORDER_RULE_ID]" '{ruleIds:$ids, dryRun:true, conditions:[{source:"HEADER",field:"X-Tenant",operator:"equals",value:"t1"}]}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" "$cond_dry"
check_eq "conditions dry-run 200" "$HTTP_STATUS" "200"
check_eq "dry-run reports affected 2" "$(jq -r '.affected' <<<"$RESP_BODY")" "2"
check_eq "dry-run flag true" "$(jq -r '.dryRun' <<<"$RESP_BODY")" "true"
check_ge "dry-run warns shadowed rules" "$(jq -r '.shadowed | length' <<<"$RESP_BODY")" "1"
check_contains "shadowed rule names the precise shadow" "$RESP_BODY" "/api/pay/exact"
mock_call GET "/api/pay/orders/9" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1'
check_eq "dry-run did not change traffic" "$HTTP_STATUS" "200"

cond_commit="$(jq -nc --argjson ids "[$PAY_RULE_ID]" '{ruleIds:$ids, conditions:[{source:"HEADER",field:"X-Tenant",operator:"equals",value:"t1"}], idempotencyKey:"e2e-cond-1"}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" "$cond_commit"
check_eq "conditions commit 200" "$HTTP_STATUS" "200"
check_eq "conditions commit affected 1" "$(jq -r '.affected' <<<"$RESP_BODY")" "1"
stored_conditions="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$PAY_RULE_ID" '.[] | select(.id==$id) | .matchConditions')"
check_contains "new condition appended to stored rule" "$stored_conditions" "X-Tenant"
check_contains "original condition preserved (AND)" "$stored_conditions" "X-Mock-Case"
mock_call GET "/api/pay/orders/9" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1'
check_eq "old header alone now misses" "$HTTP_STATUS" "404"
mock_call GET "/api/pay/orders/9" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "both headers (AND) hit" "$HTTP_STATUS" "200"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" "$cond_commit"
check_eq "conditions idempotent replay" "$(jq -r '.replayed' <<<"$RESP_BODY")" "true"
check_eq "replayed conditions still affected 1" "$(jq -r '.affected' <<<"$RESP_BODY")" "1"

# Second append: QUERY condition ANDed with the two existing header conditions.
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" \
  "$(jq -nc --argjson ids "[$PAY_RULE_ID]" '{ruleIds:$ids, conditions:[{source:"QUERY",field:"tenant",operator:"equals",value:"t1"}]}')"
check_eq "second conditions append 200" "$HTTP_STATUS" "200"
stored_conditions2="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$PAY_RULE_ID" '.[] | select(.id==$id) | .matchConditions | if type=="string" then fromjson else . end')"
check_eq "stored conditions grow to 3" "$(jq 'length' <<<"$stored_conditions2")" "3"
mock_call GET "/api/pay/orders/9" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "missing appended query condition misses" "$HTTP_STATUS" "404"
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "all three ANDed conditions hit" "$HTTP_STATUS" "200"

invalid_cond_before="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$PAY_RULE_ID" '.[] | select(.id==$id) | .matchConditions')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" \
  "$(jq -nc --argjson ids "[$PAY_RULE_ID]" '{ruleIds:$ids, conditions:[{source:"IP",field:"1.2.3.4",operator:"equals",value:"x"}]}')"
check_eq "unsupported IP condition rejected" "$HTTP_STATUS" "400"
check_eq "invalid condition changed nothing" \
  "$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$PAY_RULE_ID" '.[] | select(.id==$id) | .matchConditions')" \
  "$invalid_cond_before"

echo "== Batch response: mixed warning, overwrite, conditions intact, replay =="
resp_dry="$(jq -nc --argjson ids "[$PAY_RULE_ID,$ORDER_RULE_ID]" '{ruleIds:$ids, statusCode:503, contentType:"application/json", responseBody:"{\"down\":true}", dryRun:true}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" "$resp_dry"
check_eq "response dry-run 200" "$HTTP_STATUS" "200"
check_eq "response dry-run affected 2" "$(jq -r '.affected' <<<"$RESP_BODY")" "2"
check_eq "response dry-run flags mixed responses" "$(jq -r '.mixedResponses' <<<"$RESP_BODY")" "true"
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "response dry-run did not change traffic" "$HTTP_STATUS" "200"

resp_commit="$(jq -nc --argjson ids "[$PAY_RULE_ID,$ORDER_RULE_ID]" '{ruleIds:$ids, statusCode:503, contentType:"application/json", responseBody:"{\"down\":true}", delayMs:5, idempotencyKey:"e2e-resp-1"}')"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" "$resp_commit"
check_eq "response commit 200" "$HTTP_STATUS" "200"
check_eq "response commit affected 2" "$(jq -r '.affected' <<<"$RESP_BODY")" "2"
check_eq "response commit still reports mixed" "$(jq -r '.mixedResponses' <<<"$RESP_BODY")" "true"
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "overwritten wildcard returns 503" "$HTTP_STATUS" "503"
check_eq "overwritten response body applied" "$RESP_BODY" '{"down":true}'
check_contains "overwritten delay applied" "$MOCK_HEADERS" "X-Mock-Delay-Ms: 5"
mock_call GET "/api/orders/42" -H "X-Mock-Env: dev" -H 'X-Mock-Case: iface'
check_eq "exact interface response also overwritten" "$HTTP_STATUS" "503"
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev"
check_eq "conditions untouched by response overwrite" "$HTTP_STATUS" "404"
check_contains "conditions still enforce mismatch reason" "$RESP_BODY" "CONDITIONS_MISMATCH"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" "$resp_commit"
check_eq "response idempotent replay" "$(jq -r '.replayed' <<<"$RESP_BODY")" "true"
check_eq "response replay affected 2" "$(jq -r '.affected' <<<"$RESP_BODY")" "2"

call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
  "$(jq -nc --argjson ids "[$PAY_RULE_ID]" '{ruleIds:$ids, statusCode:500, contentType:"application/json", responseBody:"{bad-json"}')"
check_eq "invalid JSON response rejected" "$HTTP_STATUS" "400"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
  "$(jq -nc --argjson ids "[$PAY_RULE_ID]" '{ruleIds:$ids, statusCode:999, contentType:"application/json", responseBody:"{}"}')"
check_eq "out-of-range status rejected" "$HTTP_STATUS" "400"
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "invalid response updates left previous response intact" "$HTTP_STATUS" "503"

echo "== Atomic rollback: one bad/duplicate rule leaves nothing behind =="
count_before_rollback="$(rule_count)"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" \
  "$(jq -nc --argjson env "$DEV_ID" '{rules:[
    {name:"rollback first valid",path:"/api/rollback-a",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"ok\":true}",environmentId:$env,permanent:true,enabled:true},
    {name:"rollback second invalid",path:"/api/rollback-b",method:"TRACE",statusCode:200,contentType:"application/json",responseBody:"{\"ok\":true}",environmentId:$env,permanent:true,enabled:true}
  ]}')"
check_eq "invalid second rule rejects whole batch" "$HTTP_STATUS" "400"
check_contains "invalid method message is readable" "$RESP_BODY" "Unsupported HTTP method"
check_eq "valid first rule rolled back (count unchanged)" "$(rule_count)" "$count_before_rollback"
mock_call GET "/api/rollback-a" -H "X-Mock-Env: dev"
check_eq "rolled-back path serves nothing" "$HTTP_STATUS" "404"

call POST "/api/projects/$PROJECT_ID/http-rules/batch" \
  "$(jq -nc --argjson env "$DEV_ID" '{rules:[
    {name:"internal dup",path:"/api/dup-in-batch",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"ok\":true}",environmentId:$env,permanent:true,enabled:true},
    {name:"internal dup 2",path:"/api/dup-in-batch",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"ok\":true}",environmentId:$env,permanent:true,enabled:true}
  ]}')"
check_eq "batch-internal duplicate rejected 409" "$HTTP_STATUS" "409"
check_contains "batch duplicate names the reason" "$RESP_BODY" "batch-duplicate"
check_eq "batch duplicate wrote nothing" "$(rule_count)" "$count_before_rollback"

echo "== TC-10 production environment denies preview/create/update =="
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$PRODTEST_ID" '{name:"prod later rule",path:"/api/prod-later",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"prod\":false}",environmentId:$env,permanent:true,enabled:true}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || bad "seed prodtest rule failed: $HTTP_STATUS $RESP_BODY"
PROD_LATER_RULE_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
call PUT "/api/environments/$PRODTEST_ID" '{"name":"prodtest","description":"flip to production","production":true}'
check_eq "environment flipped to production" "$(jq -r '.production' <<<"$RESP_BODY")" "true"
count_before_prod="$(rule_count)"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/preview" \
  "$(jq -nc --argjson env "$PRODTEST_ID" '{environmentId:$env, range:{type:"prefix", pathPrefix:"/api/prod"}, enabled:true}')"
check_eq "prod preview rejected" "$HTTP_STATUS" "400"
check_contains "prod preview explains why" "$RESP_BODY" "生产环境禁止"
call POST "/api/projects/$PROJECT_ID/http-rules/batch" \
  "$(jq -nc --argjson env "$PRODTEST_ID" '{rules:[{name:"prod batch",path:"/api/prod-batch",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{}",environmentId:$env,permanent:true,enabled:false}]}')"
check_eq "prod batch create rejected (even disabled)" "$HTTP_STATUS" "400"
check_contains "prod create explains why" "$RESP_BODY" "生产环境禁止"
check_eq "prod create wrote nothing" "$(rule_count)" "$count_before_prod"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" \
  "$(jq -nc --argjson ids "[$PROD_LATER_RULE_ID]" '{ruleIds:$ids, dryRun:true, conditions:[{source:"HEADER",field:"X-A",operator:"equals",value:"1"}]}')"
check_eq "prod batch conditions rejected (dry-run)" "$HTTP_STATUS" "400"
check_contains "prod conditions explains why" "$RESP_BODY" "生产环境禁止"
call POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
  "$(jq -nc --argjson ids "[$PROD_LATER_RULE_ID]" '{ruleIds:$ids, dryRun:true, statusCode:503, contentType:"application/json", responseBody:"{\"down\":true}"}')"
check_eq "prod batch response rejected (dry-run)" "$HTTP_STATUS" "400"
check_contains "prod response explains why" "$RESP_BODY" "生产环境禁止"
prod_stored="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq -c --argjson id "$PROD_LATER_RULE_ID" '.[] | select(.id==$id) | {statusCode,responseBody,matchConditions}')"
check_eq "prod rule untouched after refused updates" "$prod_stored" '{"statusCode":200,"responseBody":"{\"prod\":false}","matchConditions":null}'

echo "== Exact exception path beats the wildcard =="
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "$(jq -nc --argjson env "$DEV_ID" '{name:"pay settlements exact",path:"/api/pay/settlements",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"exact\":\"settlements\"}",environmentId:$env,priority:0,permanent:true,enabled:true}')"
check_eq "exact exception rule created" "$HTTP_STATUS" "201"
mock_call GET "/api/pay/settlements" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "exact exception wins over wildcard" "$HTTP_STATUS" "200"
check_eq "exact exception body served" "$RESP_BODY" '{"exact":"settlements"}'
mock_call GET "/api/pay/orders/9?tenant=t1" -H "X-Mock-Env: dev" -H 'X-Mock-Case: v1' -H 'X-Tenant: t1'
check_eq "sibling path still uses wildcard response" "$HTTP_STATUS" "503"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
