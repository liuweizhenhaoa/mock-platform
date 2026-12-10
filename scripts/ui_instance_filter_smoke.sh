#!/usr/bin/env bash
# Isolated UI smoke for the invocation-log instance filter.
#
# Starts a temporary H2 backend twice (node A, then node B) on a random loopback
# port, serves the built frontend with `vite preview` on another random port and
# drives headless Chrome through CDP. It never touches the resident services
# (8000/8081/5173/8765) and always removes its temporary directory.
#
# Requirements: backend jar, frontend/dist, node, java, curl. A Chrome/Chromium
# binary is optional: when neither the browser nor CDP is available the script
# prints SKIP and exits 0, so it is safe as a best-effort CI step.
#
# Optional knobs:
#   UI_BROWSER                    explicit Chrome/Chromium path
#   UI_EXPECT_BROWSER_VERSION     substring that `--version` must contain
#                                 (e.g. "Google Chrome 143"); mismatch fails
#   UI_CDP_START_ATTEMPTS         Chrome start attempts when CDP is absent (default 2)
#   UI_CDP_START_TIMEOUT_SECONDS  per-attempt CDP wait budget (default 30)
#   UI_CDP_RETRY_DELAY_SECONDS    delay between attempts (default 1)
#   UI_REQUIRE_BROWSER=1          fail instead of SKIP when no CDP is available
#
# Usage:
#   scripts/ui_instance_filter_smoke.sh
#   UI_SHOT_DIR=/tmp/shots KEEP_TEMP=1 scripts/ui_instance_filter_smoke.sh
#   UI_BROWSER=/usr/bin/google-chrome scripts/ui_instance_filter_smoke.sh
#   UI_EXPECT_BROWSER_VERSION="Google Chrome 143" \
#     UI_REQUIRE_BROWSER=1 scripts/ui_instance_filter_smoke.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
DIST="$ROOT/frontend/dist/index.html"
PREVIEW_BIN="$ROOT/frontend/node_modules/.bin/vite"
NODE_SCRIPT="$ROOT/scripts/verify-instance-filter-ui.mjs"
RESIDENT_PORTS="8000 8081 5173 8765"

log() { printf '[ui-instance-filter] %s\n' "$*"; }
fail() { printf '[ui-instance-filter] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[ui-instance-filter] SKIP: %s\n' "$*"; exit 0; }

for tool in node java curl; do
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

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-instance-ui.XXXXXX")"
SHOT_DIR="${UI_SHOT_DIR:-$TMP_DIR/shots}"
mkdir -p "$SHOT_DIR"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""
CHROME_DIR="$TMP_DIR/chrome-profile"
PROJECT_CODE="UIF$(date +%H%M%S)$$"
CDP_START_ATTEMPTS="${UI_CDP_START_ATTEMPTS:-2}"
CDP_START_TIMEOUT="${UI_CDP_START_TIMEOUT_SECONDS:-30}"
CDP_RETRY_DELAY="${UI_CDP_RETRY_DELAY_SECONDS:-1}"
[[ "$CDP_START_ATTEMPTS" =~ ^[1-9][0-9]*$ ]] || fail "UI_CDP_START_ATTEMPTS must be a positive integer"
[[ "$CDP_START_TIMEOUT" =~ ^[1-9][0-9]*$ ]] || fail "UI_CDP_START_TIMEOUT_SECONDS must be a positive integer"
[[ "$CDP_RETRY_DELAY" =~ ^[0-9]+([.][0-9]+)?$ ]] || fail "UI_CDP_RETRY_DELAY_SECONDS must be a non-negative number"
CDP_WAIT_TRIES=$((CDP_START_TIMEOUT * 2))

stop_chrome() {
  if [[ -n "$CHROME_PID" ]]; then
    kill "$CHROME_PID" >/dev/null 2>&1 || true
    wait "$CHROME_PID" >/dev/null 2>&1 || true
    CHROME_PID=""
  fi
  pkill -f "user-data-dir=$CHROME_DIR" >/dev/null 2>&1 || true
}

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  stop_chrome
  if [[ -n "$PREVIEW_PID" ]]; then
    kill "$PREVIEW_PID" >/dev/null 2>&1 || true
    wait "$PREVIEW_PID" >/dev/null 2>&1 || true
  fi
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[ui-instance-filter] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

wait_http() {
  local url="$1" label="$2" tries="${3:-180}"
  local i=0
  while (( i < tries )); do
    if curl -fsS --max-time 2 "$url" >/dev/null 2>&1; then
      return 0
    fi
    i=$((i + 1))
    sleep 0.5
  done
  printf '[ui-instance-filter] timeout waiting for %s (%s)\n' "$label" "$url" >&2
  return 1
}

wait_port_closed() {
  local port="$1" i=0
  while (( i < 60 )); do
    if ! curl -fsS --max-time 1 "http://127.0.0.1:$port/api/health" >/dev/null 2>&1; then
      return 0
    fi
    i=$((i + 1))
    sleep 0.5
  done
  fail "port $port did not close"
}

start_backend() {
  local instance="$1" tag="$2"
  env -u SPRING_PROFILES_ACTIVE \
    MOCK_INSTANCE_ID="$instance" \
    MOCK_AUTH_ENABLED=false \
    MOCK_LOG_CLEANUP_ENABLED=false \
    SERVER_ADDRESS=127.0.0.1 \
    BACKEND_PORT="$BACKEND_PORT" \
    java -jar "$JAR" \
      --server.port="$BACKEND_PORT" \
      --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
      >"$TMP_DIR/backend-$tag.log" 2>&1 &
  BACKEND_PID=$!
  wait_http "$BASE/api/ready" "backend $tag" 240 || fail "backend $tag did not become ready"
  log "backend $tag ready on $BASE"
}

