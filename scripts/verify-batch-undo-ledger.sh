#!/usr/bin/env bash
# Batch-undo ledger persistence verification (backlog #9, R12).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 FILE db, applies batch 改响应 /
# 加条件, then KILLS the process and restarts it against the same file — the rollback must still
# be previewable and executable afterwards, consumed batches must stay consumed, and the ledger
# must keep only the newest 20 batches. The resident 8081 instance and DEMO data are never touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[undo-ledger] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { log "FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { log "FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-undo-ledger.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="ULG$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[undo-ledger] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

start_backend() {
  env -u SPRING_PROFILES_ACTIVE \
    MOCK_AUTH_ENABLED=false \
    MOCK_LOG_CLEANUP_ENABLED=false \
    SERVER_ADDRESS=127.0.0.1 \
    java -jar "$JAR" \
      --server.port="$PORT" \
      --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
      >>"$TMP_DIR/backend.log" 2>&1 &
  BACKEND_PID=$!
  local ready=0
  for _ in $(seq 1 240); do
    if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
    if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
    sleep 0.5
  done
  [[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; return 1; }
}

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

log "starting isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"
start_backend || { log "FAIL: backend did not become ready" >&2; exit 1; }

echo "== Fixture: project, two rules (one with a timeout fault) =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"台账持久化验证\",\"description\":\"undo ledger\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"undo a\",\"path\":\"/api/undo-a\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"a\\\":1}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true,\"faultInjection\":{\"mode\":\"timeout\",\"holdMs\":2000}}"
check_code "create rule a with fault" "$HTTP_STATUS" 200 201
R1_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"undo b\",\"path\":\"/api/undo-b\",\"method\":\"GET\",\"statusCode\":201,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"b\\\":2}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create rule b" "$HTTP_STATUS" 200 201
R2_ID="$(echo "$RESP_BODY" | jq -r '.id')"

echo "== Apply two batches (response + conditions), keep their undoBatchIds =="
api POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
  "{\"ruleIds\":[$R1_ID,$R2_ID],\"statusCode\":503,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"down\\\":true}\",\"faultInjection\":{\"mode\":\"reset\"}}"
check_code "response batch applied" "$HTTP_STATUS" 200
BATCH1="$(echo "$RESP_BODY" | jq -r '.undoBatchId')"
check_eq "response batch has undoBatchId" "$( [[ -n "$BATCH1" && "$BATCH1" != null ]] && echo yes || echo no )" "yes"
api POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
  "{\"ruleIds\":[$R2_ID],\"statusCode\":418,\"contentType\":\"application/json\",\"responseBody\":\"{}\",\"dryRun\":true}"
check_eq "dryRun produces no undo batch" "$(echo "$RESP_BODY" | jq -r '.undoBatchId == null')" "true"
api POST "/api/projects/$PROJECT_ID/http-rules/batch/conditions" \
  "{\"ruleIds\":[$R1_ID,$R2_ID],\"conditions\":[{\"source\":\"HEADER\",\"field\":\"X-Case\",\"operator\":\"equals\",\"value\":\"v1\"}]}"
check_code "conditions batch applied" "$HTTP_STATUS" 200
BATCH2="$(echo "$RESP_BODY" | jq -r '.undoBatchId')"
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "rules now answer 503" "$(echo "$RESP_BODY" | jq -r --argjson id "$R1_ID" '.[] | select(.id==$id) | .statusCode')" "503"

echo "== Restart the process against the same file DB (the whole point of this round) =="
kill "$BACKEND_PID" >/dev/null 2>&1 || true
wait "$BACKEND_PID" >/dev/null 2>&1 || true
BACKEND_PID=""
start_backend || { log "FAIL: backend did not come back after restart" >&2; exit 1; }
log "backend restarted on $BASE with the same ledger table"

api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo/preview" "{\"batchId\":\"$BATCH1\"}"
check_code "preview after restart works" "$HTTP_STATUS" 200
check_eq "preview scope" "$(echo "$RESP_BODY" | jq -r '.scope')" "RESPONSE"
check_eq "preview restorable count" "$(echo "$RESP_BODY" | jq -r '.restorable')" "2"
check_eq "preview keeps pre-batch summary" "$(echo "$RESP_BODY" | jq -r '.rows[0].beforeSummary | test("200")')" "true"

api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"$BATCH1\"}"
check_code "undo after restart works" "$HTTP_STATUS" 200
check_eq "undo affected" "$(echo "$RESP_BODY" | jq -r '.affected')" "2"
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "status restored" "$(echo "$RESP_BODY" | jq -r --argjson id "$R1_ID" '.[] | select(.id==$id) | .statusCode')" "200"
check_eq "fault round-trips through the ledger payload" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$R1_ID" '.[] | select(.id==$id) | .faultInjection.mode')" "timeout"

api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"$BATCH1\"}"
check_code "consumed batch stays consumed across restart" "$HTTP_STATUS" 400
check_eq "refusal wording" "$(echo "$RESP_BODY" | jq -r '.message | test("回滚批次不存在或已过期")')" "true"

api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"$BATCH2\"}"
check_code "second batch still undoable after restart" "$HTTP_STATUS" 200
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
# matchConditions on the rule entity serializes as a JSON string, not an array.
check_eq "conditions rolled back to none" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$R1_ID" \
    '.[] | select(.id==$id) | ((.matchConditions // "[]") | if type=="string" then fromjson else . end | length)')" "0"
# Both batches are now undone (status + conditions), so the restored rule must serve again.
hit_code="$(command curl -sS -o /dev/null -w '%{http_code}' --max-time 3 -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/api/undo-b")"
check_eq "restored rule serves again" "$hit_code" "201"

echo "== Ledger trims to the newest 20 batches (oldest evicted, newest usable) =="
BATCH_IDS=()
for i in $(seq 0 22); do
  api POST "/api/projects/$PROJECT_ID/http-rules/batch/response" \
    "{\"ruleIds\":[$R2_ID],\"statusCode\":$((400 + i)),\"contentType\":\"application/json\",\"responseBody\":\"{\\\"round\\\":$i}\"}"
  BATCH_IDS+=("$(echo "$RESP_BODY" | jq -r '.undoBatchId')")
done
api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"${BATCH_IDS[0]}\"}"
check_code "oldest evicted batch refused" "$HTTP_STATUS" 400
api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"${BATCH_IDS[2]}\"}"
check_code "third-oldest evicted too" "$HTTP_STATUS" 400
api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo/preview" "{\"batchId\":\"${BATCH_IDS[3]}\"}"
check_code "first kept batch still previewable" "$HTTP_STATUS" 200
api POST "/api/projects/$PROJECT_ID/http-rules/batch/undo" "{\"batchId\":\"${BATCH_IDS[22]}\"}"
check_code "newest batch undoable" "$HTTP_STATUS" 200
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "newest undo restores the previous round" \
  "$(echo "$RESP_BODY" | jq -r --argjson id "$R2_ID" '.[] | select(.id==$id) | .statusCode')" "421"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
