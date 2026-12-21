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

echo "== The platform hands the SDK a per-interface Case catalogue =="
catalogue="$(api "$BASE/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=$env_code")"
iface_count="$(echo "$catalogue" | jq --arg path "$path" \
  '[.interfaces[] | select(.path==$path)] | length')"
check_eq "the throwaway interface is grouped once by method+path" "$iface_count" "1"
check_eq "the switchable Case is advertised by name" \
  "$(echo "$catalogue" | jq -r --arg path "$path" \
    '[.interfaces[] | select(.path==$path) | .cases[] | select(.switchable==true) | .name] | first')" "declined"
check_eq "hit order is priority first, so the panel lists what answers first" \
  "$(echo "$catalogue" | jq -r --arg path "$path" \
    '.interfaces[] | select(.path==$path) | .cases[0].ruleId')" "$case_id"
check_eq "the unconditional rule is marked as the fallback, not as clickable" \
  "$(echo "$catalogue" | jq -r --arg path "$path" \
    '.interfaces[] | select(.path==$path) | .cases[-1] | "\(.fallback)/\(.switchable)"')" "true/false"
check_eq "old clients still get paths untouched" \
  "$(echo "$catalogue" | jq -r --arg path "$path" 'if (.paths | index($path)) then "yes" else "no" end')" "yes"

echo "== A marker rule that names no Case is neither a Case nor a fallback =="
# Only a wildcard rule lives on this path: a request without the marker misses it entirely, so calling it
# the interface's default answer would be a lie and advertising "*" as a Case name is unsendable.
wild_path="/verify/wild-$suffix"
wild_body='{"case":"wild"}'
wild_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-wild-$suffix" --arg path "$wild_path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"wild\"}",matchHeaders:{"X-Mock-Case":"*"},
          delayMs:0,priority:10,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$wild_id")
check_eq "a bare request misses the wildcard-only interface instead of being answered" \
  "$(api -o /dev/null -w '%{http_code}' -H "X-Mock-Env: $env_code" "$BASE/mock/$PROJECT_CODE$wild_path")" "404"
check_eq "any marker value does reach it" \
  "$(api -H "X-Mock-Env: $env_code" -H "X-Mock-Case: whatever" "$BASE/mock/$PROJECT_CODE$wild_path" | jq -r '.case')" "wild"
catalogue="$(api "$BASE/api/mock-client/config?projectCode=$PROJECT_CODE&envCode=$env_code")"
wild_row="$(echo "$catalogue" | jq -c --arg path "$wild_path" \
  '[.interfaces[] | select(.path==$path) | .cases[0]] | first')"
check_eq "the wildcard is not advertised as a clickable Case" \
  "$(echo "$wild_row" | jq -r '.switchable')" "false"
check_eq "and it is not marked as the unconditional default either" \
  "$(echo "$wild_row" | jq -r '.fallback')" "false"
check_eq "it keeps its own rule name so the panel has something to show" \
  "$(echo "$wild_row" | jq -r '.name')" "cases-wild-$suffix"
check_eq "the marker read is listed as the condition it really is" \
  "$(echo "$wild_row" | jq -r '.conditions[0] | "\(.kind)/\(.field)/\(.operator)/\(.value)"')" \
  "header/X-Mock-Case/exists/*"
check_eq "no Case called * reaches the SDK anywhere" \
  "$(echo "$catalogue" | jq '[.interfaces[]?.cases[]? | select(.name=="*")] | length')" "0"

echo "== 认领判定跟着规则自己的标记读法走 =="
# A legacy matchHeaders rule answers any marker that CONTAINS its value, so "my-declined-<x>" really is Case
# "declined" answering — the console must say claimed. A structured equals condition stays strict and lets the
# interface's fallback take the same shape, and an existence read claims nobody's Case.
claim_path="/verify/claim-$suffix"
strict_path="/verify/strict-$suffix"
claim_legacy_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-legacy-$suffix" --arg path "$claim_path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"legacy\"}",matchHeaders:{"X-Mock-Case":"declined"},
          delayMs:0,priority:30,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$claim_legacy_id")
