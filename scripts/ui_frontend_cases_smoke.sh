#!/usr/bin/env bash
# Isolated UI smoke for the console's 「按接口」Case workbench (阶段 2).
#
# Same isolation as ui_frontend_onboard_smoke.sh: a temporary H2 backend on a random loopback port,
# `vite preview` on another random port, headless Chrome over CDP. The resident services
# (8081 / 5173 / trade18080) are never contacted, restarted or re-pointed, and the temporary
# directory (database, logs, screenshots) is always removed.
#
# Requirements: backend jar, frontend/dist, node, java, curl, jq. Without a Chrome binary the
# script prints SKIP and exits 0, so it stays safe as a best-effort step.
#
# Optional knobs:
#   UI_BROWSER          explicit Chrome/Chromium path
#   UI_REQUIRE_BROWSER=1   fail instead of SKIP when Chrome is missing
#   KEEP_TEMP=1            keep the temporary directory (logs + screenshots)
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
DIST="$ROOT/frontend/dist/index.html"
PREVIEW_BIN="$ROOT/frontend/node_modules/.bin/vite"
NODE_SCRIPT="$ROOT/scripts/verify-frontend-cases-ui.mjs"
RESIDENT_PORTS="8000 8081 5173 8765"

log() { printf '[ui-frontend-cases] %s\n' "$*"; }
fail() { printf '[ui-frontend-cases] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[ui-frontend-cases] SKIP: %s\n' "$*"; exit 0; }

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || fail "missing required tool: $tool"
done
[[ -f "$JAR" ]] || fail "missing $JAR; run: mvn -DskipTests package"
[[ -f "$DIST" ]] || fail "missing $DIST; run: cd frontend && npm run build"
[[ -x "$PREVIEW_BIN" ]] || fail "missing $PREVIEW_BIN; run: cd frontend && npm ci"
[[ -f "$NODE_SCRIPT" ]] || fail "missing $NODE_SCRIPT"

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

pick_port() {
  local used="$1" candidate
  while true; do
    candidate="$(free_port)"
    case " $RESIDENT_PORTS $used " in
      *" $candidate "*) continue ;;
    esac
    printf '%s' "$candidate"
    return
  done
}

BACKEND_PORT="$(pick_port "")"
PREVIEW_PORT="$(pick_port "$BACKEND_PORT")"
CDP_PORT="$(pick_port "$BACKEND_PORT $PREVIEW_PORT")"
BASE="http://127.0.0.1:$BACKEND_PORT"
APP="http://127.0.0.1:$PREVIEW_PORT"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-frontend-cases-ui.XXXXXX")"
SHOT_DIR="$TMP_DIR/shots"
mkdir -p "$SHOT_DIR"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""
CHROME_DIR="$TMP_DIR/chrome-profile"
PROJECT_CODE="CS$(date +%H%M%S | tail -5)$$"
CASE_PATH="/api/cases/pay"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$CHROME_PID" ]]; then
    kill "$CHROME_PID" >/dev/null 2>&1 || true
    wait "$CHROME_PID" >/dev/null 2>&1 || true
  fi
  pkill -f "user-data-dir=$CHROME_DIR" >/dev/null 2>&1 || true
  if [[ -n "$PREVIEW_PID" ]]; then
    kill "$PREVIEW_PID" >/dev/null 2>&1 || true
    wait "$PREVIEW_PID" >/dev/null 2>&1 || true
  fi
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[ui-frontend-cases] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

wait_http() {
  local url="$1" label="$2" tries="${3:-180}" i=0
  while (( i < tries )); do
    curl -fsS --max-time 2 "$url" >/dev/null 2>&1 && return 0
    i=$((i + 1))
    sleep 0.5
  done
  printf '[ui-frontend-cases] timeout waiting for %s (%s)\n' "$label" "$url" >&2
  return 1
}

api() { command curl -sS -H 'Content-Type: application/json' "$@"; }

log "isolated backend on $BASE (preview $APP, cdp $CDP_PORT), project $PROJECT_CODE"
env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$BACKEND_PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
    >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!
wait_http "$BASE/api/ready" backend 240 || fail "backend did not become ready"

project_id="$(api -X POST "$BASE/api/projects" \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"接口多 Case UI smoke\"}" | jq -r '.id // empty')"
[[ -n "$project_id" ]] || fail "could not create the fixture project"

env_id="$(api -X POST "$BASE/api/projects/$project_id/environments" \
  -d '{"code":"dev","name":"dev","production":false}' | jq -r '.id // empty')"
[[ -n "$env_id" ]] || fail "could not seed the dev environment"

seed_rule() { # seed_rule <name> <path> <method> <priority> <enabled> <case-marker>
  api -X POST "$BASE/api/projects/$project_id/http-rules" -d "$(jq -nc \
    --argjson env "$env_id" --arg name "$1" --arg path "$2" --arg method "$3" \
    --argjson pri "$4" --argjson on "$5" --arg case "$6" \
    --arg body "{\"source\":\"\($1)\"}" \
    '{name:$name,path:$path,method:$method,statusCode:200,contentType:"application/json",
      responseBody:$body,environmentId:$env,permanent:true,priority:$pri,enabled:$on}
     + (if $case == "" then {} else {matchHeaders:{("X-Mock-Case"):$case}} end)')" \
    | jq -r '.id // empty'
}

