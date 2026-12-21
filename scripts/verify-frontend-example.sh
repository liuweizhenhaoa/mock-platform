#!/usr/bin/env bash
# Example-project gate: the shipped `examples/basic-vite` must actually run with the files it
# contains — one config source for plugin and SDK, same-origin proxying, a real /api fall-through,
# and a production build that ships no interception code. Read-only against the platform.
#
# Dependencies are symlinked from frontend/node_modules, so no network install happens here, and the
# run happens on a copy so the repository never gains node_modules/dist.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="$ROOT/mock-frontend-sdk"
EXAMPLE="$SDK/examples/basic-vite"
FRONTEND_MODULES="$ROOT/frontend/node_modules"
BASE="${BASE_URL:-http://localhost:8081}"
WORK="$(mktemp -d -t mock-fe-example.XXXXXX)"
PASS=0
FAIL=0
SKIP=0
DEV_PID=""
BACKEND_PID=""
# The example's own ports; overridable so a developer's 5398/5399 never blocks the gate.
DEV_PORT="${EXAMPLE_DEV_PORT:-5399}"
BACKEND_PORT="${EXAMPLE_BACKEND_PORT:-5398}"

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
stop() {
  [[ -n "$DEV_PID" ]] && kill "$DEV_PID" 2>/dev/null
  [[ -n "$BACKEND_PID" ]] && kill "$BACKEND_PID" 2>/dev/null
  # Both ports were proven free at startup, so anything still listening here belongs to this run.
  for port in "$DEV_PORT" "$BACKEND_PORT"; do
    for pid in $(lsof -t -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null); do kill "$pid" 2>/dev/null; done
  done
  wait 2>/dev/null || true
}
cleanup() { stop; rm -rf "$WORK"; }
trap cleanup EXIT

if [[ ! -d "$FRONTEND_MODULES/vite" ]]; then
  echo "vite not found in $FRONTEND_MODULES (run npm ci in frontend/ first)" >&2
  exit 1
fi
for port in "$DEV_PORT" "$BACKEND_PORT"; do
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "port $port is in use; set EXAMPLE_DEV_PORT / EXAMPLE_BACKEND_PORT" >&2
    exit 1
  fi
done
if ! command curl -sf "$BASE/api/health" >/dev/null 2>&1; then
  echo "platform $BASE is not answering /api/health (the example targets it by default)" >&2
  exit 1
fi

cp -R "$EXAMPLE" "$WORK/example"
APP="$WORK/example"
mkdir -p "$APP/node_modules"
ln -s "$FRONTEND_MODULES/vite" "$APP/node_modules/vite"
ln -s "$SDK" "$APP/node_modules/mock-frontend-sdk"

echo "== Shipped files are self-consistent =="
for f in package.json mock.config.json vite.config.js index.html src/main.js backend.mjs README.md; do
  if [[ -f "$EXAMPLE/$f" ]]; then ok "example ships $f"; else bad "example is missing $f"; fi
done

normalized="$(cd "$APP" && node -e "
  Promise.all([import('mock-frontend-sdk/config'), import('node:fs')]).then(([m, fs]) => {
    const c = m.validateConfig(JSON.parse(fs.readFileSync('mock.config.json', 'utf8')));
    console.log('enabled=' + c.enabled);
    console.log('projectCode=' + c.projectCode);
    console.log('envCode=' + c.envCode);
    console.log('platformBase=' + c.platformBase);
    console.log('devGuards=' + c.devGuards);
    console.log('fallbackOn404=' + c.fallbackOn404);
    console.log('paths=' + (c.paths || []).slice().sort().join(','));
  });" 2>&1)"
if [[ "$normalized" == enabled=true* ]]; then
  ok "mock.config.json passes the SDK's own validateConfig"
else
  bad "mock.config.json rejected by validateConfig (got: ${normalized:0:160})"
fi
field() { sed -n "s/^$1=//p" <<< "$normalized" | head -1; }
check_eq "projectCode is DEMO" "$(field projectCode)" "DEMO"
check_eq "envCode is dev" "$(field envCode)" "dev"
check_eq "platformBase stays same-origin" "$(field platformBase)" ""
check_eq "dev guards stay on" "$(field devGuards)" "true"
check_eq "MISS falls back to the real backend" "$(field fallbackOn404)" "true"

