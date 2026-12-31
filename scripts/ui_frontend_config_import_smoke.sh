#!/usr/bin/env bash
# Isolated UI smoke for the console's 「mock.config.json 校验与导入向导」 card on the 前端接入 page.
#
# Starts a temporary H2 backend on a random loopback port, seeds a project with three environments
# (dev with one enabled + one disabled rule, dev2 with its own rule, empty with none), serves the
# built console with `vite preview` on another random port and drives headless Chrome through CDP.
# It never touches the resident services (8081/5173) and always removes its temporary directory.
#
# Requirements: backend jar, frontend/dist, node, java, curl, jq. Without a Chrome binary the
# script prints SKIP and exits 0, so it stays safe as a best-effort step.
#
# Optional knobs:
#   UI_BROWSER     explicit Chrome/Chromium path
#   UI_REQUIRE_BROWSER=1   fail instead of SKIP when Chrome is missing
#   KEEP_TEMP=1            keep the temporary directory (logs + screenshots)
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
DIST="$ROOT/frontend/dist/index.html"
PREVIEW_BIN="$ROOT/frontend/node_modules/.bin/vite"
NODE_SCRIPT="$ROOT/scripts/verify-frontend-config-import-ui.mjs"
RESIDENT_PORTS="8000 8081 5173 8765"

log() { printf '[ui-config-import] %s\n' "$*"; }
fail() { printf '[ui-config-import] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[ui-config-import] SKIP: %s\n' "$*"; exit 0; }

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

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-frontend-config-import-ui.XXXXXX")"
SHOT_DIR="$TMP_DIR/shots"
mkdir -p "$SHOT_DIR"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""
CHROME_DIR="$TMP_DIR/chrome-profile"
PROJECT_CODE="FBD$(date +%H%M%S | tail -5)$$"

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
    printf '[ui-config-import] kept temporary directory: %s\n' "$TMP_DIR"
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
  printf '[ui-config-import] timeout waiting for %s (%s)\n' "$label" "$url" >&2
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
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"前端接入 UI smoke\"}" | jq -r '.id // empty')"
[[ -n "$project_id" ]] || fail "could not create the fixture project"

seed_env() { # seed_env <code> -> echoes env id
  api -X POST "$BASE/api/projects/$project_id/environments" \
    -d "{\"code\":\"$1\",\"name\":\"$1\",\"production\":false}" | jq -r '.id // empty'
}
seed_rule() { # seed_rule <env_id> <path> <enabled>
  api -X POST "$BASE/api/projects/$project_id/http-rules" -d "$(jq -nc \
    --argjson env "$1" --arg path "$2" --argjson on "$3" \
    '{name:$path,path:$path,method:"GET",statusCode:200,contentType:"application/json",
      responseBody:"{\"source\":\"mock\"}",environmentId:$env,permanent:true,enabled:$on}')" \
    | jq -r '.id // empty'
}

env_dev="$(seed_env dev)"
env_dev2="$(seed_env dev2)"
env_empty="$(seed_env empty)"
[[ -n "$env_dev" && -n "$env_dev2" && -n "$env_empty" ]] || fail "could not seed environments"
rule_a="$(seed_rule "$env_dev" /api/onboard/dev-only true)"
rule_b="$(seed_rule "$env_dev" /api/onboard/dev-disabled false)"
rule_c="$(seed_rule "$env_dev2" /api/onboard/dev2-only true)"
[[ -n "$rule_a" && -n "$rule_b" && -n "$rule_c" ]] || fail "could not seed HTTP rules"

# The page reads the same endpoint the SDK does, so check the fixture is what we think it is
# before blaming the UI for a mismatch.
served="$(api "$BASE/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=dev" \
  | jq -r '.paths | join(",")')"
[[ "$served" == "/api/onboard/dev-only" ]] || fail "fixture config is $served"
log "fixture ready: project $project_id, environments dev/dev2/empty, served paths $served"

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
  --no-sandbox \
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
if UI_APP="$APP" UI_CDP="http://127.0.0.1:$CDP_PORT" UI_PROJECT="$PROJECT_CODE" \
   UI_SHOT_DIR="$SHOT_DIR" node "$NODE_SCRIPT" >"$TMP_DIR/ui-smoke.json" 2>"$TMP_DIR/ui-smoke.log"; then
  jq -c '{failures, clipboardPermission}' "$TMP_DIR/ui-smoke.json" 2>/dev/null \
    || tail -5 "$TMP_DIR/ui-smoke.json"
  log "PASS: import card, sample alignment, invalid JSON, multi-error list, platform diff blocked, wildcard cover, file picker normalization, copy/clear, disabled config"
else
  tail -30 "$TMP_DIR/ui-smoke.log" >&2 || true
  fail "CDP assertions failed (logs and screenshots kept if KEEP_TEMP=1)"
fi
