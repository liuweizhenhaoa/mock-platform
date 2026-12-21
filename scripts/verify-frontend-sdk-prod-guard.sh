#!/usr/bin/env bash
# End-to-end gate for the frontend SDK's production defenses and runtime environment guard.
#
# It follows the docs from scratch in an isolated temp directory: `mockctl frontend init` against a
# temporary platform backend (random loopback port + temp H2 database), `npm i -D file:<sdk>`, the
# Vite plugin + `installMockClient(mockConfig)`. Then it drives headless Chrome over CDP to prove:
#   1. dev mode intercepts the whitelisted path when `enabled: true` (rewrites to /mock/SDKGUARD/...,
#      sends X-Mock-Env + X-Mock-Case, answers the selected Case);
#   2. non-mock same-origin paths and cross-origin URLs pass through untouched;
#   3. `updateConfig({enabled:false})` detaches the SDK and the same URL reaches the real backend;
#   4. a real `vite build` (default productionStrategy: strip) yields a bundle with no mock markers,
#      and serving that dist lets GET/POST reach the real backend unchanged — no `/mock` path, no
#      X-Mock-Env / X-Mock-Case, no platform config fetch — with browser + server capture as evidence.
#
# Everything runs on random loopback ports; the resident 8081/5173 are never contacted, restarted or
# re-pointed, and the temp directory is always removed. JSONL captures stay under
# logs/verify-sdk-prod-guard-evidence/ for inspection.
#
# Optional knobs:
#   UI_BROWSER          explicit Chrome/Chromium path
#   UI_REQUIRE_BROWSER=1  fail instead of SKIP when Chrome is missing
#   KEEP_TEMP=1         keep the temporary directory
#   GUARD_EVIDENCE_DIR  override the evidence directory
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
SDK="$ROOT/mock-frontend-sdk"
VITE_BIN="$ROOT/frontend/node_modules/vite/bin/vite.js"
NODE_SCRIPT="$ROOT/scripts/verify-frontend-sdk-prod-guard.mjs"
RESIDENT_PORTS="8000 8081 5173 8765 8767"
PROJECT_CODE="SDKGUARD"
EVIDENCE_DIR="${GUARD_EVIDENCE_DIR:-$ROOT/logs/verify-sdk-prod-guard-evidence}"

PASS=0
FAIL=0

log() { printf '[sdk-prod-guard] %s\n' "$*"; }
fail() { printf '[sdk-prod-guard] FAIL: %s\n' "$*" >&2; exit 1; }
skip() { printf '[sdk-prod-guard] SKIP: %s\n' "$*"; exit 0; }
pass_check() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad_check() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s %s\n' "$1" "${2:-}"; }

for tool in node java curl jq python3 npm; do
  command -v "$tool" >/dev/null 2>&1 || fail "missing required tool: $tool"
done
[[ -f "$JAR" ]] || fail "missing $JAR; run: mvn -DskipTests package"
[[ -f "$VITE_BIN" ]] || fail "missing $VITE_BIN; run: cd frontend && npm ci"
[[ -f "$NODE_SCRIPT" ]] || fail "missing $NODE_SCRIPT"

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

PLATFORM_PORT="$(pick_port "")"
DEV_PORT="$(pick_port "$PLATFORM_PORT")"
PROD_PORT="$(pick_port "$PLATFORM_PORT $DEV_PORT")"
REAL_PORT="$(pick_port "$PLATFORM_PORT $DEV_PORT $PROD_PORT")"
THIRD_PORT="$(pick_port "$PLATFORM_PORT $DEV_PORT $PROD_PORT $REAL_PORT")"
CDP_DEV_PORT="$(pick_port "$PLATFORM_PORT $DEV_PORT $PROD_PORT $REAL_PORT $THIRD_PORT")"
CDP_PROD_PORT="$(pick_port "$PLATFORM_PORT $DEV_PORT $PROD_PORT $REAL_PORT $THIRD_PORT $CDP_DEV_PORT")"
BASE="http://127.0.0.1:$PLATFORM_PORT"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-sdk-prod-guard.XXXXXX")"
APP="$TMP_DIR/app"
BACKEND_PID=""
VITE_PID=""
CHROME_PID=""
CHROME_DIR=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  stop_chrome || true
  stop_vite || true
  pkill -f "$APP" >/dev/null 2>&1 || true
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[sdk-prod-guard] kept temporary directory: %s\n' "$TMP_DIR"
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
  printf '[sdk-prod-guard] timeout waiting for %s (%s)\n' "$label" "$url" >&2
  return 1
}

