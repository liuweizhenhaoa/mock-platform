#!/usr/bin/env bash
# Isolated end-to-end verification for the OpenAPI contract sync (backlog #1 / R20).
#
# Starts a temporary H2 backend on a random loopback port, then drives the whole
# 「覆盖率 → 一键同步」flow over HTTP: create missing rules, idempotent re-sync, drift kept in
# pendingReview until updateChanged is opted in, document-extra rules disabled (never deleted),
# and the guard rails (no action selected, empty/broken document, production environment,
# environment of another project). Real /mock traffic proves the synced rules serve responses.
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

log() { printf '[contract-sync-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[contract-sync-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[contract-sync-e2e] FAIL: missing $JAR; build it first" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-contract-sync.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="CSY$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[contract-sync-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[contract-sync-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

# ------------------------------------------------------------------ documents
cat > "$TMP_DIR/v1.json" <<'JSON'
{"openapi":"3.0.0","paths":{
  "/api/ping":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"pong":true}}}}}}},
  "/api/orders/{id}":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"orderId":7}}}}}}}
}}
JSON
cat > "$TMP_DIR/v2.json" <<'JSON'
{"openapi":"3.0.0","paths":{
  "/api/ping":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"pong":"v2"}}}}}}},
  "/api/orders/{id}":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"orderId":7}}}}}}},
  "/api/health":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"healthy":true}}}}}}}
}}
JSON
echo '{"openapi":"3.0.0","paths":{' > "$TMP_DIR/broken.json"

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
sync_call() { # sync_call <doc-path> <env-id> <createMissing> <updateChanged> <disableExtra>
  local doc="$1" env="$2" cm="$3" uc="$4" de="$5"
  local out
  out="$(command curl -sS -X POST "$BASE/api/projects/$PROJECT_ID/http-rules/contract/sync" \
    -F "file=@$doc;type=application/json" \
    -F "environmentId=$env" \
    -F "createMissing=$cm" -F "updateChanged=$uc" -F "disableExtra=$de" -w $'\n%{http_code}')" \
    || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}
