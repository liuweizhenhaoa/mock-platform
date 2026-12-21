#!/usr/bin/env bash
# Frontend onboarding E2E against isolated instances (never the resident 8081/5173):
#
#   local mode   : loopback-any-port CORS reflection, readable CORS rejection, non-enumerating
#                  config answers, plus a real Vite dev server + browser-shaped SDK run
#                  (platform-driven paths, condition MISS fallback, cross-origin guard,
#                  sensitive-header stripping, enabled=false latch surviving the platform dying).
#   auth mode    : read-only token gate on /api/mock-client/config, session read, and the fact that
#                  an authenticated deployment no longer auto-allows arbitrary loopback ports.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

LOCAL_PORT="${ONBOARD_LOCAL_PORT:-18093}"
AUTH_PORT="${ONBOARD_AUTH_PORT:-18094}"
VITE_PORT="${ONBOARD_VITE_PORT:-5299}"
BACKEND_PORT="${ONBOARD_BACKEND_PORT:-18098}"
THIRD_PORT="${ONBOARD_THIRD_PORT:-18097}"
LOCAL_BASE="http://127.0.0.1:$LOCAL_PORT"
AUTH_BASE="http://127.0.0.1:$AUTH_PORT"
CONFIG_TOKEN="e2e-read-only-token"
ADMIN_PASSWORD='E2e#Onboard-2026'
WORK="$(mktemp -d -t mock-onboard.XXXXXX)"
PASS=0
FAIL=0
PIDS=()

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '${actual:0:200}')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle', got '${text:0:200}')"; fi
}
check_absent() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpectedly contains '$needle')"; fi
}

cleanup() {
  for pid in "${PIDS[@]:-}"; do
    kill "$pid" 2>/dev/null || true
  done
  wait 2>/dev/null || true
  rm -rf "$WORK" "$LOCK_DIR"
}
trap cleanup EXIT

# Two overlapping runs share ports and their cleanup kills each other's JVMs, which produces a
# result nobody can read. Refuse instead.
LOCK_DIR="${TMPDIR:-/tmp}/mock-frontend-onboarding.lock"
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  owner="$(cat "$LOCK_DIR/pid" 2>/dev/null || echo '?')"
  if [[ "$owner" =~ ^[0-9]+$ ]] && kill -0 "$owner" 2>/dev/null; then
    echo "another frontend onboarding E2E is already running (pid $owner)" >&2
    exit 1
  fi
  rm -rf "$LOCK_DIR"
  mkdir "$LOCK_DIR" || { echo "cannot create lock dir $LOCK_DIR" >&2; exit 1; }
fi
echo $$ > "$LOCK_DIR/pid"

command -v jq >/dev/null 2>&1 || { echo "jq is required" >&2; exit 1; }
JAR="$ROOT/backend/target/mock-platform-backend.jar"
[[ -f "$JAR" ]] || { echo "backend jar missing: $JAR (mvn -DskipTests package)" >&2; exit 1; }
[[ -d "$ROOT/frontend/node_modules/vite" ]] || { echo "vite missing in frontend/node_modules" >&2; exit 1; }
for port in "$LOCAL_PORT" "$AUTH_PORT" "$VITE_PORT" "$BACKEND_PORT" "$THIRD_PORT"; do
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "port $port is in use; pick ONBOARD_*_PORT (resident services are never reused)" >&2
    exit 1
  fi
done

wait_ready() { # wait_ready <base> <logfile> <pidfile>
  local base="$1" log="$2"
  for _ in $(seq 1 90); do
    if command curl -sf "$base/api/health" >/dev/null 2>&1; then return 0; fi
    if [[ -f "$3" ]] && ! kill -0 "$(cat "$3")" 2>/dev/null; then return 1; fi
    sleep 1
  done
  tail -25 "$log" | sed 's/^/    /'
  return 1
}

start_instance() { # start_instance <port> <name> [KEY=VALUE ...]
  local port="$1" name="$2"
  shift 2
  local log="$WORK/$name.log" pidfile="$WORK/$name.pid" db="$WORK/db-$name"
  (
    unset MOCK_ADMIN_USER MOCK_ADMIN_PASSWORD MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE \
      MOCK_CLIENT_CONFIG_TOKEN MOCK_CLIENT_CONFIG_REQUIRE_TOKEN
    for assignment in "$@"; do export "$assignment"; done
    exec java -jar "$JAR" --server.port="$port" --server.address=127.0.0.1 \
      --spring.datasource.url="jdbc:h2:file:$db"
  ) >"$log" 2>&1 &
  echo "$!" > "$pidfile"
  PIDS+=("$!")
  if ! wait_ready "http://127.0.0.1:$port" "$log" "$pidfile"; then
    bad "$name instance did not become ready"
    return 1
  fi
  ok "$name instance ready on $port"
}