wait_ready() {
  local base="$1" tries="${2:-240}" i=0
  while (( i < tries )); do
    if curl -fsS --max-time 2 "$base/api/ready" 2>/dev/null | jq -e '.status == "READY"' >/dev/null 2>&1; then
      return 0
    fi
    i=$((i + 1))
    sleep 0.5
  done
  return 1
}

api() { command curl -sS -H 'Content-Type: application/json' "$@"; }

start_chrome() {
  local port="$1" dir="$2"
  CHROME_DIR="$dir"
  "$BROWSER" \
    --headless=new \
    --disable-gpu \
    --no-first-run \
    --no-default-browser-check \
    --remote-debugging-port="$port" \
    --user-data-dir="$CHROME_DIR" \
    about:blank >"$TMP_DIR/chrome-$port.log" 2>&1 &
  CHROME_PID=$!
  wait_http "http://127.0.0.1:$port/json/version" "Chrome CDP" 120 || fail "Chrome did not expose CDP on $port"
}

stop_chrome() {
  if [[ -n "${CHROME_PID:-}" ]]; then
    kill "$CHROME_PID" >/dev/null 2>&1 || true
    wait "$CHROME_PID" >/dev/null 2>&1 || true
    CHROME_PID=""
  fi
  if [[ -n "${CHROME_DIR:-}" ]]; then
    pkill -f "user-data-dir=$CHROME_DIR" >/dev/null 2>&1 || true
    CHROME_DIR=""
  fi
}

stop_vite() {
  if [[ -n "${VITE_PID:-}" ]]; then
    kill "$VITE_PID" >/dev/null 2>&1 || true
    wait "$VITE_PID" >/dev/null 2>&1 || true
    VITE_PID=""
  fi
}

rm -rf "$EVIDENCE_DIR"
mkdir -p "$EVIDENCE_DIR" "$APP/src"

log "ports: platform=$PLATFORM_PORT dev=$DEV_PORT prod=$PROD_PORT real=$REAL_PORT third=$THIRD_PORT cdp=$CDP_DEV_PORT/$CDP_PROD_PORT"
log "isolated backend -> $BASE (temp H2: $TMP_DIR/db-platform)"
env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PLATFORM_PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/db-platform" \
    >"$TMP_DIR/platform.log" 2>&1 &
BACKEND_PID=$!
wait_ready "$BASE" || { tail -40 "$TMP_DIR/platform.log" >&2; fail "isolated platform did not become ready"; }

project_id="$(api -X POST "$BASE/api/projects" \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"SDK production guard gate\"}" | jq -r '.id // empty')"
[[ -n "$project_id" ]] || fail "could not create project $PROJECT_CODE"
env_id="$(api -X POST "$BASE/api/projects/$project_id/environments" \
  -d '{"code":"dev","name":"dev","production":false}' | jq -r '.id // empty')"
[[ -n "$env_id" ]] || fail "could not create dev environment"