mock_call() { # mock_call <path> -> echoes body, sets HTTP_STATUS
  local path="$1"
  local out
  out="$(command curl -sS "$BASE/mock/$PROJECT_CODE$path" -H "X-Mock-Env: $ENV_CODE" -w $'\n%{http_code}')" \
    || { HTTP_STATUS="000"; echo ""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  printf '%s' "${out%$'\n'*}"
}

# ------------------------------------------------------------------ seed
call POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"contract sync gate\",\"description\":\"throwaway\"}"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[contract-sync-e2e] FAIL: project create got $HTTP_STATUS ${RESP_BODY:0:200}" >&2
  exit 1
fi
PROJECT_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call GET "/api/projects/$PROJECT_ID/environments" ""
ENV_ID="$(printf '%s' "$RESP_BODY" | jq -r '.[0].id')"
ENV_CODE="$(printf '%s' "$RESP_BODY" | jq -r '.[0].code')"
log "project=$PROJECT_ID env=$ENV_ID/$ENV_CODE"

# ------------------------------------------------------------------ 1) create missing
sync_call "$TMP_DIR/v1.json" "$ENV_ID" true false false
check_eq "首次同步补齐缺失返回 200" "$HTTP_STATUS" "200"
check_eq "created=2（两条文档操作各建一条规则）" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.created')" "2"
check_eq "covered=0" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.covered')" "0"
call GET "/api/projects/$PROJECT_ID/http-rules?environment=$ENV_CODE" ""
RULE_COUNT="$(printf '%s' "$RESP_BODY" | jq -r 'length')"
check_eq "规则表出现两条同步出的规则" "$RULE_COUNT" "2"
PING_RULE_ID="$(printf '%s' "$RESP_BODY" | jq -r '.[] | select(.path=="/api/ping") | .id')"
BODY="$(mock_call /api/ping)"
check_eq "同步出的规则真实可命中（200）" "$HTTP_STATUS" "200"
check_contains "命中响应带文档示例 pong" "$BODY" "pong"

# ------------------------------------------------------------------ 2) idempotent re-sync
sync_call "$TMP_DIR/v1.json" "$ENV_ID" true false false
check_eq "重跑同一文档 created=0" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.created')" "0"
check_eq "重跑同一文档 covered=2" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.covered')" "2"

# ------------------------------------------------------------------ 3) drift needs opt-in
sync_call "$TMP_DIR/v2.json" "$ENV_ID" true false false
check_eq "v2 补缺失 created=1（新增 /api/health）" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.created')" "1"
check_eq "未勾选覆盖时 updated=0" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.updated')" "0"
check_eq "漂移进待人工复核 1 条" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.pendingReview')" "1"
check_eq "复核条目类型为 drift" "$(printf '%s' "$RESP_BODY" | jq -r '.pendingReview[0].type')" "drift"
BODY="$(mock_call /api/ping)"
check_contains "漂移未覆盖前旧响应仍在服务（pong true）" "$BODY" "true"

sync_call "$TMP_DIR/v2.json" "$ENV_ID" true true false
check_eq "勾选覆盖后 updated=1" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.updated')" "1"
check_eq "覆盖条目指回同一条规则" "$(printf '%s' "$RESP_BODY" | jq -r '.updated[0].ruleId')" "$PING_RULE_ID"
BODY="$(mock_call /api/ping)"
check_contains "覆盖后 /api/ping 服务新示例 v2" "$BODY" "v2"

# ------------------------------------------------------------------ 4) extras are disabled, never deleted
call POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"临时规则-同步门禁\",\"path\":\"/api/tmp\",\"method\":\"ANY\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"temp\\\":true}\",\"priority\":20,\"enabled\":true,\"environmentId\":$ENV_ID,\"permanent\":true}"
check_eq "预置一条文档外规则成功" "$HTTP_STATUS" "201"
TMP_RULE_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
sync_call "$TMP_DIR/v2.json" "$ENV_ID" false false true
check_eq "停用文档外规则 disabled=1" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.disabled')" "1"
check_eq "停用条目正是那条临时规则" "$(printf '%s' "$RESP_BODY" | jq -r '.disabled[0].ruleId')" "$TMP_RULE_ID"
call GET "/api/projects/$PROJECT_ID/http-rules" ""
check_eq "临时规则只是停用并未删除（仍在列表）" \
  "$(printf '%s' "$RESP_BODY" | jq -r --argjson id "$TMP_RULE_ID" '[.[] | select(.id==$id)] | length')" "1"
check_eq "临时规则 enabled=false" \
  "$(printf '%s' "$RESP_BODY" | jq -r --argjson id "$TMP_RULE_ID" '[.[] | select(.id==$id)][0].enabled')" "false"
sync_call "$TMP_DIR/v2.json" "$ENV_ID" false false true
check_eq "再同步一次不重复停用（disabled=0）" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.disabled')" "0"
check_eq "文档内操作不受停用影响（covered 仍 3）" "$(printf '%s' "$RESP_BODY" | jq -r '.summary.covered')" "3"

# ------------------------------------------------------------------ 5) guard rails
sync_call "$TMP_DIR/v2.json" "$ENV_ID" false false false
check_eq "三个动作都没勾 → 400" "$HTTP_STATUS" "400"
check_eq "错误码是导入校验失败" "$(printf '%s' "$RESP_BODY" | jq -r '.code')" "IMPORT_VALIDATION_FAILED"
sync_call "$TMP_DIR/broken.json" "$ENV_ID" true false false
check_eq "残缺文档被拒（400）" "$HTTP_STATUS" "400"
call POST /api/projects "{\"code\":\"CSPROD$PROJECT_CODE\",\"name\":\"prod twin\",\"description\":\"throwaway\"}"
OTHER_PROJECT_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
call POST "/api/projects/$OTHER_PROJECT_ID/environments" '{"code":"prod","name":"prod env"}'
check_eq "twin 项目建 prod 环境成功" "$HTTP_STATUS" "201"
TWIN_PROD_ENV_ID="$(printf '%s' "$RESP_BODY" | jq -r '.id')"
sync_doc="$TMP_DIR/v1.json"
OUT="$(command curl -sS -X POST "$BASE/api/projects/$OTHER_PROJECT_ID/http-rules/contract/sync" \
  -F "file=@$sync_doc;type=application/json" -F "environmentId=$TWIN_PROD_ENV_ID" \
  -F "createMissing=true" -w $'\n%{http_code}')"
TWIN_STATUS="${OUT##*$'\n'}"
TWIN_BODY="${OUT%$'\n'*}"
check_eq "生产环境直接 400" "$TWIN_STATUS" "400"
check_contains "生产环境拒绝理由点名生产" "$TWIN_BODY" "生产"
# environment belongs to another project
sync_call "$TMP_DIR/v1.json" "$TWIN_PROD_ENV_ID" true false false
check_eq "跨项目环境被拒（400）" "$HTTP_STATUS" "400"

echo
log "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