stop_backend() {
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
    BACKEND_PID=""
  fi
  wait_port_closed "$BACKEND_PORT"
}

api_json() {
  curl -fsS -H 'Content-Type: application/json' "$@"
}

log "fixture project $PROJECT_CODE on random ports backend=$BACKEND_PORT preview=$PREVIEW_PORT cdp=$CDP_PORT"
start_backend ui-node-a first

created="$(api_json -X POST "$BASE/api/projects" \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"UI instance filter smoke\",\"description\":\"isolated smoke\"}")"
PROJECT_ID="$(printf '%s' "$created" | node -e '
  let body = ""
  process.stdin.on("data", (chunk) => body += chunk)
  process.stdin.on("end", () => {
    const project = JSON.parse(body)
    if (!project.id) { console.error(body); process.exit(1) }
    process.stdout.write(String(project.id))
  })
')"
log "project id $PROJECT_ID"

for n in 1 2; do
  code="$(curl -sS -o /dev/null -w '%{http_code}' "$BASE/mock/$PROJECT_CODE/ui-filter-a?n=$n")"
  [[ "$code" == "404" ]] || fail "node-a fixture call returned $code (expected 404)"
done
stop_backend

start_backend ui-node-b second
code="$(curl -sS -o /dev/null -w '%{http_code}' "$BASE/mock/$PROJECT_CODE/ui-filter-b?n=1")"
[[ "$code" == "404" ]] || fail "node-b fixture call returned $code (expected 404)"

instances="$(api_json "$BASE/api/projects/$PROJECT_ID/logs?size=20" | node -e '
  let body = ""
  process.stdin.on("data", (chunk) => body += chunk)
  process.stdin.on("end", () => {
    const page = JSON.parse(body)
    const values = [...new Set((page.content || []).map((entry) => entry.instanceId).filter(Boolean))].sort()
    process.stdout.write(values.join(","))
  })
')"
[[ "$instances" == "ui-node-a,ui-node-b" ]] || fail "fixture instance ids are $instances"
log "fixture logs: 3 rows, instances $instances"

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
    "/usr/bin/google-chrome" \
    "/usr/bin/chromium" \
    "/usr/bin/chromium-browser"; do
    [[ -x "$candidate" ]] && { printf '%s' "$candidate"; return 0; }
  done
  for candidate in google-chrome chromium chromium-browser chrome; do
    if command -v "$candidate" >/dev/null 2>&1; then
      command -v "$candidate"
      return 0
    fi
  done
  return 1
}

BROWSER="$(find_browser || true)"
if [[ -z "$BROWSER" ]]; then
  skip "no Chrome/Chromium binary found (set UI_BROWSER to enable)"
fi
log "browser $BROWSER"
BROWSER_VERSION="$("$BROWSER" --version 2>/dev/null || true)"
BROWSER_VERSION="${BROWSER_VERSION:-unknown}"
log "browser version $BROWSER_VERSION"
if [[ -n "${UI_EXPECT_BROWSER_VERSION:-}" ]]; then
  [[ "$BROWSER_VERSION" == *"$UI_EXPECT_BROWSER_VERSION"* ]] \
    || fail "browser version mismatch: expected substring '$UI_EXPECT_BROWSER_VERSION', got '$BROWSER_VERSION'"
  log "browser version matches '$UI_EXPECT_BROWSER_VERSION'"
fi

start_chrome() {
  local attempt
  for (( attempt = 1; attempt <= CDP_START_ATTEMPTS; attempt++ )); do
    rm -rf "$CHROME_DIR"
    "$BROWSER" \
      --headless=new \
      --disable-gpu \
      --no-first-run \
      --no-default-browser-check \
      --remote-debugging-port="$CDP_PORT" \
      --user-data-dir="$CHROME_DIR" \
      about:blank >"$TMP_DIR/chrome-$attempt.log" 2>&1 &
    CHROME_PID=$!
    if wait_http "http://127.0.0.1:$CDP_PORT/json/version" "Chrome CDP" "$CDP_WAIT_TRIES"; then
      log "Chrome CDP ready on attempt $attempt/$CDP_START_ATTEMPTS"
      return 0
    fi
    log "Chrome CDP unavailable on attempt $attempt/$CDP_START_ATTEMPTS"
    stop_chrome
    if (( attempt < CDP_START_ATTEMPTS )); then
      sleep "$CDP_RETRY_DELAY"
    fi
  done
  return 1
}

if ! start_chrome; then
  if [[ "${UI_REQUIRE_BROWSER:-0}" == "1" ]]; then
    fail "Chrome did not expose CDP after $CDP_START_ATTEMPTS attempt(s)"
  fi
  skip "Chrome did not expose CDP after $CDP_START_ATTEMPTS attempt(s)"
fi

log "run CDP assertions"
if UI_APP="$APP" UI_CDP="http://127.0.0.1:$CDP_PORT" \
   UI_PROJECT="$PROJECT_CODE" UI_BACKEND="$BASE" UI_SHOT_DIR="$SHOT_DIR" \
   node "$NODE_SCRIPT" >"$TMP_DIR/ui-smoke.json" 2>"$TMP_DIR/ui-smoke.log"; then
  cat "$TMP_DIR/ui-smoke.json"
  log "PASS: instance filter, clear and detail assertions"
  log "screenshots: $SHOT_DIR"
  [[ "${KEEP_TEMP:-0}" == "1" ]] || true
else
  cat "$TMP_DIR/ui-smoke.log" >&2 || true
  fail "CDP assertions failed (screenshots: $SHOT_DIR)"
fi