seed_rule() { # seed_rule <name> <method> <priority> <case-label> [matchCase]
  local name="$1" method="$2" priority="$3" case_label="$4" match_case="${5:-}"
  local body id
  body="$(jq -nc --arg method "$method" --arg case "$case_label" '{source:"mock",case:$case,method:$method}')"
  id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -d "$(jq -nc \
    --argjson env "$env_id" --arg name "$name" --arg path "/api/pay/orders" --arg method "$method" \
    --argjson pri "$priority" --arg body "$body" --arg matchCase "$match_case" \
    '{name:$name,path:$path,method:$method,statusCode:200,contentType:"application/json",
      responseBody:$body,environmentId:$env,permanent:true,priority:$pri,enabled:true}
     + (if $matchCase == "" then {} else {matchHeaders:{("X-Mock-Case"):$matchCase}} end)')" \
    | jq -r '.id // empty')"
  [[ -n "$id" ]] || fail "could not seed rule $name"
  printf '%s' "$id"
}

fallback_id="$(seed_rule pay-orders-fallback GET 0 fallback "")"
declined_id="$(seed_rule pay-orders-declined GET 20 declined "declined")"
log "fixture ready: project=$project_id env=$env_id rules=$fallback_id/$declined_id"

config_json="$(api "$BASE/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=dev")"
jq -e '.enabled == true and ((.paths // []) | index("/api/pay/orders") != null)' <<<"$config_json" >/dev/null \
  || fail "platform config endpoint did not advertise /api/pay/orders: $config_json"

# ---------------------------------------------------------------------------------------------
# Docs steps 1-4: init -> install -> Vite plugin -> entry SDK
# ---------------------------------------------------------------------------------------------
cat > "$APP/package.json" <<'EOF'
{
  "name": "sdk-prod-guard-app",
  "private": true,
  "type": "module",
  "scripts": {
    "dev": "vite",
    "build": "vite build",
    "preview": "vite preview"
  }
}
EOF

log "docs step 1: mockctl frontend init $PROJECT_CODE --env dev"
MOCK_BASE_URL="$BASE" python3 "$ROOT/bin/mockctl" --base-url "$BASE" \
  frontend init "$PROJECT_CODE" --env dev --out "$APP" --sdk-path "$SDK" \
  >"$TMP_DIR/mockctl-init.log" 2>&1 || { tail -40 "$TMP_DIR/mockctl-init.log" >&2; fail "mockctl frontend init failed"; }
[[ -f "$APP/mock.config.json" ]] || fail "mockctl frontend init did not write mock.config.json"
if jq -e '.enabled == true and .projectCode == "SDKGUARD" and .envCode == "dev"
    and .platformBase == "" and .devGuards == true and .fallbackOn404 == true
    and ((.paths // []) | index("/api/pay/orders") != null)' "$APP/mock.config.json" >/dev/null; then
  pass_check "docs step 1: mockctl frontend init generated mock.config.json from real platform rules"
else
  bad_check "docs step 1: mockctl frontend init generated mock.config.json from real platform rules" \
    "$(jq -c '{enabled,projectCode,envCode,platformBase,devGuards,fallbackOn404,paths}' "$APP/mock.config.json")"
fi
# Pick the declined Case so the dev run also proves X-Mock-Case delivery; every other field stays as
# generated by `frontend init`.
jq '.caseName = "declined"' "$APP/mock.config.json" >"$TMP_DIR/mock.config.json"
mv "$TMP_DIR/mock.config.json" "$APP/mock.config.json"

log "docs step 2: npm i -D file:$SDK"
if (cd "$APP" && npm i -D --no-audit --no-fund "file:$SDK" >"$TMP_DIR/npm-install.log" 2>&1); then
  pass_check "docs step 2: npm i -D file:<sdk> installed the local package"
else
  tail -40 "$TMP_DIR/npm-install.log" >&2
  fail "npm install of the local SDK failed"
fi
[[ -f "$APP/node_modules/mock-frontend-sdk/package.json" ]] || fail "SDK is missing from app/node_modules"
# The minimal app borrows the repo's installed Vite (the docs assume an existing Vite project).
ln -sfn "$ROOT/frontend/node_modules/vite" "$APP/node_modules/vite"

log "docs step 3: Vite plugin (SDK route: proxyRulePaths:false) + generated mock.config.json"
cat > "$APP/vite.config.js" <<EOF
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

export default defineConfig({
  plugins: [mockPlatformPlugin({
    proxyRulePaths: false,
    target: '$BASE'
  })],
  server: {
    host: '127.0.0.1',
    port: $DEV_PORT,
    strictPort: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:$REAL_PORT',
        changeOrigin: true
      }
    }
  }
});
EOF

