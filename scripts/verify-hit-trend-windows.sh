#!/usr/bin/env bash
# Hit-trend window presets verification (backlog #1, R15).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file db, generates real mock traffic,
# then backdates two hit rows by 2 and 8 days with the H2 CLI across a real restart (the JVM column is
# updatable=false, so SQL is the honest way to simulate history). Proves the trend endpoint now serves
# five windows — minute / short hour / long hour / day / long day — with UTC-aligned zero-filled
# buckets whose sums always equal the reported totals, that day windows include rows hour thinking
# would drop and still respect the window edge, and that illegal params are refused. The resident 8081
# and DEMO data are never touched.
#
# NOTE: day-bucket anchors are computed from UTC; running this across a UTC midnight rollover would
# shift "today" between the seed and the restart (the suite runs in the +08:00 night window).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
H2_JAR="${H2_JAR:-$HOME/.m2/repository/com/h2database/h2/2.2.224/h2-2.2.224.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[trend-windows] %s\n' "$*"; }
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
[[ -f "$H2_JAR" ]] || { log "FAIL: missing $H2_JAR (needed to backdate the history rows)" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-trend-windows.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="TW$(date +%H%M%S | tail -5)$$"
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
    printf '[trend-windows] kept temporary directory: %s\n' "$TMP_DIR"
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

# UTC calendar-day anchors, same floor alignment the service promises.
day_anchor() { # day_anchor <daysAgo>
  node -e "
    const d = new Date(Math.floor(Date.now() / 86400000) * 86400000)
    d.setUTCDate(d.getUTCDate() - ${1:-0})
    process.stdout.write(d.toISOString().slice(0, 19) + 'Z')
  "
}

trend() { # trend <query-suffix> — fetch one hit-trend payload
  api GET "/api/projects/$PROJECT_ID/http-rules/hit-trend?$1" ""
}

sum_of() { # sum_of <field> — bucket sum of the last fetched payload
  echo "$RESP_BODY" | jq "[.buckets[] | .${1}] | add // 0"
}

bucket_field() { # bucket_field <t> <field>
  echo "$RESP_BODY" | jq -r --arg t "$1" "[.buckets[] | select(.t == \$t)] | if length == 0 then \"missing\" else .[0].${2} end"
}

start_backend
log "isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"

echo "== Fixture: 3 hits now + 1 miss now, one rule =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"趋势多档验证\",\"description\":\"trend windows\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(echo "$RESP_BODY" | jq -r '.id')"
api GET "/api/projects/$PROJECT_ID/environments" ""
DEFAULT_ENV_ID="$(echo "$RESP_BODY" | jq -r '.[] | select(.code=="default") | .id')"
api POST "/api/projects/$PROJECT_ID/http-rules" \
  "{\"name\":\"tw-ok\",\"path\":\"/api/twok\",\"method\":\"ANY\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEFAULT_ENV_ID,\"permanent\":true}"
check_code "create rule" "$HTTP_STATUS" 200 201
RULE_ID="$(echo "$RESP_BODY" | jq -r '.id')"

for _ in 1 2 3; do
  curl -fsS --max-time 4 "$BASE/mock/$PROJECT_CODE/api/twok" -H 'X-Mock-Env: default' >/dev/null || bad "mock hit failed"
done
curl -s --max-time 4 -o /dev/null "$BASE/mock/$PROJECT_CODE/api/twnone" -H 'X-Mock-Env: default'
sleep 1
api GET "/api/projects/$PROJECT_ID/logs?environment=default&matched=true&page=0&size=10" ""
check_eq "three hit rows logged" "$(echo "$RESP_BODY" | jq -r '.totalElements')" "3"
H1_ID="$(echo "$RESP_BODY" | jq -r '[.content[].id] | sort | .[0]')"
H2_ID="$(echo "$RESP_BODY" | jq -r '[.content[].id] | sort | .[1]')"

echo "== Backdate two hits by 2 and 8 days with the H2 CLI across a real restart =="
stop_backend
cat > "$TMP_DIR/history.sql" <<SQL
UPDATE invocation_logs SET created_at = DATEADD('DAY', -2, created_at) WHERE id = $H1_ID;
UPDATE invocation_logs SET created_at = DATEADD('DAY', -8, created_at) WHERE id = $H2_ID;
SQL
if java -cp "$H2_JAR" org.h2.tools.RunScript \
     -url "jdbc:h2:file:$TMP_DIR/mockdb" -user sa -script "$TMP_DIR/history.sql" 2>"$TMP_DIR/h2.err"; then
  ok "history rows backdated (-2d, -8d)"
else
  bad "H2 backdate failed: $(head -2 "$TMP_DIR/h2.err" 2>/dev/null)"
fi
start_backend
log "backend restarted on the same file db"

echo "== Hour view keeps its contract and takes longer windows =="
trend "environment=default"
check_eq "default is the advertised hour view" "$(echo "$RESP_BODY" | jq -r '.granularity')" "hour"
check_eq "default window is 24 buckets" "$(echo "$RESP_BODY" | jq -r '.bucketCount')" "24"
check_eq "default bucketMinutes" "$(echo "$RESP_BODY" | jq -r '.bucketMinutes')" "60"
check_eq "24h window drops the aged rows" "$(echo "$RESP_BODY" | jq -r '.totals.hits')" "1"
check_eq "today's miss stays visible" "$(echo "$RESP_BODY" | jq -r '.totals.misses')" "1"
check_eq "hour buckets still add up to totals" "$(sum_of hits)" "1"
trend "environment=default&granularity=hour&hours=72"
check_eq "long hour window is accepted" "$(echo "$RESP_BODY" | jq -r '.bucketCount')" "72"
check_eq "72h window folds the -2d hit" "$(echo "$RESP_BODY" | jq -r '.totals.hits')" "2"
check_eq "8d-old row stays outside the 72h window" "$(echo "$RESP_BODY" | jq -r '.totals.misses')" "1"
trend "environment=default&granularity=minute"
check_eq "minute view unchanged" "$(echo "$RESP_BODY" | jq -r '[.granularity, .bucketCount, .bucketMinutes] | join("/")')" "minute/60/1"
check_eq "minute totals match" "$(echo "$RESP_BODY" | jq -r '[.totals.hits, .totals.misses] | join("/")')" "1/1"

echo "== Day view: five presets, calendar-aligned, sums equal totals =="
trend "environment=default&granularity=day&hours=168"
check_eq "day granularity is advertised" "$(echo "$RESP_BODY" | jq -r '.granularity')" "day"
check_eq "day buckets are 1440 minutes wide" "$(echo "$RESP_BODY" | jq -r '.bucketMinutes')" "1440"
check_eq "7d window draws exactly 7 bars" "$(echo "$RESP_BODY" | jq -r '.bucketCount')" "7"
TODAY="$(day_anchor 0)"; D2="$(day_anchor 2)"; D8="$(day_anchor 8)"
check_eq "window ends at today's UTC midnight" "$(echo "$RESP_BODY" | jq -r '.to')" "$TODAY"
check_eq "window starts six days back" "$(echo "$RESP_BODY" | jq -r '.from')" "$(day_anchor 6)"
check_eq "7d totals fold -2d into the series" "$(echo "$RESP_BODY" | jq -r '[.totals.hits, .totals.misses, .totals.faults] | join("/")')" "2/1/0"
check_eq "today bar carries the fresh hit" "$(bucket_field "$TODAY" hits)" "1"
check_eq "today bar carries the miss" "$(bucket_field "$TODAY" misses)" "1"
check_eq "the -2d bar holds the backdated hit" "$(bucket_field "$D2" hits)" "1"
check_eq "the -8d row is invisible in 7d" "$(echo "$RESP_BODY" | jq -r --arg t "$D8" '[.buckets[] | select(.t == $t)] | length')" "0"
check_eq "day bucket sums equal the reported totals" \
  "$(sum_of hits)/$(sum_of misses)" "$(echo "$RESP_BODY" | jq -r '[.totals.hits, .totals.misses] | join("/")')"

trend "environment=default&granularity=day&hours=720"
check_eq "30d window draws 30 bars" "$(echo "$RESP_BODY" | jq -r '.bucketCount')" "30"
check_eq "30d totals reach the -8d row" "$(echo "$RESP_BODY" | jq -r '.totals.hits')" "3"
check_eq "the -8d bar holds the long-ago hit" "$(bucket_field "$D8" hits)" "1"

trend "environment=default&granularity=day&hours=24"
check_eq "a one-day window collapses to a single bar" "$(echo "$RESP_BODY" | jq -r '.bucketCount')" "1"
check_eq "the single bar is today" "$(echo "$RESP_BODY" | jq -r '.buckets[0].t')" "$TODAY"
check_eq "day view honors the drill filter" \
  "$(trend "environment=default&granularity=day&hours=168&ruleIds=$RULE_ID"; echo "$RESP_BODY" | jq -r '[.rulesConsidered, .totals.hits] | join("/")')" "1/2"
check_eq "drilling a stranger path empties the misses" \
  "$(trend "environment=default&granularity=day&hours=168&paths=/api/nope"; echo "$RESP_BODY" | jq -r '.totals.misses')" "0"

echo "== Illegal windows are refused, the honest way =="
trend "environment=default&granularity=week"
check_code "unknown granularity refused" "$HTTP_STATUS" 400
check_eq "the 400 names all three words" \
  "$(echo "$RESP_BODY" | jq -r '.message | test("hour, minute or day")')" "true"
trend "environment=default&granularity=day&hours=0"
check_code "zero hours refused on the day view" "$HTTP_STATUS" 400
trend "environment=default&granularity=day&hours=721"
check_code "beyond-30d hours refused" "$HTTP_STATUS" 400

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