# The example claims its path list came from the platform; verify the claim instead of trusting it.
# A fresh or isolated instance has no DEMO rules at all, and an empty answer must not read as
# "the example is wrong" — that would make the gate lie about a healthy example. So the cross-check
# only runs when the platform actually serves something for DEMO/dev.
live="$(command curl -s "$BASE/api/mock-client/config?projectCode=DEMO&envCode=dev" \
  | python3 -c 'import sys,json;print(",".join(sorted(json.load(sys.stdin).get("paths",[]))))')"
if [[ -z "$live" ]]; then
  SKIP=1
  echo "  [SKIP] platform cross-check ($BASE serves no DEMO/dev rules; nothing to compare against)"
else
  # Direction matters. The example is a minimal demo, not a mirror of the project, so platform
  # rules it leaves out are fine. What must never happen is the example pointing at paths the
  # project does not serve: then the copied config mocks nothing and the integrator blames the SDK.
  example_paths="$(field paths)"
  dead=''
  IFS=',' read -r -a want_paths <<< "$example_paths"
  for p in "${want_paths[@]}"; do
    [[ ",$live," == *",$p,"* ]] || dead="$dead $p"
  done
  if [[ -n "$dead" ]]; then
    bad "example mocks paths the platform does not serve:$dead (platform: $live)"
  else
    ok "every example path is served by the platform ($example_paths)"
  fi
fi

echo "== Syntax of the files an integrator copies =="
cp "$APP/src/main.js" "$WORK/main-check.mjs"
cp "$APP/vite.config.js" "$WORK/vite-check.mjs"
if node --check "$WORK/main-check.mjs" >"$WORK/syn.log" 2>&1; then ok "src/main.js parses"; else bad "src/main.js syntax"; sed -n '1,6p' "$WORK/syn.log" | sed 's/^/    /'; fi
if node --check "$WORK/vite-check.mjs" >"$WORK/syn2.log" 2>&1; then ok "vite.config.js parses"; else bad "vite.config.js syntax"; sed -n '1,6p' "$WORK/syn2.log" | sed 's/^/    /'; fi
if node --check "$APP/backend.mjs" >"$WORK/syn3.log" 2>&1; then ok "backend.mjs parses"; else bad "backend.mjs syntax"; fi

echo "== Plugin wiring from the example config (SDK route) =="
wiring="$(cd "$APP" && node -e "
  Promise.all([import('mock-frontend-sdk/vite'), import('node:fs')]).then(([m, fs]) => {
    const cfg = JSON.parse(fs.readFileSync('mock.config.json', 'utf8'));
    const plugin = m.mockPlatformPlugin({ proxyRulePaths: false, config: cfg });
    const out = plugin.config({ server: {} }, { command: 'serve' });
    console.log(Object.keys(out.server.proxy).join('\n'));
  });" 2>&1)"
if [[ "$wiring" == *"/api/mock-client/config"* ]]; then
  ok "plugin proxies the platform config endpoint (browser never goes cross-origin)"
else
  bad "config endpoint not proxied (keys: ${wiring:0:160})"
fi
if [[ "$wiring" == *"/mock"* ]]; then ok "plugin proxies the /mock prefix"; else bad "/mock prefix missing"; fi
for internal in '@vite' 'src' 'node_modules'; do
  if grep -qE "^/?(\\^/)?$internal([/ ]|\$)" <<< "$wiring"; then
    bad "proxy captured Vite's own path /$internal"
  else
    ok "proxy leaves Vite's own path /$internal alone"
  fi
done

echo "== Dev server serves the example and keeps /api on the real backend =="
# Written inside the app copy: Node resolves bare specifiers from the module's real path, so a
# launcher living outside the project would not see node_modules/vite.
cat > "$APP/serve.mjs" <<MJS
import { createServer } from 'vite';
const server = await createServer({
  configFile: process.cwd() + '/vite.config.js',
  root: process.cwd(),
  logLevel: 'warn',
  server: { port: Number(process.env.DEV_PORT), strictPort: true, host: '127.0.0.1' }
});
await server.listen(Number(process.env.DEV_PORT));
console.log('READY ' + process.env.DEV_PORT);
MJS
# `exec` keeps $! pointing at node itself; without it the subshell dies and node is orphaned.
(cd "$APP" && exec env EXAMPLE_BACKEND_PORT="$BACKEND_PORT" node backend.mjs) >"$WORK/backend.log" 2>&1 &
BACKEND_PID=$!
(cd "$APP" && exec env DEV_PORT="$DEV_PORT" node serve.mjs) >"$WORK/dev.log" 2>&1 &
DEV_PID=$!
dev_ready=0
for _ in $(seq 1 60); do
  grep -q "READY $DEV_PORT" "$WORK/dev.log" 2>/dev/null && { dev_ready=1; break; }
  kill -0 "$DEV_PID" 2>/dev/null || break
  sleep 0.5