log "docs step 4: entry installMockClient(mockConfig) from virtual:mock-platform/config"
cat > "$APP/index.html" <<'EOF'
<!doctype html>
<html lang="en">
  <head>
    <meta charset="utf-8" />
    <title>SDK guard app</title>
  </head>
  <body>
    <div id="app">loading</div>
    <script type="module" src="/src/main.js"></script>
  </body>
</html>
EOF

cat > "$APP/src/main.js" <<'EOF'
import { installMockClient } from 'mock-frontend-sdk';
import mockConfig from 'virtual:mock-platform/config';

const handle = installMockClient(mockConfig);

window.__appErrors = [];
window.addEventListener('error', (event) => {
  window.__appErrors.push(String(event.message || event.error || event));
});
window.addEventListener('unhandledrejection', (event) => {
  const reason = event.reason;
  window.__appErrors.push(String(reason && reason.message ? reason.message : reason));
});

window.__mockHandle = handle;

window.__appFetch = async (url, init) => {
  const response = await fetch(url, init);
  const text = await response.text();
  let body = text;
  try {
    body = JSON.parse(text);
  } catch {
    // keep the raw text
  }
  return {
    status: response.status,
    body,
    headers: {
      realBackend: response.headers.get('X-Real-Backend'),
      thirdParty: response.headers.get('X-Third-Party')
    }
  };
};

window.__appUpdate = async (patch) => {
  handle.updateConfig({ ...handle.config(), ...patch });
  await handle.ready;
  await new Promise((resolve) => setTimeout(resolve, 60));
  return handle.getStatus();
};

window.__appReady = (async () => {
  await handle.ready;
  await new Promise((resolve) => setTimeout(resolve, 60));
  const status = handle.getStatus();
  document.getElementById('app').textContent = `ready: enabled=${status.enabled}`;
  window.__appBooted = true;
  return status;
})();
EOF

run_harness() { # run_harness <mode> <appUrl> <cdpUrl>
  local mode="$1" app="$2" cdp_url="$3"
  local out="$TMP_DIR/harness-$mode.json" err="$TMP_DIR/harness-$mode.err" count=0 ok name detail
  if ! GUARD_MODE="$mode" GUARD_APP="$app" GUARD_CDP="$cdp_url" \
      GUARD_REAL_PORT="$REAL_PORT" GUARD_THIRD_PORT="$THIRD_PORT" \
      GUARD_EVIDENCE_DIR="$EVIDENCE_DIR" GUARD_PROJECT="$PROJECT_CODE" \
      GUARD_PROD_PORT="$PROD_PORT" GUARD_DIST_DIR="$APP/dist" \
      node "$NODE_SCRIPT" >"$out" 2>"$err"; then
    tail -40 "$err" >&2 || true
    fail "browser harness failed in $mode mode"
  fi
  while IFS=$'\t' read -r ok name detail; do
    [[ -n "$name" ]] || continue
    count=$((count + 1))
    if [[ "$ok" == "true" ]]; then
      pass_check "$name"
    else
      bad_check "$name" "${detail:0:500}"
    fi
  done < <(jq -r '.checks[] | [(.ok | tostring), .name, ((.detail // "") | tojson)] | @tsv' "$out")
  [[ "$count" -gt 0 ]] || { cat "$err" >&2; fail "browser harness returned no checks in $mode mode"; }
}

