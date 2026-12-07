#!/usr/bin/env bash
# Rule template verification: project-scoped list/create/delete, validation, duplicate names,
# cross-project isolation and project-delete cascade. Works in local no-login and authenticated
# mode (set MOCK_ADMIN_USER/MOCK_ADMIN_PASSWORD for the latter).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-template-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-template.XXXXXX)"
PROJECT_CODE="TPL$(date +%s)$$"
PROJECT_ID=""
OTHER_ID=""
PASS=0
FAIL=0

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

json_field() { # file jq-expression
  jq -r "$2" "$1" 2>/dev/null || true
}

cleanup() {
  [[ -n "$PROJECT_ID" ]] && api -X DELETE "$BASE/api/projects/$PROJECT_ID" >/dev/null 2>&1 || true
  [[ -n "$OTHER_ID" ]] && api -X DELETE "$BASE/api/projects/$OTHER_ID" >/dev/null 2>&1 || true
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
  echo "jq is required for verify-rule-templates.sh" >&2
  exit 1
fi

echo "== Mode & fixture =="
me_json="$(command curl -sS "$BASE/api/auth/me")"
mode="$(echo "$me_json" | jq -r '.mode // "authenticated"')"
if [[ "$mode" != "local" ]]; then
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login failed with HTTP $login_code" >&2
    exit 1
  fi
  ok "login"
else
  echo "  local single-user mode"
fi

code="$(api -o "$WORK_DIR/project.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"Template verification\"}" \
  "$BASE/api/projects")"
check_code "create project" "$code" 200 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"
code="$(api -o "$WORK_DIR/other.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"code\":\"${PROJECT_CODE}O\",\"name\":\"Template other\"}" \
  "$BASE/api/projects")"
check_code "create other project" "$code" 200 201
OTHER_ID="$(json_field "$WORK_DIR/other.json" '.id')"

http_payload='{"name":"JSON list","path":"/api/list","method":"GET","bodyMatchType":"NONE","bodyMatchValue":null,"statusCode":200,"contentType":"application/json","responseBody":"{\"items\":[]}","delayMs":0,"priority":0,"matchHeaders":null,"matchQuery":null,"responseHeaders":null}'
method_payload='{"className":"com.example.Demo","methodName":"load","argMatchType":"NONE","argMatchValue":null,"returnJson":"{}","priority":0}'

echo "== Create & list =="
code="$(api -o "$WORK_DIR/http.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"JSON list\",\"resourceType\":\"HTTP\",\"payload\":$(jq -Rn --arg v "$http_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "create HTTP template" "$code" 201
HTTP_TEMPLATE_ID="$(json_field "$WORK_DIR/http.json" '.id')"
check_eq "template keeps resource type" "$(json_field "$WORK_DIR/http.json" '.resourceType')" "HTTP"
check_eq "template actor is current user" \
  "$(json_field "$WORK_DIR/http.json" '.createdBy')" "$(echo "$me_json" | jq -r '.username')"

code="$(api -o "$WORK_DIR/method.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"Method load\",\"resourceType\":\"METHOD\",\"payload\":$(jq -Rn --arg v "$method_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "create METHOD template" "$code" 201

api "$BASE/api/projects/$PROJECT_ID/rule-templates" > "$WORK_DIR/list.json"
check_eq "list contains both templates" "$(jq 'length' "$WORK_DIR/list.json")" "2"
check_eq "payload is returned verbatim" \
  "$(jq -r '.[] | select(.resourceType=="HTTP") | .payload' "$WORK_DIR/list.json")" "$http_payload"

echo "== Validation =="
code="$(api -o "$WORK_DIR/bad.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"Bad\",\"resourceType\":\"HTTP\",\"payload\":\"not-json\"}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "invalid JSON rejected" "$code" 400

code="$(api -o "$WORK_DIR/missing.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"No path\",\"resourceType\":\"HTTP\",\"payload\":\"{}\"}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "missing HTTP path rejected" "$code" 400

code="$(api -o "$WORK_DIR/type.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"Type\",\"resourceType\":\"MQ\",\"payload\":\"{}\"}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "unsupported type rejected" "$code" 400

code="$(api -o "$WORK_DIR/dup.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"json list\",\"resourceType\":\"HTTP\",\"payload\":$(jq -Rn --arg v "$http_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "duplicate name rejected" "$code" 409

echo "== Isolation & delete =="
code="$(api -o /dev/null -w '%{http_code}' -X DELETE \
  "$BASE/api/projects/$OTHER_ID/rule-templates/$HTTP_TEMPLATE_ID")"
check_code "cross-project delete blocked" "$code" 404

code="$(api -o /dev/null -w '%{http_code}' -X DELETE \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/$HTTP_TEMPLATE_ID")"
check_code "delete template" "$code" 204
api "$BASE/api/projects/$PROJECT_ID/rule-templates" > "$WORK_DIR/list2.json"
check_eq "list shrinks after delete" "$(jq 'length' "$WORK_DIR/list2.json")" "1"

echo "== Project delete cascade =="
code="$(api -o /dev/null -w '%{http_code}' -X DELETE "$BASE/api/projects/$PROJECT_ID")"
check_code "delete project" "$code" 200 204
PROJECT_ID=""
code="$(api -o /dev/null -w '%{http_code}' "$BASE/api/projects/$OTHER_ID/rule-templates")"
check_eq "other project templates untouched" "$code" "200"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