done
if [[ "$dev_ready" != 1 ]]; then
  bad "example dev server did not start"
  tail -25 "$WORK/dev.log" | sed 's/^/    /'
else
  ok "example dev server started on $DEV_PORT"
  code="$(command curl -s -o "$WORK/proxied.json" -w '%{http_code}' \
    "http://127.0.0.1:$DEV_PORT/api/mock-client/config?projectCode=DEMO&envCode=dev")"
  if [[ "$code" == 200 ]] && grep -q '"enabled":true' "$WORK/proxied.json"; then
    ok "config endpoint is readable through the dev server (this is the CORS-free route)"
  else
    bad "proxied config read returned $code: $(head -c 140 "$WORK/proxied.json")"
  fi
  for url in "/@vite/client" "/src/main.js" "/index.html"; do
    code="$(command curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$DEV_PORT$url")"
    check_eq "dev server still serves $url" "$code" 200
  done
  code="$(command curl -s -o "$WORK/real.json" -w '%{http_code}' "http://127.0.0.1:$DEV_PORT/api/real-only")"
  if [[ "$code" == 200 ]] && grep -q 'real-backend' "$WORK/real.json"; then
    ok "unmocked /api reaches the example real backend"
  else
    bad "/api/real-only did not reach the real backend ($code: $(head -c 120 "$WORK/real.json"))"
  fi
  code="$(command curl -s -o /dev/null -w '%{http_code}' -H 'Origin: http://localhost:3000' \
    "http://127.0.0.1:$DEV_PORT/api/mock-client/config?projectCode=DEMO&envCode=dev")"
  check_eq "a page on another loopback port needs no CORS change through the proxy" "$code" 200
fi

echo "== Production build of the example ships no interception code =="
rm -rf "$APP/dist"
if ! (cd "$APP" && node node_modules/vite/bin/vite.js build --logLevel warn) >"$WORK/build.log" 2>&1; then
  bad "example vite build failed"
  tail -25 "$WORK/build.log" | sed 's/^/    /'
else
  ok "example builds for production"
  out="$(find "$APP/dist" -type f \( -name '*.js' -o -name '*.html' \) -print0 | xargs -0 cat)"
  if [[ -n "$out" ]]; then ok "dist has assets"; else bad "dist is empty"; fi
  # Markers that only exist inside the SDK implementation (not in application code that merely
  # reads getStatus()), so a hit means real interception code shipped.
  shipped=''
  for marker in platformDisabled crossOriginSkipped sensitiveHeadersStripped 'X-Mock-Env' 'X-Mock-Case' \
                  'mock-frontend-sdk:case' 'SDK 已锁定'; do
    [[ "$out" == *"$marker"* ]] && shipped="$shipped $marker"
  done
  if [[ -n "$shipped" ]]; then
    bad "SDK interception code shipped in the example build ($shipped)"
  else
    ok "SDK interception code stripped from the example build"
  fi
  if [[ "$out" == *"virtual:mock-platform"* || "$out" == *"/mock/DEMO"* ]]; then
    bad "virtual module id or mock rewrite prefix leaked into dist"
  else
    ok "no mock plumbing in dist"
  fi
  if [[ "$out" == *"stripped"* ]]; then ok "no-op stub keeps installMockClient callable"; else bad "no-op stub missing"; fi
fi

echo "== Nothing outlives the gate =="
stop
leftover=''
for port in "$DEV_PORT" "$BACKEND_PORT"; do
  lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1 && leftover="$leftover $port"
done
if [[ -n "$leftover" ]]; then bad "still listening after cleanup:$leftover"; else ok "example dev/backend ports released"; fi
if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then
  ok "resident platform still healthy (gate is read-only)"
else
  bad "platform $BASE stopped answering"
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL SKIP=${SKIP:-0}"
[[ "$FAIL" -eq 0 ]] || exit 1
