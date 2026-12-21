#!/usr/bin/env bash
# Case gate (阶段 1): one interface, several Cases, switched from mock.config.json / the SDK handle,
# expressed with the platform's EXISTING condition model (a header condition on X-Mock-Case + a
# priority bump). If this passes, the "no backend change needed for phase 1" claim is true, and the
# SDK really sends the header the platform really reads.
#
# Writes throwaway rules through the platform API (same as verify-all.sh) and deletes them again; the
# resident service is never restarted and its own data is never edited.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="$ROOT/mock-frontend-sdk"
BASE="${BASE_URL:-http://localhost:8081}"
PROJECT_CODE="${MOCK_PROJECT:-DEMO}"
WORK="$(mktemp -d -t mock-cases.XXXXXX)"
PASS=0
FAIL=0
SKIP=0
COOKIE_JAR="$WORK/cookies"
CREATED=()

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
api() { command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"; }
cleanup() {
  for id in "${CREATED[@]:-}"; do
    [[ -n "$id" && "$id" != "null" ]] && api -X DELETE "$BASE/api/http-rules/$id" >/dev/null 2>&1
  done
  rm -rf "$WORK"
}
trap cleanup EXIT

if ! command curl -sf "$BASE/api/health" >/dev/null 2>&1; then
  echo "platform $BASE is not answering /api/health" >&2
  exit 1
fi
if ! command curl -sf "$BASE/api/ready" | grep -q '"status":"READY"'; then
  echo "platform $BASE is not READY" >&2
  exit 1
fi

echo "== Platform can express a Case with today's condition model =="
project_id="$(api "$BASE/api/projects" | jq -r --arg code "$PROJECT_CODE" \
  '.[] | select(.code==$code) | .id' | head -1)"
if [[ -z "$project_id" || "$project_id" == "null" ]]; then
  echo "project $PROJECT_CODE not found on $BASE" >&2
  exit 1
fi
env_json="$(api "$BASE/api/projects/$project_id/environments")"
env_id="$(echo "$env_json" | jq -r '.[] | select(.isDefault==true) | .id' | head -1)"
env_code="$(echo "$env_json" | jq -r --arg id "$env_id" \
  '.[] | select((.id|tostring)==$id) | .code' | head -1)"
if [[ -z "$env_code" || "$env_code" == "null" ]]; then
  echo "no default environment for $PROJECT_CODE: $env_json" >&2
  exit 1
fi
echo "  project=$PROJECT_CODE id=$project_id env=$env_code"

suffix="$RANDOM$RANDOM"
path="/verify/cases-$suffix"
body_default='{"case":"default"}'
body_declined='{"case":"declined"}'

fallback_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-fallback-$suffix" --arg path "$path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"default\"}",delayMs:0,priority:0,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$fallback_id")
case_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-declined-$suffix" --arg path "$path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"declined\"}",matchHeaders:{"X-Mock-Case":"declined"},
          delayMs:0,priority:10,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$case_id")
if [[ "$fallback_id" == "null" || "$case_id" == "null" ]]; then
  echo "could not create the throwaway rules (auth? set MOCK_ADMIN_USER/MOCK_ADMIN_PASSWORD)" >&2
  exit 1
fi

# answer [caseName] — the path and environment come from the throwaway rules created above.
answer() {
  local selected="${1:-}"
  if [[ -n "$selected" ]]; then
    api -H "X-Mock-Env: $env_code" -H "X-Mock-Case: $selected" "$BASE/mock/$PROJECT_CODE$path"
  else
    api -H "X-Mock-Env: $env_code" "$BASE/mock/$PROJECT_CODE$path"
  fi
}
check_eq "no Case header lands on the fallback Case" \
  "$(echo "$(answer)" | jq -r '.case // .code')" "default"
check_eq "X-Mock-Case: declined picks the other Case" \
  "$(echo "$(answer declined)" | jq -r '.case // .code')" "declined"
check_eq "an unknown Case name falls back instead of 404" \
  "$(echo "$(answer nope-$suffix)" | jq -r '.case // .code')" "default"
headers="$(api -D - -o /dev/null -H "X-Mock-Env: $env_code" -H "X-Mock-Case: declined" \
  "$BASE/mock/$PROJECT_CODE$path")"
if grep -qi '^x-mock-rule-id:' <<< "$headers"; then
  ok "platform reports which rule answered (X-Mock-Rule-Id)"
else
  bad "no X-Mock-Rule-Id evidence header: $(head -3 <<< "$headers" | tr -d '\r')"
fi

echo "== SDK sends exactly that header, and switching changes the answer =="
mkdir -p "$WORK/node_modules"
ln -s "$SDK" "$WORK/node_modules/mock-frontend-sdk"
cat > "$WORK/run.mjs" <<MJS
import assert from 'node:assert/strict';
import { installMockClient } from 'mock-frontend-sdk';
import { createFakeTarget } from '$SDK/tests/support/fake-xhr.js';

const BASE = '$BASE';
const PROJECT = '$PROJECT_CODE';
const ENV = '$env_code';
const PATH = '$path';
const results = [];
const note = (name, ok, detail = '') => results.push([name, ok ? 'PASS' : 'FAIL', detail]);

// A page context that behaves like the browser but lets us read the outgoing headers.
function page({ caseName, cases, href = 'http://localhost:5173/app/' } = {}) {
  const captured = [];
  const target = createFakeTarget({
    storage: true,
    locationHref: href,
    fetchImpl: async (input, init) => {
      captured.push({ url: typeof input === 'string' ? input : input.url, headers: init?.headers });
      // Forward the intercepted request to the real platform so the switch is proven end to end.
      const plain = {};
      if (init?.headers) for (const [k, v] of init.headers) plain[k] = v;
      const res = await fetch(BASE + (typeof input === 'string' ? input : input.url), {
        method: init?.method || 'GET', headers: plain
      });
      return new Response(await res.text(), { status: res.status });
    }
  });
  const handle = installMockClient({
    enabled: true, projectCode: PROJECT, envCode: ENV, paths: ['/verify/**'],
    caseName, cases, refreshIntervalMs: 0
  }, { target });
  return { target, handle, captured };
}

const first = page({ caseName: 'declined' });
let body = await (await first.target.fetch(PATH)).json();
note('mock.config.json caseName switches the Case', body.case === 'declined', JSON.stringify(body));
note('the SDK rewrites to /mock/{project} too', first.captured[0].url === '/mock/' + PROJECT + PATH, first.captured[0].url);
note('X-Mock-Env still travels next to it',
  first.captured[0].headers.get('X-Mock-Env') === ENV, first.captured[0].headers.get('X-Mock-Env'));

first.handle.setCase('unknown-name');
body = await (await first.target.fetch(PATH)).json();
note('an unconfigured Case name falls back to the default', body.case === 'default', JSON.stringify(body));

first.handle.setCase('declined');
body = await (await first.target.fetch(PATH)).json();
note('handle.setCase() re-selects without reloading', body.case === 'declined', JSON.stringify(body));

const second = page({});
body = await (await second.target.fetch(PATH)).json();
note('another tab keeps its own Case (default)', body.case === 'default', JSON.stringify(body));
note('one tab setCase does not touch another tab', second.handle.getCase().global === '');
second.handle.setCase('POST /nope', 'declined');
body = await (await second.target.fetch(PATH)).json();
note('a per-interface Case cannot leak onto another interface', body.case === 'default', JSON.stringify(body));
second.handle.setCase('GET ' + PATH, 'declined');
body = await (await second.target.fetch(PATH)).json();
note('per-interface Case wins for its own method+path', body.case === 'declined', JSON.stringify(body));

// The guard story must not regress: off the loopback the SDK never intercepts, so it can never
// start tagging production traffic with a Case either.
const prod = page({ caseName: 'declined', href: 'https://shop.example.com/cart' });
const prodStatus = prod.handle.getStatus();
note('a non-loopback page keeps interception off', prodStatus.enabled === false, prodStatus.blockedReason || '');
note('...so no request is rewritten', prodStatus.stats.rewritten === 0);
note('...and no X-Mock-Case header is ever sent', prodStatus.stats.caseHeaders === 0);
prod.handle.setCase('declined');
note('the debug switch cannot bypass the guard', prod.handle.getStatus().enabled === false);
prod.handle.uninstall();
note('uninstall removes window.__mock', prod.target.__mock === undefined);

// An illegal Case name must be a clear config error, not a browser TypeError.
let threw = '';
try {
  page({ caseName: '超时 case' });
} catch (error) {
  threw = error.message;
}
note('a non-ASCII Case name fails with an actionable message', /ASCII|不是合法的 Case 名/.test(threw), threw.slice(0, 90));

for (const [name, status, detail] of results) {
  console.log(\`  [\${status}] \${name}\${detail ? ' -> ' + detail : ''}\`);
}
process.exit(results.some(([, status]) => status === 'FAIL') ? 1 : 0);
MJS
if node "$WORK/run.mjs" >"$WORK/run.log" 2>&1; then
  sed -n '1,40p' "$WORK/run.log"
  ok "SDK Case selection drives the platform answer"
else
  sed -n '1,40p' "$WORK/run.log"
  bad "SDK Case selection did not drive the platform answer (see above)"
fi

echo "== A production build of a Case-wired app ships no Case plumbing =="
if [[ ! -d "$ROOT/frontend/node_modules/vite" ]]; then
  echo "  [SKIP] vite not installed in frontend/ (npm ci in frontend/ first)"
  SKIP=1
else
  ln -s "$ROOT/frontend/node_modules/vite" "$WORK/node_modules/vite"
  cat > "$WORK/package.json" <<'JSON'
{ "name": "mock-case-build-smoke", "private": true, "type": "module" }
JSON
  cat > "$WORK/index.html" <<'HTML'
<!doctype html><html><body><script type="module" src="/main.js"></script></body></html>
HTML
  cat > "$WORK/main.js" <<'JS'
import { installMockClient } from 'mock-frontend-sdk';
import mockConfig from 'virtual:mock-platform/config';
const handle = installMockClient(mockConfig);
window.__switch = () => handle.setCase('declined');
window.__load = () => fetch('/verify/orders').then((r) => r.json());
JS
  cat > "$WORK/vite.config.js" <<JS
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';
export default defineConfig({
  plugins: [mockPlatformPlugin({
    config: {
      enabled: true, projectCode: '$PROJECT_CODE', envCode: '$env_code',
      caseName: 'declined', cases: { 'POST /api/pay': 'card-declined' },
      platformBase: '$BASE', paths: ['/verify/**']
    }
  })]
});
JS
  rm -rf "$WORK/dist"
  if ! (cd "$WORK" && node node_modules/vite/bin/vite.js build --logLevel warn) >"$WORK/build.log" 2>&1; then
    bad "build failed"
    tail -20 "$WORK/build.log" | sed 's/^/    /'
  else
    ok "a Case-wired app builds for production"
    out="$(find "$WORK/dist" -type f \( -name '*.js' -o -name '*.html' \) -print0 | xargs -0 cat)"
    leaked=''
    # Markers that only exist inside the SDK/plugin config, never in the app's own call sites
    # (the app legitimately calls handle.setCase, so that string proves nothing).
    for marker in 'X-Mock-Case' '__mock' 'card-declined' '$PROJECT_CODE' 'virtual:mock-platform'; do
      [[ "$out" == *"$marker"* ]] && leaked="$leaked $marker"
    done
    if [[ -n "$leaked" ]]; then
      bad "Case selection shipped in the bundle ($leaked)"
    else
      ok "no Case header, no debug global, no Case names in the bundle"
    fi
    if [[ "$out" == *"stripped"* ]]; then
      ok "installMockClient stays callable through the no-op stub"
    else
      bad "no-op stub missing: app call sites would throw"
    fi
  fi
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL SKIP=${SKIP:-0}"
[[ "$FAIL" -eq 0 ]] || exit 1