# ---------------------------------------------------------------------------------------------
# Dev mode: interception + pass-through + runtime guard
# ---------------------------------------------------------------------------------------------
log "dev server on http://127.0.0.1:$DEV_PORT -> real backend http://127.0.0.1:$REAL_PORT"
(
  cd "$APP"
  exec node "$VITE_BIN" --host 127.0.0.1 --port "$DEV_PORT" --strictPort >"$TMP_DIR/vite-dev.log" 2>&1
) &
VITE_PID=$!
wait_http "http://127.0.0.1:$DEV_PORT/" "vite dev" 120 || { tail -60 "$TMP_DIR/vite-dev.log" >&2; fail "vite dev did not start"; }

start_chrome "$CDP_DEV_PORT" "$TMP_DIR/chrome-dev"
log "dev assertions (headless Chrome over CDP)"
run_harness dev "http://127.0.0.1:$DEV_PORT" "http://127.0.0.1:$CDP_DEV_PORT"
stop_chrome
stop_vite

# ---------------------------------------------------------------------------------------------
# Production build: vite build + static server
# ---------------------------------------------------------------------------------------------
log "production build: vite build (default productionStrategy: strip)"
if (cd "$APP" && node "$VITE_BIN" build >"$TMP_DIR/vite-build.log" 2>&1); then
  [[ -f "$APP/dist/index.html" ]] || fail "vite build produced no dist/index.html"
  pass_check "prod: vite build completed and emitted dist/index.html"
else
  tail -60 "$TMP_DIR/vite-build.log" >&2
  fail "vite build failed"
fi

start_chrome "$CDP_PROD_PORT" "$TMP_DIR/chrome-prod"
log "production assertions against http://127.0.0.1:$PROD_PORT (static dist + /api proxy to real backend)"
run_harness prod "http://127.0.0.1:$PROD_PORT" "http://127.0.0.1:$CDP_PROD_PORT"
stop_chrome

# ---------------------------------------------------------------------------------------------
# Evidence summary (full JSONL files stay in EVIDENCE_DIR)
# ---------------------------------------------------------------------------------------------
log "evidence directory: $EVIDENCE_DIR"
for name in dev-browser-network.jsonl dev-browser-responses.jsonl dev-real-backend.jsonl dev-third-party.jsonl \
    prod-browser-network.jsonl prod-browser-responses.jsonl prod-real-backend.jsonl prod-third-party.jsonl prod-static-server.jsonl; do
  if [[ -f "$EVIDENCE_DIR/$name" ]]; then
    log "  $name ($(wc -l < "$EVIDENCE_DIR/$name" | tr -d ' ') lines)"
  fi
done
dev_mocked="$(jq -rc 'select(.url|contains("probe=dev-hit")) | {method: .method, url: .url, mockHeaders: ((.headers // {}) | with_entries(select(.key | ascii_downcase | startswith("x-mock"))))}' "$EVIDENCE_DIR/dev-browser-network.jsonl" | tr '\n' ' ')"
dev_passthrough="$(jq -rc 'select(.url|contains("probe=dev-real")) | {method: .method, url: .url, mockHeaders: ((.headers // {}) | with_entries(select(.key | ascii_downcase | startswith("x-mock"))))}' "$EVIDENCE_DIR/dev-browser-network.jsonl" | tr '\n' ' ')"
prod_browser="$(jq -rc 'select(.url|contains("probe=prod-")) | {method: .method, url: .url, mockHeaders: ((.headers // {}) | with_entries(select(.key | ascii_downcase | startswith("x-mock"))))}' "$EVIDENCE_DIR/prod-browser-network.jsonl" | tr '\n' ' ')"
prod_backend="$(jq -rc 'select(.url|contains("probe=prod-")) | {method: .method, url: .url, mockHeaders: ((.headers // {}) | with_entries(select(.key | ascii_downcase | startswith("x-mock"))))}' "$EVIDENCE_DIR/prod-real-backend.jsonl" | tr '\n' ' ')"
log "capture dev mocked: $dev_mocked"
log "capture dev pass-through: $dev_passthrough"
log "capture prod browser: $prod_browser"
log "capture prod backend: $prod_backend"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
