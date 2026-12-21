#!/usr/bin/env bash
# Production-build smoke: a real `vite build` must not ship the mock SDK's interception code,
# the project code, the environment, or the mock path whitelist.
#
# Runs entirely in a temp directory and only symlinks dependencies, so nothing is installed into
# the repository and no resident service (8081/5173) is touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="$ROOT/mock-frontend-sdk"
FRONTEND_MODULES="$ROOT/frontend/node_modules"
WORK="$(mktemp -d -t mock-sdk-build.XXXXXX)"
PASS=0
FAIL=0
# Configurable so this never collides with an onboarding E2E run or a developer's own 5199.
SMOKE_PORT="${SDK_SMOKE_PORT:-5298}"

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }

cleanup() {
  rm -rf "$WORK"
  # The port was proven free at startup, so anything still listening here belongs to this run.
  # An orphaned `vite` server otherwise blocks the next gate run for good.
  for pid in $(lsof -t -nP -iTCP:"$SMOKE_PORT" -sTCP:LISTEN 2>/dev/null); do kill "$pid" 2>/dev/null; done
}
trap cleanup EXIT

if [[ ! -d "$FRONTEND_MODULES/vite" ]]; then
  echo "vite not found in $FRONTEND_MODULES (run npm ci in frontend/ first)" >&2
  exit 1
fi
if lsof -nP -iTCP:"$SMOKE_PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "port $SMOKE_PORT is in use; pick SDK_SMOKE_PORT (resident services are never reused)" >&2
  exit 1
fi

mkdir -p "$WORK/node_modules" "$WORK/src"
ln -s "$FRONTEND_MODULES/vite" "$WORK/node_modules/vite"
ln -s "$SDK" "$WORK/node_modules/mock-frontend-sdk"

# The SDK is ESM-only, so a project without "type": "module" cannot require() it from
# vite.config.js. Real business projects hitting this get the same warning from `mockctl`.
cat > "$WORK/package.json" <<'JSON'
{ "name": "mock-sdk-build-smoke", "private": true, "type": "module" }
JSON

cat > "$WORK/index.html" <<'HTML'
<!doctype html><html><body><div id="app"></div><script type="module" src="/src/main.js"></script></body></html>
HTML

# The app itself is the usual wiring: plugin-provided config + installMockClient before first call.
cat > "$WORK/src/main.js" <<'JS'
import { installMockClient } from 'mock-frontend-sdk';
import mockConfig from 'virtual:mock-platform/config';

const handle = installMockClient(mockConfig);
window.__mockStatus = () => handle.getStatus();
window.__load = () => fetch('/api/pay/orders').then((r) => r.json());
JS

write_config() { # write_config <strategy>
  cat > "$WORK/vite.config.js" <<JS
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

export default defineConfig({
  plugins: [mockPlatformPlugin({
    productionStrategy: '$1',
    config: {
      enabled: true,
      projectCode: 'MOCKBUILD',
      envCode: 'dev',
      caseName: 'card-declined',
      cases: { 'POST /api/pay/orders': 'declined' },
      platformBase: 'http://127.0.0.1:8081',
      paths: ['/api/pay/orders', '/api/pay/**']
    }
  })]
});
JS
}

build() { # build <label> <strategy>
  write_config "$2"
  rm -rf "$WORK/dist"
  (cd "$WORK" && node node_modules/vite/bin/vite.js build --logLevel warn) >"$WORK/build-$1.log" 2>&1
}

assets() { find "$WORK/dist" -type f \( -name '*.js' -o -name '*.html' \) -print0 | xargs -0 cat; }

echo "== vite build with the SDK wired normally (productionStrategy: strip) =="
if ! build strip strip; then
  bad "vite build failed"
  tail -25 "$WORK/build-strip.log" | sed 's/^/    /'
else
  ok "vite build succeeded"
  out="$(assets)"
  [[ -n "$out" ]] || { bad "dist has no js/html assets"; }

  if [[ "$out" == *"platformDisabled"* || "$out" == *"crossOriginSkipped"* ]]; then
    bad "real SDK internals are still in the production bundle"
  else
    ok "SDK interception code is stripped from the bundle"
  fi
  if [[ "$out" == *"virtual:mock-platform"* ]]; then
    bad "virtual module id leaked into the bundle"
  else
    ok "virtual config module resolved at build time"
  fi
  if [[ "$out" == *"MOCKBUILD"* || "$out" == *"/api/pay/**"* || "$out" == *"'dev'"* ]]; then
    bad "project code / mock path whitelist leaked into the bundle"
  else
    ok "no project code or mock path whitelist in the bundle"
  fi
  # Case selection is the same class of leak: the header name, the chosen Case and the
  # sessionStorage key must all stay inside the dev-only SDK. So must the debug panel.
  if [[ "$out" == *"X-Mock-Case"* || "$out" == *"card-declined"* || "$out" == *"mock-frontend-sdk:case"* ]]; then
    bad "Case selection code or values leaked into the bundle"
  else
    ok "no Case header/selection in the bundle"
  fi
  if [[ "$out" == *"mock-panel-root"* || "$out" == *"Mock 调试台"* ]]; then
    bad "debug panel markup shipped to production"
  else
    ok "no debug panel in the bundle"
  fi
  if [[ "$out" == *"stripped"* ]]; then
    ok "bundle carries the no-op stub (installMockClient stays callable)"
  else
    bad "no-op stub missing: app call sites would throw"
  fi
  # The business URL stays untouched — it is the app's own code, not a rewrite.
  if [[ "$out" == *"/api/pay/orders"* && "$out" != *"/mock/MOCKBUILD"* ]]; then
    ok "app requests keep their real path; no /mock/{project} rewrite shipped"
  else
    bad "unexpected mock rewriting in the production bundle"
  fi