stop_instance() { # stop_instance <name>
  local pidfile="$WORK/$1.pid"
  [[ -f "$pidfile" ]] || return 0
  local pid
  pid="$(cat "$pidfile")"
  kill "$pid" 2>/dev/null || true
  for _ in $(seq 1 30); do
    kill -0 "$pid" 2>/dev/null || return 0
    sleep 1
  done
}

api() { command curl -sS -H 'Content-Type: application/json' "$@"; }

seed_project() { # seed_project <base> <cookie_args> <code>  -> echoes project id
  local base="$1" cookie="$2" code="$3"
  local existing id
  existing="$(api "$base/api/projects" $cookie | jq -r --arg c "$code" '.[] | select(.code==$c) | .id' | head -1)"
  if [[ -n "$existing" ]]; then echo "$existing"; return; fi
  id="$(api -X POST "$base/api/projects" $cookie -d "{\"code\":\"$code\",\"name\":\"onboarding e2e\"}" \
    | jq -r '.id // empty')"
  echo "$id"
}

seed_env() { # seed_env <base> <cookie> <project_id> <code> -> echoes env id
  local base="$1" cookie="$2" pid="$3" code="$4" id
  id="$(api "$base/api/projects/$pid/environments" $cookie \
    | jq -r --arg c "$code" '.[] | select(.code==$c) | .id' | head -1)"
  [[ -n "$id" ]] && { echo "$id"; return; }
  api -X POST "$base/api/projects/$pid/environments" $cookie \
    -d "{\"code\":\"$code\",\"name\":\"$code\",\"production\":false}" | jq -r '.id // empty'
}

create_rule() { # create_rule <base> <cookie_args> <project_id> <env_id> <payload_file>
  local base="$1" cookie="$2" project_id="$3" env_id="$4" payload="$5"
  api -X POST "$base/api/projects/$project_id/http-rules" $cookie \
    -d "$(jq -c --argjson env "$env_id" '. + {environmentId:$env, permanent:true, enabled:true}' "$payload")"
}

echo "== Local single-user instance (port $LOCAL_PORT) =="
start_instance "$LOCAL_PORT" local || { echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1; }

project_id="$(seed_project "$LOCAL_BASE" '' MOCKE2E)"
env_id="$(seed_env "$LOCAL_BASE" '' "$project_id" dev)"
[[ -n "$project_id" && -n "$env_id" ]] || { bad "seeding failed (project=$project_id env=$env_id)"; }

mkdir -p "$WORK/rules"
cat > "$WORK/rules/orders.json" <<'JSON'
{"name":"orders","path":"/api/pay/orders","method":"GET","statusCode":200,
 "contentType":"application/json","responseBody":"{\"source\":\"mock\",\"orders\":true}"}
JSON
cat > "$WORK/rules/search-scoped.json" <<'JSON'
{"name":"search-scoped","path":"/api/search","method":"GET","statusCode":200,
 "matchHeaders":{"X-Channel":"blue"},"contentType":"application/json",
 "responseBody":"{\"source\":\"mock\",\"scoped\":true}"}
JSON
cat > "$WORK/rules/echo-auth.json" <<'JSON'
{"name":"echo-auth","path":"/api/echo-auth","method":"GET","statusCode":200,
 "contentType":"application/json",
 "responseBody":"{\"source\":\"mock\",\"sawAuth\":\"{{request.header.authorization}}\"}"}
JSON
cat > "$WORK/rules/health.json" <<'JSON'
{"name":"health","path":"/api/pay/health","method":"GET","statusCode":200,
 "contentType":"application/json","responseBody":"{\"source\":\"mock\",\"health\":true}"}
JSON
for rule in orders search-scoped echo-auth health; do
  create_rule "$LOCAL_BASE" '' "$project_id" "$env_id" "$WORK/rules/$rule.json" >/dev/null
done

echo "== CORS: local mode accepts any loopback port, rejects everything else readably =="
preflight() { # preflight <base> <origin>
  command curl -sS -i -X OPTIONS "$1/api/mock-client/config" \
    -H 'Access-Control-Request-Method: GET' -H "Origin: $2"
}
response_headers() { command curl -sS -i "$@" | tr -d '\r' | sed -n '1,/^$/p'; }