fallback_id="$(seed_rule "cases-fallback" "$CASE_PATH" POST 0 true "")"
declined_id="$(seed_rule "cases-declined" "$CASE_PATH" POST 20 true declined)"
orders_id="$(seed_rule "cases-orders" "/api/cases/orders" GET 0 false "")"
[[ -n "$fallback_id" && -n "$declined_id" && -n "$orders_id" ]] || fail "could not seed HTTP rules"

# The console reads the platform, so make sure the platform already agrees with the fixture before
# any of the UI assertion can be blamed for a mismatch.
pay_entry="$(api "$BASE/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=dev" \
  | jq -c '[.interfaces[]? | select(.path == $path) | .cases[]? | {name, switchable}]' --arg path "$CASE_PATH")"
[[ "$(echo "$pay_entry" | jq -r 'length')" == "2" ]] || fail "pay interface catalogue is: $pay_entry"
[[ "$(echo "$pay_entry" | jq -r '.[0].name')" == "declined" ]] || fail "hit order is not priority first: $pay_entry"
[[ "$(echo "$pay_entry" | jq -r '.[0].switchable')$(echo "$pay_entry" | jq -r '.[1].switchable')" == "truefalse" ]] \
  || fail "the marker rule must be switchable and the fallback not: $pay_entry"
rule_count="$(api "$BASE/api/projects/$project_id/http-rules" | jq 'length')"
[[ "$rule_count" == "3" ]] || fail "expected 3 seeded rules, got $rule_count"
log "fixture ready: project=$project_id env=$env_id rules=$fallback_id/$declined_id/$orders_id catalogue=$pay_entry"

log "start preview $APP -> $BASE"
(
  cd "$ROOT/frontend"
  exec env BACKEND_PORT="$BACKEND_PORT" "$PREVIEW_BIN" preview \
    --host 127.0.0.1 --port "$PREVIEW_PORT" --strictPort
) >"$TMP_DIR/preview.log" 2>&1 &
PREVIEW_PID=$!
wait_http "$APP/" "vite preview" 120 || fail "vite preview did not become ready"

find_browser() {
  if [[ -n "${UI_BROWSER:-}" ]]; then
    [[ -x "$UI_BROWSER" ]] && { printf '%s' "$UI_BROWSER"; return 0; }
    return 1
  fi
  local candidate
  for candidate in \
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
    "/Applications/Chromium.app/Contents/MacOS/Chromium" \
    "/usr/bin/google-chrome" "/usr/bin/chromium" "/usr/bin/chromium-browser"; do
    [[ -x "$candidate" ]] && { printf '%s' "$candidate"; return 0; }
  done
  for candidate in google-chrome chromium chromium-browser chrome; do
    command -v "$candidate" >/dev/null 2>&1 && { command -v "$candidate"; return 0; }
  done
  return 1
}

BROWSER="$(find_browser || true)"
[[ -n "$BROWSER" ]] || { [[ "${UI_REQUIRE_BROWSER:-0}" == "1" ]] && fail "no Chrome found" || skip "no Chrome found (set UI_BROWSER to enable)"; }
log "browser $BROWSER ($("$BROWSER" --version 2>/dev/null || echo unknown))"

"$BROWSER" \
  --headless=new \
  --disable-gpu \
  --no-first-run \
  --no-default-browser-check \
  --remote-debugging-port="$CDP_PORT" \
  --user-data-dir="$CHROME_DIR" \
  about:blank >"$TMP_DIR/chrome.log" 2>&1 &
CHROME_PID=$!
wait_http "http://127.0.0.1:$CDP_PORT/json/version" "Chrome CDP" 120 || {
  [[ "${UI_REQUIRE_BROWSER:-0}" == "1" ]] && fail "Chrome did not expose CDP" || skip "Chrome did not expose CDP"
}

log "run CDP assertions (screenshots: $SHOT_DIR)"
if UI_APP="$APP" UI_CDP="http://127.0.0.1:$CDP_PORT" UI_BASE="$BASE" \
   UI_PROJECT="$PROJECT_CODE" UI_PROJECT_ID="$project_id" UI_CASE_PATH="$CASE_PATH" \
   UI_FALLBACK_ID="$fallback_id" UI_DECLINED_ID="$declined_id" \
   UI_SHOT_DIR="$SHOT_DIR" node "$NODE_SCRIPT" >"$TMP_DIR/ui-smoke.json" 2>"$TMP_DIR/ui-smoke.log"; then
  jq -c '{failures}' "$TMP_DIR/ui-smoke.json" 2>/dev/null || tail -5 "$TMP_DIR/ui-smoke.json"
  log "PASS: cards aggregate by method+path, the dialog writes a plain marker rule, /mock/ answers it, the 24h hit aggregation and the console evidence link agree, the SDK catalogue lists it, 按规则 shows the same rule and the choice persists"
else
  tail -40 "$TMP_DIR/ui-smoke.log" >&2 || true
  [[ "${KEEP_TEMP:-0}" == "1" ]] && log "screenshots kept in $SHOT_DIR"
  fail "CDP assertions failed (logs and screenshots kept if KEEP_TEMP=1)"
fi
