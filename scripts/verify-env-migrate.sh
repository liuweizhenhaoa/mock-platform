#!/usr/bin/env bash
# Environment one-click migration verification (backlog #8, R10a).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file DB, so the resident 8081
# instance and DEMO data are never touched.
# Covers: dryRun preview (default), executed move of hand-made HTTP + method rules, serving under
# the new environment code, shadow-conflict report against an existing target, production/self
# refusal, idempotent rerun and the ENV_MIGRATED activity record.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[env-migrate] %s\n' "$*"; }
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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-env-migrate.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="EMG$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[env-migrate] kept temporary directory: %s\n' "$TMP_DIR"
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
  log "FAIL: backend did not become ready" >&2
  exit 1
fi

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

echo "== Fixture: project, default env, one HTTP + one METHOD hand rule =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"Migration verification\",\"description\":\"env migrate\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(echo "$RESP_BODY" | jq -r '.id')"

api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"
check_eq "default env discovered" "$( [[ -n "$DEFAULT_ENV_ID" && "$DEFAULT_ENV_ID" != null ]] && echo yes || echo no )" "yes"

api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"mig-http\",\"path\":\"/mig/hello\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"mig\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create hand HTTP rule" "$HTTP_STATUS" 200 201

api POST "/api/projects/$PROJECT_ID/method-rules" \
  "{\"className\":\"com.example.MigProbe\",\"methodName\":\"run\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"ok\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create hand METHOD rule" "$HTTP_STATUS" 200 201

echo "== dryRun is the default: preview lists the move without touching anything =="
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"mignew"}'
check_code "preview returns 200" "$HTTP_STATUS" 200
check_eq "preview dryRun flag" "$(echo "$RESP_BODY" | jq -r '.dryRun')" "true"
check_eq "preview lists 1 HTTP" "$(echo "$RESP_BODY" | jq -r '.migratedHttp')" "1"
check_eq "preview lists 1 METHOD" "$(echo "$RESP_BODY" | jq -r '.migratedMethod')" "1"
check_eq "preview excludes nothing extra" "$(echo "$RESP_BODY" | jq -r '.excluded | keys | length')" "3"
api GET "/api/projects/$PROJECT_ID/environments" ""
check_eq "preview created no environment" "$(echo "$RESP_BODY" | jq 'length')" "1"
hit="$(command curl -sS -o /dev/null -w '%{header_json}' -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/mig/hello" | jq -r '."x-mock-result"[0] // "NONE"')"
check_eq "rule still serves under source before the move" "$hit" "HIT"

echo "== Shadow conflict against an existing target is reported, not blocked =="
api POST "/api/projects/$PROJECT_ID/environments" '{"code":"shadow","name":"Shadow","description":"conflict target"}'
check_code "create shadow env" "$HTTP_STATUS" 200 201
SHADOW_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"occupant\",\"path\":\"/mig/hello\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"occupied\\\":true}\",\"delayMs\":0,\"priority\":5,\"enabled\":true,\"environmentId\":$SHADOW_ID,\"permanent\":true}"
check_code "create occupant rule in shadow" "$HTTP_STATUS" 200 201
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"shadow","dryRun":true}'
check_eq "conflict listed" "$(echo "$RESP_BODY" | jq '[.conflicts[] | select(.type=="HTTP")] | length')" "1"
check_eq "conflict carries a hint" "$(echo "$RESP_BODY" | jq -r '.conflicts[0].note | test("遮蔽")')" "true"

echo "== Execute the move =="
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"mignew","name":"迁移目标","dryRun":false}'
check_code "execute returns 200" "$HTTP_STATUS" 200
check_eq "target env created" "$(echo "$RESP_BODY" | jq -r '.targetCreated')" "true"
check_eq "two rules migrated" "$(echo "$RESP_BODY" | jq -r '.migratedTotal')" "2"
api GET "/api/projects/$PROJECT_ID/http-rules?environment=mignew" ""
check_eq "HTTP rule now listed under target" "$(echo "$RESP_BODY" | jq '[.[] | select(.name=="mig-http")] | length')" "1"
api GET "/api/projects/$PROJECT_ID/http-rules?environment=default" ""
check_eq "HTTP rule gone from source" "$(echo "$RESP_BODY" | jq '[.[] | select(.name=="mig-http")] | length')" "0"
api GET "/api/projects/$PROJECT_ID/method-rules?environment=mignew" ""
check_eq "METHOD rule now listed under target" "$(echo "$RESP_BODY" | jq '[.[] | select(.className=="com.example.MigProbe")] | length')" "1"
hit_new="$(command curl -sS -o /dev/null -w '%{header_json}' -H "X-Mock-Env: mignew" "$BASE/mock/$PROJECT_CODE/mig/hello" | jq -r '."x-mock-result"[0] // "NONE"')"
check_eq "moved rule serves under the new code" "$hit_new" "HIT"
hit_old="$(command curl -sS -o /dev/null -w '%{header_json}' -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/mig/hello" | jq -r '."x-mock-result"[0] // "NONE"')"
check_eq "source no longer answers the moved rule" "$hit_old" "MISS"

echo "== Refusals: production target, self target, blank target =="
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"prod","dryRun":false}'
check_code "production target refused" "$HTTP_STATUS" 400
check_eq "refusal message" "$(echo "$RESP_BODY" | jq -r '.message')" "生产环境不接受规则迁移"
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"default","dryRun":true}'
check_code "self target refused" "$HTTP_STATUS" 400
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"","dryRun":true}'
check_code "blank target refused" "$HTTP_STATUS" 400

echo "== Idempotent rerun + activity record =="
api POST "/api/environments/$DEFAULT_ENV_ID/migrate" '{"targetCode":"mignew","dryRun":false}'
check_eq "second move has nothing left" "$(echo "$RESP_BODY" | jq -r '.migratedTotal')" "0"
api GET "/api/projects/$PROJECT_ID/activity?action=ENV_MIGRATED&page=0&size=5" ""
check_eq "migration recorded exactly once" "$(echo "$RESP_BODY" | jq -r '.totalElements')" "1"
check_eq "activity mentions the target code" "$(echo "$RESP_BODY" | jq -r '.content[0].summary | test("mignew")')" "true"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