lp="$(preflight "$LOCAL_BASE" 'http://localhost:5199')"
check_eq "loopback :5199 preflight passes" "$(sed -n 1p <<< "$lp" | awk '{print $2}')" "200"
check_contains "origin is reflected exactly" "$lp" "Access-Control-Allow-Origin: http://localhost:5199"
check_contains "credentials stay allowed" "$lp" "Access-Control-Allow-Credentials: true"
check_absent "no wildcard origin published" "$lp" "Access-Control-Allow-Origin: *"
lp3="$(preflight "$LOCAL_BASE" 'http://127.0.0.1:3000')"
check_eq "loopback :3000 preflight passes" "$(sed -n 1p <<< "$lp3" | awk '{print $2}')" "200"
lp4="$(preflight "$LOCAL_BASE" 'http://dev.localhost:8080')"
check_eq "*.localhost preflight passes" "$(sed -n 1p <<< "$lp4" | awk '{print $2}')" "200"

np="$(preflight "$LOCAL_BASE" 'http://192.168.1.20:5173')"
check_eq "non-loopback preflight refused" "$(sed -n 1p <<< "$np" | awk '{print $2}')" "403"
check_contains "refusal has a machine-readable code" "$np" "CORS_ORIGIN_NOT_ALLOWED"
check_contains "refusal names the switch to set" "$np" "MOCK_CORS_ALLOWED_ORIGINS"
check_contains "refusal lists what is allowed" "$np" "allowedOrigins"
check_contains "refusal says loopback ports are open locally" "$np" "loopbackOriginsAllowed"
check_absent "refusal is not Spring's opaque text" "$np" "Invalid CORS request"
check_absent "refusal sends no allow-origin header" "$np" "Access-Control-Allow-Origin"

act="$(command curl -sS -i "$LOCAL_BASE/actuator/health" -H 'Origin: http://evil.example')"
check_absent "out-of-scope path gets no CORS decision" "$(sed -n 1,/^\r*$/p <<< "$act")" "Access-Control-Allow-Origin"

echo "== Config endpoint: readable answers, no project enumeration =="
unknown="$(api "$LOCAL_BASE/api/mock-client/config?projectCode=NO-SUCH-PROJECT")"
check_eq "unknown project answers 200 (not 404)" "$(command curl -sS -o /dev/null -w '%{http_code}' \
  "$LOCAL_BASE/api/mock-client/config?projectCode=NO-SUCH-PROJECT")" "200"
check_eq "unknown project is disabled" "$(jq -r '.enabled' <<< "$unknown")" "false"
check_contains "unknown project explains what to check" "$unknown" "projectCode"
unknown_env="$(api "$LOCAL_BASE/api/mock-client/config?projectCode=MOCKE2E&envCode=nope")"
check_eq "unknown env is disabled too" "$(jq -r '.enabled' <<< "$unknown_env")" "false"
check_contains "unknown env explains what to check" "$unknown_env" "envCode"
good="$(api "$LOCAL_BASE/api/mock-client/config?projectCode=MOCKE2E&envCode=dev")"
check_eq "known env is enabled" "$(jq -r '.enabled' <<< "$good")" "true"
check_contains "exact paths are aggregated" "$good" "/api/pay/orders"
check_eq "no-store is set (exactly one Cache-Control header)" "$(response_headers \
  "$LOCAL_BASE/api/mock-client/config?projectCode=MOCKE2E&envCode=dev" \
  | grep -i '^cache-control:' | tr -d ' ' | tr 'A-Z' 'a-z' | paste -sd ';' -)" "cache-control:no-store"

mock_hit="$(command curl -sS -i "$LOCAL_BASE/mock/MOCKE2E/api/pay/orders" -H 'X-Mock-Env: dev')"
check_contains "runtime mock answers" "$mock_hit" '"source":"mock"'
check_contains "hit is traceable" "$mock_hit" "X-Mock-Result: HIT"
miss="$(command curl -sS -i "$LOCAL_BASE/mock/MOCKE2E/api/search" -H 'X-Mock-Env: dev')"
check_eq "condition mismatch answers 404" "$(sed -n 1p <<< "$miss" | awk '{print $2}')" "404"
check_contains "condition mismatch is labelled MISS (SDK can fall back)" "$miss" "X-Mock-Result: MISS"
check_contains "miss reason is machine-readable" "$miss" "missReason"

echo "== Real Vite dev server + browser-shaped SDK =="
mkdir -p "$WORK/app/node_modules"
ln -s "$ROOT/frontend/node_modules/vite" "$WORK/app/node_modules/vite"
ln -s "$ROOT/mock-frontend-sdk" "$WORK/app/node_modules/mock-frontend-sdk"
cat > "$WORK/app/package.json" <<'JSON'
{ "name": "onboard-app", "private": true, "type": "module" }
JSON
cat > "$WORK/app/vite.config.js" <<JSON
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