claim_fallback_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-claim-default-$suffix" --arg path "$claim_path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"claim-default\"}",delayMs:0,priority:1,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$claim_fallback_id")
strict_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-strict-$suffix" --arg path "$strict_path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"strict\"}",delayMs:0,priority:30,enabled:true,environmentId:$env,
          matchConditions:[{source:"header",field:"X-Mock-Case",operator:"equals",value:"timeout"}]}')" \
  | jq -r '.id')"
CREATED+=("$strict_id")
strict_fallback_id="$(api -X POST "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg name "cases-strict-default-$suffix" --arg path "$strict_path" --argjson env "$env_id" \
        '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
          responseBody:"{\"case\":\"strict-default\"}",delayMs:0,priority:1,enabled:true,environmentId:$env}')" \
  | jq -r '.id')"
CREATED+=("$strict_fallback_id")

asked="my-declined-$suffix"
check_eq "legacy 的 contains 读法让包含标记命中该 Case" \
  "$(api -H "X-Mock-Env: $env_code" -H "X-Mock-Case: $asked" "$BASE/mock/$PROJECT_CODE$claim_path" \
    | jq -r '.case')" "legacy"
claim_headers="$(api -D - -o /dev/null -H "X-Mock-Env: $env_code" -H "X-Mock-Case: $asked" \
  "$BASE/mock/$PROJECT_CODE$claim_path")"
if grep -qi '^x-mock-case: declined' <<< "$claim_headers"; then
  ok "回显仍是规则自己的 Case 名，不是被拼回来的请求值"
else
  bad "no X-Mock-Case: declined echo: $(head -3 <<< "$claim_headers" | tr -d '\r')"
fi
check_eq "结构化 equals 不吃子串，请求落到兜底" \
  "$(api -H "X-Mock-Env: $env_code" -H "X-Mock-Case: my-timeout-$suffix" "$BASE/mock/$PROJECT_CODE$strict_path" \
    | jq -r '.case')" "strict-default"

stats="$(api "$BASE/api/projects/$project_id/http-rules/hit-stats?environment=$env_code&hours=24")"
legacy_row="$(echo "$stats" | jq -c --argjson id "$claim_legacy_id" \
  '[.rules[] | select(.ruleId==$id)] | first')"
check_eq "legacy contains 命中被认定为已认领" "$(echo "$legacy_row" | jq -r '.lastCaseClaimed')" "true"
check_eq "已认领行仍报规则自己的 Case 名" "$(echo "$legacy_row" | jq -r '.lastCaseName')" "declined"
check_eq "已认领行保留请求原始标记值" "$(echo "$legacy_row" | jq -r '.lastCaseHeader')" "$asked"
strict_hit="$(echo "$stats" | jq -r --argjson id "$strict_id" \
  '[.rules[] | select(.ruleId==$id)] | length')"
check_eq "严格的 equals 规则根本没被这次请求触发" "$strict_hit" "0"
strict_default_row="$(echo "$stats" | jq -c --argjson id "$strict_fallback_id" \
  '[.rules[] | select(.ruleId==$id)] | first')"
check_eq "兜底吃了子串标记仍算未认领" "$(echo "$strict_default_row" | jq -r '.lastCaseClaimed')" "false"
check_eq "而兜底本身没有 Case 名可报" \
  "$(echo "$strict_default_row" | jq -r '.lastCaseName // "none"')" "none"
wild_row_stats="$(echo "$stats" | jq -c --argjson id "$wild_id" \
  '[.rules[] | select(.ruleId==$id)] | first')"