fi

echo "== productionStrategy: guard keeps the SDK but disables it at runtime =="
if ! build guard guard; then
  bad "vite build (guard) failed"
  tail -25 "$WORK/build-guard.log" | sed 's/^/    /'
else
  ok "vite build (guard) succeeded"
  out="$(assets)"
  if [[ "$out" == *"platformDisabled"* ]]; then
    ok "SDK kept in the bundle under guard"
  else
    bad "guard strategy unexpectedly stripped the SDK"
  fi
  if [[ "$out" == *"MOCKBUILD"* ]]; then
    bad "guard build still embeds the project code from the virtual module"
  else
    ok "guard build emits a disabled virtual config"
  fi
  if [[ "$out" == *"card-declined"* ]]; then
    bad "guard build still embeds the selected Case name"
  fi
  # The panel arrives through a dynamic import, so prove the bundler kept it reachable.
  if [[ "$out" == *"mock-panel-root"* ]]; then
    ok "debug panel stays wired under guard (a dev build can mount it)"
  else
    bad "debug panel missing from the guarded bundle: the dynamic import was dropped"
  fi
fi

echo "== dev server proxies through the plugin and never captures Vite's own paths =="
write_config dev
cat > "$WORK/serve.mjs" <<'MJS'
import { createServer } from 'vite';
const server = await createServer({ configFile: process.cwd() + '/vite.config.js', logLevel: 'warn',
  server: { port: Number(process.env.SMOKE_PORT), strictPort: true, host: '127.0.0.1' } });
await server.listen(Number(process.env.SMOKE_PORT));
console.log(`READY ${process.env.SMOKE_PORT}`);
MJS
# `exec` keeps $! pointing at node itself; without it the subshell is what gets killed and the
# vite server is orphaned holding the port.
(cd "$WORK" && exec env SMOKE_PORT="$SMOKE_PORT" node serve.mjs) >"$WORK/dev.log" 2>&1 &
DEV_PID=$!
dev_ready=0
for _ in $(seq 1 60); do
  if grep -q "READY $SMOKE_PORT" "$WORK/dev.log" 2>/dev/null; then dev_ready=1; break; fi
  kill -0 "$DEV_PID" 2>/dev/null || break
  sleep 0.5
done
if [[ "$dev_ready" != 1 ]]; then
  bad "vite dev server did not start"
  tail -25 "$WORK/dev.log" | sed 's/^/    /'
else
  ok "vite dev server started with the plugin"
  proxy_keys="$(cd "$WORK" && node -e "
    import('mock-frontend-sdk/vite').then(async (m) => {
      const plugin = m.mockPlatformPlugin({ config: { enabled: true, projectCode: 'MOCKBUILD', envCode: 'dev',
        caseName: 'card-declined', cases: { 'POST /api/pay/orders': 'declined' }, paths: ['/api/pay/**'] } });
      const out = plugin.config({ server: {} }, { command: 'serve' });
      const entries = Object.entries(out.server.proxy);
      console.log(entries.map(([key]) => key).join('\n'));
      // Rule entries are the ones rewritten to /mock/<project>; bootstrap entries are not.
      const rule = entries.filter(([, value]) => typeof value.rewrite === 'function');
      const boot = entries.filter(([, value]) => typeof value.rewrite !== 'function');
      console.log('RULEHEADERS ' + rule.map(([, v]) => JSON.stringify(v.headers || {})).join(' '));
      console.log('BOOTHEADERS ' + boot.map(([, v]) => JSON.stringify(v.headers || {})).join(' '));
    });")"
  if [[ "$proxy_keys" == *"api/mock-client/config"* ]]; then
    ok "plugin proxies the platform config endpoint (same origin, no CORS)"
  else
    bad "plugin did not proxy /api/mock-client/config"
  fi
  if [[ "$(printf '%s' "$proxy_keys" | grep '^RULEHEADERS' || true)" == *'"X-Mock-Env":"dev"'* ]] \
    && [[ "$(printf '%s' "$proxy_keys" | grep '^RULEHEADERS' || true)" == *'"X-Mock-Case":"card-declined"'* ]]; then
    ok "plugin proxy carries the Case marker header"
  else
    bad "plugin proxy is missing X-Mock-Case ($(printf '%s' "$proxy_keys" | grep '^RULEHEADERS' || echo none))"
  fi
  if [[ "$(printf '%s' "$proxy_keys" | grep '^BOOTHEADERS' || true)" == *"X-Mock-Case"* ]]; then
    bad "plugin put a fixed Case on a bootstrap entry, which would override the browser's own choice"
  else
    ok "bootstrap (/mock, config) entries stay Case-free so a per-tab selection wins"
  fi
  code=0
  for url in "/@vite/client" "/src/main.js"; do
    code="$(command curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$SMOKE_PORT$url")"
    if [[ "$code" == 200 ]]; then ok "dev server still serves $url"; else bad "$url returned $code (proxy captured Vite traffic)"; fi
  done
fi
kill "$DEV_PID" 2>/dev/null || true
wait "$DEV_PID" 2>/dev/null || true

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]] || exit 1
