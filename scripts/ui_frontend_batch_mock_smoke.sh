#!/usr/bin/env bash
# Isolated UI smoke for the console's 「批量 Mock 向导」 (S1~S4 + list batch actions).
#
# A temporary H2 backend on a random loopback port, `vite preview` on another random port and
# headless Chrome over CDP. The resident services (8081 / 5173 / 8765) are never contacted.
# Requirements: backend jar, frontend/dist, node, java, curl, jq. Without Chrome the script prints
# SKIP and exits 0 (set UI_REQUIRE_BROWSER=1 to fail instead).
#
# Optional knobs:
#   UI_BROWSER             explicit Chrome/Chromium path
#   UI_REQUIRE_BROWSER=1   fail instead of SKIP when Chrome is missing
#   KEEP_TEMP=1            keep the temporary directory (logs + screenshots)
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
DIST="$ROOT/frontend/dist/index.html"
PREVIEW_BIN="$ROOT/frontend/node_modules/.bin/vite"
NODE_SCRIPT="$ROOT/scripts/verify-frontend-batch-mock-ui.mjs"
RESIDENT_PORTS="8000 8081 5173 8765"

log() { printf '[ui-frontend-batch-mock] %s\n' "$*"; }
fail() { printf '[ui-frontend-batch-mock] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[ui-frontend-batch-mock] SKIP: %s\n' "$*"; exit 0; }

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

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-frontend-batch-ui.XXXXXX")"
SHOT_DIR="$TMP_DIR/shots"
mkdir -p "$SHOT_DIR"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""
CHROME_DIR="$TMP_DIR/chrome-profile"
PROJECT_CODE="BM$(date +%H%M%S | tail -5)$$"
OPENAPI_FILE="$TMP_DIR/pay-openapi.json"

cat >"$OPENAPI_FILE" <<'JSON'
{
  "openapi": "3.0.0",
  "info": { "title": "pay", "version": "1.0.0" },
  "paths": {
    "/api/pay/orders": {
      "get": {
        "tags": ["pay"],
        "summary": "Query orders",
        "responses": {
          "200": {
            "description": "ok",
            "content": {
              "application/json": {
                "schema": { "type": "object" },
                "example": { "code": 0, "data": { "orders": [] } }
              }
            }
          }
        }
      }
    },
    "/api/pay/settlements": {
      "post": {
        "tags": ["pay"],
        "summary": "Create settlement",
        "responses": {
          "200": {
            "description": "ok",
            "content": {
              "application/json": {
                "schema": { "type": "object" },
                "example": { "code": 0, "data": { "settled": true } }
              }
            }
          }
        }
      }
    }
  }
}
JSON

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
    printf '[ui-frontend-batch-mock] kept temporary directory: %s\n' "$TMP_DIR"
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
  printf '[ui-frontend-batch-mock] timeout waiting for %s (%s)\n' "$label" "$url" >&2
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
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"批量 Mock UI smoke\"}" | jq -r '.id // empty')"
[[ -n "$project_id" ]] || fail "could not create the fixture project"

dev_env_id="$(api -X POST "$BASE/api/projects/$project_id/environments" \
  -d '{"code":"dev","name":"dev","production":false}' | jq -r '.id // empty')"
[[ -n "$dev_env_id" ]] || fail "could not seed the dev environment"
prod_env_id="$(api -X POST "$BASE/api/projects/$project_id/environments" \
  -d '{"code":"prod","name":"prod","production":true}' | jq -r '.id // empty')"
[[ -n "$prod_env_id" ]] || fail "could not seed the prod environment"

# The platform must accept the OpenAPI fixture before any UI assertion is blamed for it.
import_rows="$(command curl -sS -X POST "$BASE/api/projects/$project_id/http-rules/import/openapi/preview" \
  -F "file=@$OPENAPI_FILE;type=application/json" \
  -F "environmentId=$dev_env_id" \
  -F "onlyWithExample=false" \
  -F "includeMatchConditions=false" \
  -F "stripBasePath=false" | jq -r '.rows | length')"
[[ "$import_rows" -ge 2 ]] || fail "OpenAPI preview did not parse the fixture (rows=$import_rows)"
log "fixture ready: project=$project_id dev=$dev_env_id prod=$prod_env_id openapi_rows=$import_rows"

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
   UI_PROJECT="$PROJECT_CODE" UI_PROJECT_ID="$project_id" \
   UI_OPENAPI_FILE="$OPENAPI_FILE" UI_SHOT_DIR="$SHOT_DIR" \
   node "$NODE_SCRIPT" >"$TMP_DIR/ui-smoke.json" 2>"$TMP_DIR/ui-smoke.log"; then
  jq -c '{failures}' "$TMP_DIR/ui-smoke.json" 2>/dev/null || tail -5 "$TMP_DIR/ui-smoke.json"
  log "PASS: 批量 Mock 向导 S1~S4、试试调用、列表通配标识/加精确例外、批量加条件/改响应、冲突提示、草稿、接口清单与生产环境禁用全部通过"
else
  tail -60 "$TMP_DIR/ui-smoke.log" >&2 || true
  [[ "${KEEP_TEMP:-0}" == "1" ]] && log "screenshots kept in $SHOT_DIR"
  fail "CDP assertions failed (set KEEP_TEMP=1 to keep logs and screenshots)"
fi