check_eq "存在性通配读法既不认领也不编造 Case 名" \
  "$(echo "$wild_row_stats" | jq -r '"\(.lastCaseClaimed)/\(.lastCaseName // "none")"')" "false/none"

echo "== The answer names the Case it used, and never the one merely asked for =="
declined_headers="$(api -D - -o /dev/null -H "X-Mock-Env: $env_code" -H "X-Mock-Case: declined" \
  "$BASE/mock/$PROJECT_CODE$path")"
if grep -qi '^x-mock-case: declined' <<< "$declined_headers"; then
  ok "answering the marker rule echoes X-Mock-Case: declined"
else
  bad "no X-Mock-Case echo: $(head -5 <<< "$declined_headers" | tr -d '\r' | tr '\n' ' ')"
fi
plain_headers="$(api -D - -o /dev/null -H "X-Mock-Env: $env_code" "$BASE/mock/$PROJECT_CODE$path")"
if grep -qi '^x-mock-case:' <<< "$plain_headers"; then
  bad "the fallback Case claimed a name it does not have"
else
  ok "the fallback answer stays silent about Cases"
fi
stale_headers="$(api -D - -o /dev/null -H "X-Mock-Env: $env_code" -H "X-Mock-Case: nope-$suffix" \
  "$BASE/mock/$PROJECT_CODE$path")"
if grep -qi "^x-mock-case: nope-$suffix" <<< "$stale_headers"; then
  bad "the platform claimed a Case that did not answer"
else
  ok "an unknown Case name falls back without pretending otherwise"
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
const EVIDENCE = ['x-mock-result', 'x-mock-rule-id', 'x-mock-case', 'x-mock-match-mode', 'x-mock-trace-id'];

function page({ caseName, cases, href = 'http://localhost:5173/app/', refresh = 0 } = {}) {
  const captured = [];
  const target = createFakeTarget({
    storage: true,
    locationHref: href,
    fetchImpl: async (input, init) => {
      captured.push({ url: typeof input === 'string' ? input : input.url, headers: init?.headers });
      // Forward the intercepted request to the real platform so the switch is proven end to end.
      // The SDK passes either a Headers instance or a plain object depending on the call.
      const plain = {};
      if (init?.headers) {
        if (typeof init.headers.forEach === 'function') init.headers.forEach((value, key) => { plain[key] = value });
        else Object.assign(plain, init.headers);
      }
      const res = await fetch(BASE + (typeof input === 'string' ? input : input.url), {
        method: init?.method || 'GET', headers: plain
      });
      // Keep the evidence headers: the panel reads the answer back from them, not from the body.
      const proof = {};
      for (const name of EVIDENCE) {
        const value = res.headers.get(name);
        if (value) proof[name] = value;
      }
      return new Response(await res.text(), { status: res.status, headers: proof });
    }
  });
  const handle = installMockClient({
    enabled: true, projectCode: PROJECT, envCode: ENV, paths: ['/verify/**'],
    caseName, cases, refreshIntervalMs: refresh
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

// 阶段 2: what the debug panel shows must come from the platform, and must be provable.
const live = page({ caseName: 'declined', refresh: 30000 });
await live.handle.ready;
const listed = live.handle.getInterfaces().find((iface) => iface.path === PATH);
note('the platform tells the SDK which Cases an interface has',
  Boolean(listed) && listed.cases.some((entry) => entry.name === 'declined' && entry.switchable),
  listed ? JSON.stringify(listed.cases.map((entry) => entry.name)) : 'none');
note('the fallback Case is listed for reading, not clicking',
  Boolean(listed) && listed.cases.some((entry) => entry.fallback && !entry.switchable));
note('a Case switch that really answered is visible in the hit log',
  (await (await live.target.fetch(PATH)).json()).case === 'declined'
    && live.handle.recentHits()[0].mockCase === 'declined'
    && live.handle.recentHits()[0].result === 'HIT',
  JSON.stringify(live.handle.recentHits()[0] || {}));
live.handle.setCase('nope-' + Date.now());
await live.target.fetch(PATH);
const staleHit = live.handle.recentHits()[0];
note('a Case the platform ignored shows as asked-but-not-used',
  staleHit.mockCase === '' && staleHit.selectedCase.startsWith('nope-') && staleHit.result === 'HIT',
  JSON.stringify({ asked: staleHit.selectedCase, used: staleHit.mockCase }));
live.handle.uninstall();
note('uninstall takes the hit log and the panel with it',
  live.target.__mock === undefined && live.handle.recentHits().length === 0);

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
    for marker in 'X-Mock-Case' '__mock' 'card-declined' '$PROJECT_CODE' 'virtual:mock-platform' 'mock-panel-root' 'Mock 调试台'; do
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
