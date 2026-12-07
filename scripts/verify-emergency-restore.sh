#!/usr/bin/env bash
# Emergency-stop restore verification (P0-9 fix 2).
#
# Requires a running isolated instance. Works in local no-login mode and authenticated mode.
# Covers: batch membership, skipping deleted rules, leaving pre-disabled rules untouched,
# not touching rules created after the stop, activity record and idempotent second restore.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-restore-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-restore.XXXXXX)"
PROJECT_CODE="ERST$(date +%s)$$"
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
  echo "jq is required for verify-emergency-restore.sh" >&2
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
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"Restore verification\",\"description\":\"emergency restore\"}" \
  "$BASE/api/projects")"
check_code "create project" "$code" 200 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"

code="$(api -o "$WORK_DIR/env.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"code":"dev","name":"Development","description":"restore"}' \
  "$BASE/api/projects/$PROJECT_ID/environments")"
check_code "create dev environment" "$code" 200 201
ENV_ID="$(json_field "$WORK_DIR/env.json" '.id')"

http_rule() { # name path enabled
  api -o "$WORK_DIR/rule.json" -w '%{http_code}' -H 'Content-Type: application/json' \
    -d "{\"name\":\"$1\",\"path\":\"$2\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":$3,\"environmentId\":$ENV_ID,\"permanent\":true}" \
    "$BASE/api/projects/$PROJECT_ID/http-rules"
}

echo "== Fixture: two active HTTP, one active METHOD, one pre-disabled HTTP =="
code="$(http_rule "restore A" "/restore/a" true)"; check_code "create A" "$code" 200 201
A_ID="$(json_field "$WORK_DIR/rule.json" '.id')"
code="$(http_rule "restore B" "/restore/b" true)"; check_code "create B" "$code" 200 201
B_ID="$(json_field "$WORK_DIR/rule.json" '.id')"
code="$(http_rule "restore D" "/restore/d" false)"; check_code "create pre-disabled D" "$code" 200 201
D_ID="$(json_field "$WORK_DIR/rule.json" '.id')"
code="$(api -o "$WORK_DIR/method.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"className\":\"com.example.RestoreProbe\",\"methodName\":\"load\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"ok\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID,\"permanent\":true}" \
  "$BASE/api/projects/$PROJECT_ID/method-rules")"
check_code "create active METHOD C" "$code" 200 201
C_ID="$(json_field "$WORK_DIR/method.json" '.id')"

api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active-before.json"
check_eq "active count before stop" "$(json_field "$WORK_DIR/active-before.json" '.activeCount')" "3"
check_eq "no restore offered before any stop" \
  "$(json_field "$WORK_DIR/active-before.json" '.lastEmergencyStop')" "null"

echo "== Emergency stop records exact membership =="
code="$(api -o "$WORK_DIR/stop.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/emergency-stop?environment=dev")"
check_code "emergency stop" "$code" 200
check_eq "stop disabled three rules" "$(json_field "$WORK_DIR/stop.json" '.totalDisabled')" "3"
check_eq "stop records HTTP ids" "$(json_field "$WORK_DIR/stop.json" '.httpRuleIds | length')" "2"
check_eq "stop records METHOD ids" "$(json_field "$WORK_DIR/stop.json" '.methodRuleIds | length')" "1"
check_eq "pre-disabled rule is not in the stop batch" \
  "$(jq -r --argjson id "$D_ID" '[.httpRuleIds[] | select(. == $id)] | length' "$WORK_DIR/stop.json")" "0"

api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active-after-stop.json"
check_eq "restoreable count exposed to the UI" \
  "$(json_field "$WORK_DIR/active-after-stop.json" '.lastEmergencyStop.restoreableCount')" "3"
check_eq "new stop is tracked for batch restore" \
  "$(json_field "$WORK_DIR/active-after-stop.json" '.lastEmergencyStop.tracked')" "true"

echo "== Restore only the stopped batch =="
code="$(api -o "$WORK_DIR/rule-f.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"restore F\",\"path\":\"/restore/f\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID,\"permanent\":true}" \
  "$BASE/api/projects/$PROJECT_ID/http-rules")"
check_code "create rule after the stop" "$code" 200 201
F_ID="$(json_field "$WORK_DIR/rule-f.json" '.id')"
code="$(api -o "$WORK_DIR/delete-b.json" -w '%{http_code}' -X DELETE "$BASE/api/http-rules/$B_ID")"
check_code "delete one stopped rule before restoring" "$code" 200

code="$(api -o "$WORK_DIR/restore.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/emergency-restore?environment=dev")"
check_code "emergency restore" "$code" 200
check_eq "restores only surviving stopped rules" "$(json_field "$WORK_DIR/restore.json" '.totalRestored')" "2"
check_eq "restored HTTP count" "$(json_field "$WORK_DIR/restore.json" '.restoredHttp')" "1"
check_eq "restored METHOD count" "$(json_field "$WORK_DIR/restore.json" '.restoredMethod')" "1"
check_eq "deleted rule is reported as skipped" "$(json_field "$WORK_DIR/restore.json" '.skipped')" "1"

api "$BASE/api/projects/$PROJECT_ID/http-rules?environment=dev" > "$WORK_DIR/http-after.json"
check_eq "restored A is enabled" "$(jq -r --argjson id "$A_ID" '.[] | select(.id==$id) | .enabled' "$WORK_DIR/http-after.json")" "true"
check_eq "pre-disabled D stays disabled" "$(jq -r --argjson id "$D_ID" '.[] | select(.id==$id) | .enabled' "$WORK_DIR/http-after.json")" "false"
check_eq "rule created after the stop is untouched" "$(jq -r --argjson id "$F_ID" '.[] | select(.id==$id) | .enabled' "$WORK_DIR/http-after.json")" "true"
api "$BASE/api/projects/$PROJECT_ID/method-rules?environment=dev" > "$WORK_DIR/method-after.json"
check_eq "restored METHOD C is enabled" "$(jq -r --argjson id "$C_ID" '.[] | select(.id==$id) | .enabled' "$WORK_DIR/method-after.json")" "true"

api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active-after-restore.json"
check_eq "active panel has restored rules plus the post-stop rule" \
  "$(json_field "$WORK_DIR/active-after-restore.json" '.activeCount')" "3"
check_eq "no restore left after restoring" \
  "$(json_field "$WORK_DIR/active-after-restore.json" '.lastEmergencyStop.restoreableCount')" "0"

echo "== Activity record =="
api "$BASE/api/projects/$PROJECT_ID/activity?action=EMERGENCY_RESTORED&page=0&size=5" > "$WORK_DIR/activity.json"
check_eq "restore is recorded exactly once" "$(jq '.totalElements' "$WORK_DIR/activity.json")" "1"
check_eq "activity detail carries restored count" \
  "$(jq -r '.content[0].detail | fromjson | .totalRestored' "$WORK_DIR/activity.json")" "2"
check_eq "activity detail carries skipped count" \
  "$(jq -r '.content[0].detail | fromjson | .skipped' "$WORK_DIR/activity.json")" "1"

code="$(api -o "$WORK_DIR/restore2.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/emergency-restore?environment=dev")"
check_code "second restore is a no-op" "$code" 200
check_eq "second restore restores nothing" "$(json_field "$WORK_DIR/restore2.json" '.totalRestored')" "0"
api "$BASE/api/projects/$PROJECT_ID/activity?action=EMERGENCY_RESTORED&page=0&size=5" > "$WORK_DIR/activity2.json"
check_eq "no duplicate restore activity" "$(jq '.totalElements' "$WORK_DIR/activity2.json")" "1"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
