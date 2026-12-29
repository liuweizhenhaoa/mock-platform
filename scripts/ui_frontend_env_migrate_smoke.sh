#!/usr/bin/env bash
# Isolated UI smoke for the console's「环境一键迁移向导」(preview gating -> conflicts -> execute).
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
NODE_SCRIPT="$ROOT/scripts/verify-env-migrate-ui.mjs"
H2_JAR="$HOME/.m2/repository/com/h2database/h2/2.2.224/h2-2.2.224.jar"
RESIDENT_PORTS="8000 8081 5173 8765"

log() { printf '[ui-env-migrate] %s\n' "$*"; }
fail() { printf '[ui-env-migrate] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[ui-env-migrate] SKIP: %s\n' "$*"; exit 0; }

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

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-env-migrate-ui.XXXXXX")"
SHOT_DIR="$TMP_DIR/shots"
mkdir -p "$SHOT_DIR"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""
CHROME_DIR="$TMP_DIR/chrome-profile"
PROJECT_CODE="EMW$(date +%H%M%S | tail -5)$$"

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
    printf '[ui-env-migrate] kept temporary directory: %s\n' "$TMP_DIR"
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
  printf '[ui-env-migrate] timeout waiting for %s (%s)\n' "$label" "$url" >&2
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
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb;AUTO_SERVER=TRUE" \
    >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!
wait_http "$BASE/api/ready" backend 240 || fail "backend did not become ready"

project_id="$(api -X POST "$BASE/api/projects" \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"迁移向导 UI smoke\"}" | jq -r '.id // empty')"
[[ -n "$project_id" ]] || fail "could not create the fixture project"

# The default environment is 'default'; seed rules into it (the wizard runs against it as source).
default_env_id="$(api "$BASE/api/projects/$project_id/environments" | jq -r '.[] | select(.code=="default") | .id')"
[[ -n "$default_env_id" ]] || fail "could not find the default environment"
stage_env_id="$(api -X POST "$BASE/api/projects/$project_id/environments" \
  -d '{"code":"stage","name":"stage","production":false}' | jq -r '.id // empty')"
[[ -n "$stage_env_id" ]] || fail "could not seed the stage environment"

http_rule() { # name path env_id
  api -X POST "$BASE/api/projects/$project_id/http-rules" \
    -d "{\"name\":\"$1\",\"path\":\"$2\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"priority\":0,\"enabled\":true,\"environmentId\":$3,\"permanent\":true}" \
    >/dev/null
}
http_rule "mig a" "/mig/a" "$default_env_id"
http_rule "mig b" "/mig/b" "$default_env_id"
http_rule "occupant" "/mig/a" "$stage_env_id"
api -X POST "$BASE/api/projects/$project_id/method-rules" \
  -d "{\"className\":\"com.example.Manual\",\"methodName\":\"run\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"ok\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$default_env_id,\"permanent\":true}" \
  >/dev/null
api -X POST "$BASE/api/projects/$project_id/method-rules" \
  -d "{\"className\":\"com.example.Probe\",\"methodName\":\"reported\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"ok\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$default_env_id,\"permanent\":true}" \
  >/dev/null

# Stamp the probe rule as annotation-reported the way the agent flow would (same H2 trick as the
# R9 acceptance script). If the h2 jar is missing the assertion falls back to no keep rows.
if [[ -f "$H2_JAR" ]]; then
  cat >"$TMP_DIR/seed.sql" <<'SQL'
UPDATE mock_method_rules SET source='ANNOTATION' WHERE class_name='com.example.Probe';
SQL
  if java -cp "$H2_JAR" org.h2.tools.RunScript \
      -url "jdbc:h2:file:$TMP_DIR/mockdb;AUTO_SERVER=TRUE" \
      -script "$TMP_DIR/seed.sql" -user sa -password '' >"$TMP_DIR/h2.log" 2>&1; then
    log "probe rule stamped as ANNOTATION"
  else
    tail -5 "$TMP_DIR/h2.log" >&2 || true
    fail "could not stamp the annotation rule"
  fi
else
  fail "missing $H2_JAR for the annotation stamp"
fi

# The platform must agree the fixture looks like the wizard's expectations before UI assertions.
moved_expect="$(api "$BASE/api/environments/$default_env_id/migrate" \
  -X POST -d '{"targetCode":"stage","dryRun":true}' | jq -r '[.migratedHttp, .migratedMethod, .excluded.annotationMethodRules, (.conflicts | length)] | join(",")')"
[[ "$moved_expect" == "2,1,1,1" ]] || fail "fixture preview unexpected: $moved_expect"
log "fixture ready: project=$project_id default=$default_env_id stage=$stage_env_id"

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
   UI_PROJECT="$PROJECT_CODE" UI_PROJECT_ID="$project_id" UI_SHOT_DIR="$SHOT_DIR" \
   node "$NODE_SCRIPT" >"$TMP_DIR/ui-smoke.json" 2>"$TMP_DIR/ui-smoke.log"; then
  jq -c '{failures}' "$TMP_DIR/ui-smoke.json" 2>/dev/null || tail -5 "$TMP_DIR/ui-smoke.json"
  log "PASS: 迁移向导 预览门槛/生产拒绝/遮蔽冲突/留守说明/改码重锁/执行迁移与接口复核 全部通过"
else
  tail -60 "$TMP_DIR/ui-smoke.log" >&2 || true
  [[ "${KEEP_TEMP:-0}" == "1" ]] && log "screenshots kept in $SHOT_DIR"
  fail "CDP assertions failed (set KEEP_TEMP=1 to keep logs and screenshots)"
fi