export default defineConfig({
  plugins: [mockPlatformPlugin({
    proxyRulePaths: false,
    config: {
      enabled: true,
      projectCode: 'MOCKE2E',
      envCode: 'dev',
      platformBase: '$LOCAL_BASE',
      refreshIntervalMs: 30000
    }
  })],
  server: {
    proxy: {
      '/api': { target: 'http://127.0.0.1:$BACKEND_PORT', changeOrigin: true }
    }
  }
});
JSON
cp "$ROOT/scripts/e2e/frontend-onboarding.mjs" "$WORK/app/onboarding.e2e.mjs"
if (cd "$WORK/app" && PLATFORM_BASE="$LOCAL_BASE" PROJECT_CODE=MOCKE2E VITE_PORT="$VITE_PORT" \
      BACKEND_PORT="$BACKEND_PORT" THIRD_PORT="$THIRD_PORT" \
      PLATFORM_PID="$(cat "$WORK/local.pid")" \
      node ./onboarding.e2e.mjs) 2>&1 | sed 's/^/    /'; then
  ok "SDK chain E2E"
else
  bad "SDK chain E2E"
fi

echo "== Auth-mode instance (port $AUTH_PORT) =="
start_instance "$AUTH_PORT" auth \
  "MOCK_AUTH_ENABLED=true" "MOCK_ADMIN_USER=admin" "MOCK_ADMIN_PASSWORD=$ADMIN_PASSWORD" \
  "MOCK_SKIP_PASSWORD_CHANGE=true" "MOCK_CLIENT_CONFIG_TOKEN=$CONFIG_TOKEN" || true

JAR_COOKIE="$WORK/auth-cookie.txt"
login="$(command curl -sS -c "$JAR_COOKIE" -X POST "$AUTH_BASE/api/auth/login" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASSWORD\"}")"
check_eq "admin can log in to the isolated auth instance" "$(jq -r '.authenticated' <<< "$login")" "true"

auth_project="$(seed_project "$AUTH_BASE" "-b $JAR_COOKIE -c $JAR_COOKIE" MOCKAUTH)"
auth_env="$(seed_env "$AUTH_BASE" "-b $JAR_COOKIE -c $JAR_COOKIE" "$auth_project" dev)"
create_rule "$AUTH_BASE" "-b $JAR_COOKIE -c $JAR_COOKIE" "$auth_project" "$auth_env" \
  "$WORK/rules/orders.json" >/dev/null

anon="$(command curl -sS -i "$AUTH_BASE/api/mock-client/config?projectCode=MOCKAUTH&envCode=dev")"
check_eq "anonymous read is refused when a token is configured" "$(sed -n 1p <<< "$anon" | awk '{print $2}')" "401"
check_contains "refusal carries the token code" "$anon" "MOCK_CLIENT_TOKEN_INVALID"
check_contains "refusal tells the integrator what to set" "$anon" "configToken"
wrong="$(command curl -sS -i -H 'X-Mock-Client-Token: guess' \
  "$AUTH_BASE/api/mock-client/config?projectCode=MOCKAUTH&envCode=dev")"
check_eq "wrong token is refused" "$(sed -n 1p <<< "$wrong" | awk '{print $2}')" "401"
check_absent "wrong token leaks no paths" "$wrong" "/api/pay/orders"
right="$(api "$AUTH_BASE/api/mock-client/config?projectCode=MOCKAUTH&envCode=dev" \
  -H "X-Mock-Client-Token: $CONFIG_TOKEN")"
check_eq "read-only token serves the whitelist" "$(jq -r '.enabled' <<< "$right")" "true"
check_contains "token route returns the rule paths" "$right" "/api/pay/orders"
sess="$(api -b "$JAR_COOKIE" "$AUTH_BASE/api/mock-client/config?projectCode=MOCKAUTH&envCode=dev")"
check_eq "a real session also reads it" "$(jq -r '.enabled' <<< "$sess")" "true"
auth_unknown="$(api "$AUTH_BASE/api/mock-client/config?projectCode=NOPE&envCode=dev" \
  -H "X-Mock-Client-Token: $CONFIG_TOKEN")"
check_eq "authenticated mode still does not enumerate projects" "$(jq -r '.enabled' <<< "$auth_unknown")" "false"
check_contains "authenticated mode explains the refusal" "$auth_unknown" "projectCode"

auth_preflight="$(preflight "$AUTH_BASE" 'http://localhost:5199')"
check_eq "authenticated mode no longer opens every loopback port" \
  "$(sed -n 1p <<< "$auth_preflight" | awk '{print $2}')" "403"
check_contains "refusal says loopback ports are closed" "$auth_preflight" '"loopbackOriginsAllowed":false'
listed="$(preflight "$AUTH_BASE" 'http://localhost:5173')"
check_eq "configured origin still passes in authenticated mode" "$(sed -n 1p <<< "$listed" | awk '{print $2}')" "200"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]] || exit 1
