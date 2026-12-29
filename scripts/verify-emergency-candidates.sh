#!/usr/bin/env bash
# Emergency-stop legacy candidate paging verification (backlog #1, R14).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file db, creates a legacy
# (pre-upgrade, membership-less) emergency stop by rewriting the activity detail with the H2 CLI
# across a real restart, and proves the console can now page through ALL candidates instead of the
# 50-per-category preview: truncated summary fields, stable deduped pages, post-stop edits stay
# excluded, illegal page params are refused, the confirmed batch restores everything, and a new
# tracked stop needs no candidates at all. The resident 8081 and DEMO data are never touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
H2_JAR="${H2_JAR:-$HOME/.m2/repository/com/h2database/h2/2.2.224/h2-2.2.224.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[emergency-candidates] %s\n' "$*"; }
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
[[ -f "$H2_JAR" ]] || { log "FAIL: missing $H2_JAR (needed to fake the pre-upgrade stop)" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-emergency-candidates.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="ECP$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

stop_backend() {
  if [[ -n "$BACKEND_PID" ]] && kill -0 "$BACKEND_PID" >/dev/null 2>&1; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    for _ in $(seq 1 60); do
      kill -0 "$BACKEND_PID" >/dev/null 2>&1 || break
      sleep 0.5
    done
  fi
  BACKEND_PID=""
}

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  stop_backend
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[emergency-candidates] kept temporary directory: %s\n' "$TMP_DIR"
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
  [[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; log "FAIL: backend did not become ready" >&2; exit 1; }
}

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

start_backend
log "isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"

echo "== Fixture: 55 HTTP + 2 METHOD active rules, then a real emergency stop =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"候选分页验证\",\"description\":\"emergency candidates\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"

HTTP_IDS=()
for i in $(seq 1 55); do
  api POST "/api/projects/$PROJECT_ID/http-rules" \
    "{\"name\":\"cand-$i\",\"path\":\"/cand/$i\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { bad "create cand-$i (HTTP $HTTP_STATUS: $RESP_BODY)"; continue; }
  HTTP_IDS+=("$(echo "$RESP_BODY" | jq -r '.id')")
done
check_eq "55 HTTP rules created" "${#HTTP_IDS[@]}" "55"

METHOD_IDS=()
for i in 1 2; do
  api POST "/api/projects/$PROJECT_ID/method-rules" \
    "{\"className\":\"com.example.EcpProbe$i\",\"methodName\":\"load\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"ok\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { bad "create method probe $i (HTTP $HTTP_STATUS)"; continue; }
  METHOD_IDS+=("$(echo "$RESP_BODY" | jq -r '.id')")
done
check_eq "2 METHOD rules created" "${#METHOD_IDS[@]}" "2"

api POST "/api/projects/$PROJECT_ID/emergency-stop?environment=default" ""
check_code "emergency stop" "$HTTP_STATUS" 200
check_eq "stop disabled all 57 rules" "$(echo "$RESP_BODY" | jq -r '.totalDisabled')" "57"
api GET "/api/projects/$PROJECT_ID/active-rules?environment=default" ""
check_eq "fresh stop is tracked, no candidates needed" "$(echo "$RESP_BODY" | jq -r '.lastEmergencyStop.tracked')" "true"

echo "== Simulate the upgrade: rewrite the stop event without membership across a real restart =="
stop_backend
cat > "$TMP_DIR/legacy.sql" <<'SQL'
UPDATE activity_events
SET detail = '{"totalDisabled": 57}'
WHERE id = (SELECT MAX(id) FROM activity_events WHERE action = 'EMERGENCY_STOP');
SQL
if java -cp "$H2_JAR" org.h2.tools.RunScript \
     -url "jdbc:h2:file:$TMP_DIR/mockdb" -user sa -script "$TMP_DIR/legacy.sql" 2>"$TMP_DIR/h2.err"; then
  ok "activity detail rewritten (pre-upgrade shape)"
else
  bad "H2 rewrite failed: $(cat "$TMP_DIR/h2.err" 2>/dev/null | head -2)"
fi
start_backend
log "backend restarted on the same file db (legacy stop now untracked)"

echo "== Summary exposes the cap plus honest totals =="
api GET "/api/projects/$PROJECT_ID/active-rules?environment=default" ""
LAST="$(echo "$RESP_BODY" | jq -c '.lastEmergencyStop')"
check_eq "stop now reads as untracked history" "$(echo "$LAST" | jq -r '.tracked')" "false"
check_eq "preview keeps the 50-per-category cap" "$(echo "$LAST" | jq -r '.candidates | length')" "52"
check_eq "candidatesCount matches the preview" "$(echo "$LAST" | jq -r '.candidatesCount')" "52"
check_eq "candidatesTotal reveals 57" "$(echo "$LAST" | jq -r '.candidatesTotal')" "57"
check_eq "http total past the cap is exposed" "$(echo "$LAST" | jq -r '.candidatesHttpTotal')" "55"
check_eq "method total is exposed" "$(echo "$LAST" | jq -r '.candidatesMethodTotal')" "2"
check_eq "summary says the preview is truncated" "$(echo "$LAST" | jq -r '.candidatesTruncated')" "true"

echo "== Paged endpoint covers everything beyond the preview =="
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=0&size=20" ""
check_code "first page fetched" "$HTTP_STATUS" 200
check_eq "page reports the full total" "$(echo "$RESP_BODY" | jq -r '.totalElements')" "57"
check_eq "first page holds 20 rows" "$(echo "$RESP_BODY" | jq -r '.content | length')" "20"
check_eq "per-type totals on the page payload" \
  "$(echo "$RESP_BODY" | jq -r '[.httpTotal, .methodTotal] | join("/")')" "55/2"
FIRST_KEYS="$(echo "$RESP_BODY" | jq -r '[.content[] | "\(.type)#\(.ruleId)"] | join(",")')"
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=2&size=20" ""
check_eq "last partial page holds 17 rows" "$(echo "$RESP_BODY" | jq -r '.content | length')" "17"
check_eq "page index echoed back" "$(echo "$RESP_BODY" | jq -r '.page')" "2"
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=3&size=20" ""
check_eq "beyond the end is an empty page, not an error" "$(echo "$RESP_BODY" | jq -r '.content | length')" "0"
# Stitch pages 0..2: same order, no dupes, and the preview rows must be inside the full set.
ALL_ROWS="$TMP_DIR/pages.jsonl"
: > "$ALL_ROWS"
for p in 0 1 2; do
  api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=$p&size=20" ""
  echo "$RESP_BODY" | jq -c '.content[]' >> "$ALL_ROWS"
done
check_eq "pages 0..2 cover all 57 candidates" "$(jq -s 'length' "$ALL_ROWS")" "57"
check_eq "no candidate repeats across pages" \
  "$(jq -s '[.[] | "\(.type)#\(.ruleId)"] | unique | length' "$ALL_ROWS")" "57"
check_eq "preview rows are a prefix-compatible subset" \
  "$(node -e '
    const fs = require("fs")
    const preview = JSON.parse(process.argv[1])
    const all = fs.readFileSync(process.argv[2], "utf8").trim().split("\n").map(JSON.parse)
    const keys = new Set(all.map((r) => `${r.type}#${r.ruleId}`))
    process.stdout.write(String(preview.every((r) => keys.has(`${r.type}#${r.ruleId}`))))
  ' "$(echo "$LAST" | jq -c '.candidates')" "$ALL_ROWS")" "true"

echo "== Illegal paging parameters are refused =="
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=-1&size=20" ""
check_code "negative page refused" "$HTTP_STATUS" 400
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=0&size=0" ""
check_code "zero size refused" "$HTTP_STATUS" 400
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=0&size=201" ""
check_code "oversize page refused" "$HTTP_STATUS" 400
check_eq "size error keeps the Chinese wording" \
  "$(echo "$RESP_BODY" | jq -r '.message | test("1-200")')" "true"

echo "== Rules edited after the stop stay invisible, even on later pages =="
api POST "/api/projects/$PROJECT_ID/http-rules" \
  '{"name":"after-stop","path":"/cand/after-stop","method":"GET","statusCode":200,"contentType":"application/json","responseBody":"{}","delayMs":0,"priority":0,"enabled":true,"environmentId":'$DEFAULT_ENV_ID',"permanent":true}'
check_code "create a rule after the stop" "$HTTP_STATUS" 200 201
AFTER_ID="$(echo "$RESP_BODY" | jq -r '.id')"
sleep 1
api POST "/api/projects/$PROJECT_ID/rules/HTTP/$AFTER_ID/disable?reason=manual" ""
check_code "disable it after the stop" "$HTTP_STATUS" 200
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=0&size=200" ""
check_eq "full page still excludes the post-stop edit" \
  "$(echo "$RESP_BODY" | jq -r '[.content[] | select(.ruleId == '"$AFTER_ID"')] | length')" "0"
check_eq "full page returns everything in one shot" "$(echo "$RESP_BODY" | jq -r '.content | length')" "57"

echo "== Confirming the full set restores all 57 through the legacy batch =="
CONFIRM="$(jq -n --argjson http "$(printf '%s\n' "${HTTP_IDS[@]}" | jq -R . | jq -s .)" \
  --argjson method "$(printf '%s\n' "${METHOD_IDS[@]}" | jq -R . | jq -s .)" \
  '{httpRuleIds: $http, methodRuleIds: $method}')"
api POST "/api/projects/$PROJECT_ID/emergency-restore?environment=default" "$CONFIRM"
check_code "confirmed restore accepted" "$HTTP_STATUS" 200
check_eq "all 55 HTTP candidates restored" "$(echo "$RESP_BODY" | jq -r '.restoredHttp')" "55"
check_eq "both METHOD candidates restored" "$(echo "$RESP_BODY" | jq -r '.restoredMethod')" "2"
check_eq "nothing silently skipped" "$(echo "$RESP_BODY" | jq -r '.totalRestored')" "57"
api GET "/api/projects/$PROJECT_ID/active-rules?environment=default" ""
check_eq "active panel back to 57 (post-stop rule stays disabled)" "$(echo "$RESP_BODY" | jq -r '.activeCount')" "57"
check_eq "post-stop disabled rule is excluded from the active panel" \
  "$(echo "$RESP_BODY" | jq -r '[.rules[] | select(.ruleId == '"$AFTER_ID"')] | length')" "0"

echo "== A fresh tracked stop needs no candidate pages =="
api POST "/api/projects/$PROJECT_ID/emergency-stop?environment=default" ""
check_code "second emergency stop" "$HTTP_STATUS" 200
api GET "/api/projects/$PROJECT_ID/emergency-restore/candidates?environment=default&page=0&size=50" ""
check_eq "tracked stop reports no legacy candidates" "$(echo "$RESP_BODY" | jq -r '.tracked')" "true"
check_eq "tracked stop pages come back empty" "$(echo "$RESP_BODY" | jq -r '.totalElements')" "0"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
