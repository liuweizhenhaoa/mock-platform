#!/usr/bin/env bash
# Active-rules source verification (P0-9 fix 1).
#
# Requires a running isolated instance (never resident 8081). Works in local no-login mode and
# authenticated mode; auth instances should set MOCK_SKIP_PASSWORD_CHANGE=true.
# Asserts that every active entry exposes hasSource/source and that annotation-sourced method
# rules also expose annotationKey and agentId.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-source-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-source.XXXXXX)"
PROJECT_CODE="SRC$(date +%s)$$"
PROJECT_ID=""
PASS=0
FAIL=0

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

json_field() { # file jq-expression
  jq -r "$2" "$1" 2>/dev/null || true
}

cleanup() {
  if [[ -n "$PROJECT_ID" ]]; then
    api -X DELETE "$BASE/api/projects/$PROJECT_ID" >/dev/null 2>&1 || true
  fi
  rm -f "$COOKIE_JAR"
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-active-source.sh" >&2
  exit 1
fi

echo "== Login & project =="
me_json="$(command curl -sS "$BASE/api/auth/me")"
mode="$(echo "$me_json" | jq -r '.mode // "authenticated"')"
if [[ "$mode" != "local" ]]; then
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login failed with HTTP $login_code: $(cat "$WORK_DIR/login.json" 2>/dev/null)" >&2
    exit 1
  fi
fi

code="$(api -o "$WORK_DIR/project.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"Source verification\",\"description\":\"active source\"}" \
  "$BASE/api/projects")"
check_code "create project" "$code" 200 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"

code="$(api -o "$WORK_DIR/env.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"code":"dev","name":"Development","description":"source"}' \
  "$BASE/api/projects/$PROJECT_ID/environments")"
check_code "create dev environment" "$code" 200 201
ENV_ID="$(json_field "$WORK_DIR/env.json" '.id')"

echo "== Manual rules carry source=MANUAL =="
code="$(api -o "$WORK_DIR/http.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"source http\",\"path\":\"/source/http\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"environmentId\":$ENV_ID}" \
  "$BASE/api/projects/$PROJECT_ID/http-rules")"
check_code "create HTTP rule" "$code" 200 201

code="$(api -o "$WORK_DIR/method.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"className\":\"com.example.SourceProbe\",\"methodName\":\"manual\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"manual\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID,\"permanent\":true}" \
  "$BASE/api/projects/$PROJECT_ID/method-rules")"
check_code "create manual METHOD rule" "$code" 200 201

echo "== Annotation rule carries source=ANNOTATION with annotationKey/agentId =="
api "$BASE/api/projects/$PROJECT_ID/tokens" > "$WORK_DIR/tokens.json"
TOKEN="$(json_field "$WORK_DIR/tokens.json" '.agentToken')"
jq -n --arg code "$PROJECT_CODE" '{
  projectCode: $code,
  agentId: "source-probe-agent",
  environment: "dev",
  annotations: [{
    className: "com.example.SourceProbe",
    methodName: "annotated",
    signature: "com.example.SourceProbe#annotated()",
    paramTypes: [],
    returnType: "java.lang.String",
    returnJson: "\"probe\""
  }]
}' > "$WORK_DIR/report.json"
code="$(command curl -sS -o "$WORK_DIR/report-result.json" -w '%{http_code}' -X POST "$BASE/api/agent/annotations" \
  -H 'Content-Type: application/json' -H "X-Agent-Token: $TOKEN" \
  --data-binary @"$WORK_DIR/report.json")"
check_code "agent annotation report" "$code" 202

api "$BASE/api/projects/$PROJECT_ID/method-rules?environment=dev" > "$WORK_DIR/methods.json"
DRAFT_ID="$(jq -r '.[] | select(.source == "ANNOTATION") | .id' "$WORK_DIR/methods.json" | head -1)"
if [[ -n "$DRAFT_ID" && "$DRAFT_ID" != "null" ]]; then ok "annotation draft created"; else bad "annotation draft created"; fi
code="$(api -o "$WORK_DIR/confirmed.json" -w '%{http_code}' -X PUT "$BASE/api/method-rules/$DRAFT_ID" \
  -H 'Content-Type: application/json' \
  -d "{\"className\":\"com.example.SourceProbe\",\"methodName\":\"annotated\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"probe\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID,\"confirmAnnotation\":true,\"permanent\":true}")"
check_code "confirm and enable annotation rule" "$code" 200

echo "== Active panel payload =="
api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active.json"
check_eq "active count" "$(json_field "$WORK_DIR/active.json" '.activeCount')" "3"
check_eq "every entry exposes hasSource=true" \
  "$(jq '[.rules[] | select(.hasSource == true)] | length' "$WORK_DIR/active.json")" "3"
check_eq "HTTP rule source is MANUAL" \
  "$(jq -r '.rules[] | select(.type == "HTTP") | .source' "$WORK_DIR/active.json")" "MANUAL"
check_eq "manual METHOD rule source is MANUAL" \
  "$(jq -r '.rules[] | select(.type == "METHOD" and .source == "MANUAL") | .source' "$WORK_DIR/active.json")" "MANUAL"
check_eq "annotation METHOD rule source is ANNOTATION" \
  "$(jq -r '.rules[] | select(.type == "METHOD" and .source == "ANNOTATION") | .source' "$WORK_DIR/active.json")" "ANNOTATION"
check_eq "annotation entry exposes annotationKey" \
  "$(jq -r '[.rules[] | select(.source == "ANNOTATION" and (.annotationKey != null and .annotationKey != ""))] | length' "$WORK_DIR/active.json")" "1"
check_eq "annotation entry exposes agentId" \
  "$(jq -r '.rules[] | select(.source == "ANNOTATION") | .agentId' "$WORK_DIR/active.json")" "source-probe-agent"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
