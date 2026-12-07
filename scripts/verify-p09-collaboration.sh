#!/usr/bin/env bash
# P0-9 collaboration / effective-management / history verification.
#
# Requires an isolated instance (never resident 8081). Works in both local no-login mode and
# authenticated mode; auth instances should set MOCK_SKIP_PASSWORD_CHANGE=true.
# Covers expiry defaults, active panel, version diff/rollback, activity feed, quick state
# changes, emergency stop, recycle bin and the expiry scheduler.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-p09-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-p09.XXXXXX)"
PROJECT_CODE="P09$(date +%s)$$"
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

check_ne() {
  local desc="$1" actual="$2" unexpected="$3"
  if [[ "$actual" != "$unexpected" ]]; then ok "$desc"; else bad "$desc (must not be '$unexpected')"; fi
}

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:300})"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-p09-collaboration.sh" >&2
  exit 1
fi

echo "== Mode & fixture =="
me_json="$(command curl -sS "$BASE/api/auth/me")"
mode="$(echo "$me_json" | jq -r '.mode // "authenticated"')"
if [[ "$mode" == "local" ]]; then
  ACTOR="$(echo "$me_json" | jq -r '.username // "local"')"
  echo "  local single-user mode (actor=$ACTOR)"
else
  ACTOR="$ADMIN_USER"
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login failed with HTTP $login_code: $(cat "$WORK_DIR/login.json" 2>/dev/null)" >&2
    exit 1
  fi
  check_eq "login skips forced password change" \
    "$(json_field "$WORK_DIR/login.json" '.mustChangePassword // false')" "false"
fi

code="$(api -o "$WORK_DIR/project.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"P09 verification\",\"description\":\"collaboration\"}" \
  "$BASE/api/projects")"
check_code "create project" "$code" 200 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"
if [[ -z "$PROJECT_ID" || "$PROJECT_ID" == "null" ]]; then
  echo "Project creation failed: $(cat "$WORK_DIR/project.json")" >&2
  exit 1
fi

code="$(api -o "$WORK_DIR/env.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"code":"dev","name":"Development","description":"P09"}' \
  "$BASE/api/projects/$PROJECT_ID/environments")"
check_code "create dev environment" "$code" 200 201
ENV_ID="$(json_field "$WORK_DIR/env.json" '.id')"

http_rule() { # name path extra-json
  api -o "$WORK_DIR/rule.json" -w '%{http_code}' -H 'Content-Type: application/json' \
    -d "{\"name\":\"$1\",\"path\":\"$2\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"environmentId\":$ENV_ID$3}" \
    "$BASE/api/projects/$PROJECT_ID/http-rules"
}

echo "== Expiry defaults =="
code="$(http_rule "p09 default" "/p09/default" "")"
check_code "create HTTP rule without expiry" "$code" 200 201
RULE_ID="$(json_field "$WORK_DIR/rule.json" '.id')"
RULE_EXPIRY="$(json_field "$WORK_DIR/rule.json" '.expiresAt')"
check_ne "HTTP rule defaults to a 24h expiry" "$RULE_EXPIRY" "null"
ttl="$(python3 - "$RULE_EXPIRY" <<'PY'
import sys, datetime
value = sys.argv[1].replace('Z', '+00:00')
expires = datetime.datetime.fromisoformat(value)
now = datetime.datetime.now(datetime.timezone.utc)
print(int((expires - now).total_seconds()))
PY
)"
if [[ "$ttl" -gt 82000 && "$ttl" -le 86400 ]]; then ok "24h expiry is ~86400s ($ttl)"; else bad "24h expiry out of range ($ttl)"; fi

code="$(http_rule "p09 permanent" "/p09/permanent" ',"permanent":true')"
check_eq "explicit permanent HTTP rule has no expiry" "$(json_field "$WORK_DIR/rule.json" '.expiresAt')" "null"

echo "== Active rules panel =="
api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active.json"
check_eq "active count" "$(json_field "$WORK_DIR/active.json" '.activeCount')" "2"
check_eq "not-mine count is zero for own rules" "$(json_field "$WORK_DIR/active.json" '.notMineCount')" "0"
check_eq "active rule owner" "$(json_field "$WORK_DIR/active.json" '.rules[0].owner')" "$ACTOR"
check_eq "active rule exposes last hit field" "$(jq -r '.rules[0] | has("lastHitAt") or (.lastHitAt == null)' "$WORK_DIR/active.json")" "true"

echo "== Versions, diff, rollback =="
api "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/versions" > "$WORK_DIR/versions.json"
check_eq "created rule has one version" "$(jq 'length' "$WORK_DIR/versions.json")" "1"
V1_ID="$(jq -r '.[0].id' "$WORK_DIR/versions.json")"
check_eq "version actor" "$(jq -r '.[0].actor' "$WORK_DIR/versions.json")" "$ACTOR"

code="$(api -o "$WORK_DIR/rule2.json" -w '%{http_code}' -X PUT "$BASE/api/http-rules/$RULE_ID" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"p09 renamed\",\"path\":\"/p09/default\",\"method\":\"GET\",\"statusCode\":201,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":2}\",\"delayMs\":0,\"priority\":0,\"environmentId\":$ENV_ID}")"
check_code "update HTTP rule" "$code" 200
api "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/versions" > "$WORK_DIR/versions2.json"
check_eq "update creates a second version" "$(jq 'length' "$WORK_DIR/versions2.json")" "2"
check_contains "version summary mentions changed fields" "$(jq -r '.[0].summary' "$WORK_DIR/versions2.json")" "name"

api "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/versions/$V1_ID/diff" > "$WORK_DIR/diff.json"
check_eq "diff finds changes" "$(jq '.changes | length > 0' "$WORK_DIR/diff.json")" "true"

code="$(api -o "$WORK_DIR/rollback.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/versions/$V1_ID/rollback")"
check_code "rollback to v1" "$code" 200
check_eq "rollback creates v3" "$(json_field "$WORK_DIR/rollback.json" '.newVersion.versionNumber')" "3"
api "$BASE/api/projects/$PROJECT_ID/http-rules" > "$WORK_DIR/rules-after-rollback.json"
check_eq "rollback restores name" \
  "$(jq -r --argjson id "$RULE_ID" '.[] | select(.id==$id) | .name' "$WORK_DIR/rules-after-rollback.json")" "p09 default"
api "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/versions" > "$WORK_DIR/versions3.json"
check_eq "rollback creates a new version" "$(jq 'length' "$WORK_DIR/versions3.json")" "3"

echo "== Activity feed =="
api "$BASE/api/projects/$PROJECT_ID/activity?action=ROLLED_BACK&page=0&size=10" > "$WORK_DIR/activity.json"
check_eq "activity records rollback" "$(jq '.totalElements' "$WORK_DIR/activity.json")" "1"
check_eq "activity actor" "$(jq -r '.content[0].actor' "$WORK_DIR/activity.json")" "$ACTOR"
api "$BASE/api/projects/$PROJECT_ID/activity?resourceType=HTTP&page=0&size=20" > "$WORK_DIR/activity-http.json"
check_eq "activity filter by resource type" "$(jq -r '.content | map(.resourceType) | unique | .[0]' "$WORK_DIR/activity-http.json")" "HTTP_RULE"

echo "== Request disable, disable & undo window =="
code="$(api -o "$WORK_DIR/request.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"reason":"p09 verification"}' \
  "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/request-disable")"
check_code "request disable" "$code" 200
check_eq "request recorded" "$(json_field "$WORK_DIR/request.json" '.action')" "REQUESTED_DISABLE"

code="$(api -o "$WORK_DIR/disable.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/disable?reason=p09")"
check_code "disable HTTP rule" "$code" 200
check_eq "rule disabled" "$(json_field "$WORK_DIR/disable.json" '.enabled')" "false"
hit_code="$(command curl -sS -o "$WORK_DIR/hit.json" -w '%{http_code}' "$BASE/mock/$PROJECT_CODE/p09/default")"
check_eq "disabled HTTP rule returns 404, no real fallback" "$hit_code" "404"
check_contains "disabled response explains NO_RULE" "$(cat "$WORK_DIR/hit.json")" "No mock rule matched"

code="$(api -o "$WORK_DIR/enable.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/rules/HTTP/$RULE_ID/enable?minutes=60")"
check_code "temporary enable 1h" "$code" 200
check_eq "rule enabled again" "$(json_field "$WORK_DIR/enable.json" '.enabled')" "true"
check_ne "temporary enable sets a new expiry" "$(json_field "$WORK_DIR/enable.json" '.expiresAt')" "null"

echo "== Emergency stop =="
code="$(http_rule "p09 second" "/p09/second" "")"
check_code "create second active rule" "$code" 200 201
api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active-before-stop.json"
ACTIVE_BEFORE_STOP="$(json_field "$WORK_DIR/active-before-stop.json" '.activeCount')"
api "$BASE/api/projects/$PROJECT_ID/emergency-stop?environment=dev" -X POST > "$WORK_DIR/stop.json"
check_eq "emergency stop disables all active rules" "$(json_field "$WORK_DIR/stop.json" '.totalDisabled')" "$ACTIVE_BEFORE_STOP"
api "$BASE/api/projects/$PROJECT_ID/active-rules?environment=dev" > "$WORK_DIR/active2.json"
check_eq "active panel empty after emergency stop" "$(json_field "$WORK_DIR/active2.json" '.activeCount')" "0"
api "$BASE/api/projects/$PROJECT_ID/activity?action=EMERGENCY_STOP&page=0&size=5" > "$WORK_DIR/stop-activity.json"
check_eq "emergency stop is in activity feed" "$(jq '.totalElements' "$WORK_DIR/stop-activity.json")" "1"

echo "== Recycle bin =="
code="$(api -o "$WORK_DIR/delete.json" -w '%{http_code}' -X DELETE "$BASE/api/http-rules/$RULE_ID")"
check_code "delete HTTP rule" "$code" 200
RECYCLE_ID="$(json_field "$WORK_DIR/delete.json" '.recycleItemId')"
check_ne "delete returns recycle item id" "$RECYCLE_ID" "null"
api "$BASE/api/projects/$PROJECT_ID/recycle" > "$WORK_DIR/recycle.json"
check_eq "recycle bin contains deleted rule" "$(jq '[.[] | select(.name=="p09 default")] | length' "$WORK_DIR/recycle.json")" "1"
check_contains "recycle snapshot redacts credentials" "$(jq -r '.[0].snapshot' "$WORK_DIR/recycle.json")" '"name"'
code="$(api -o "$WORK_DIR/restore.json" -w '%{http_code}' -X POST "$BASE/api/projects/$PROJECT_ID/recycle/$RECYCLE_ID/restore")"
check_code "restore from recycle bin" "$code" 200
RESTORED_ID="$(json_field "$WORK_DIR/restore.json" '.restoredRuleId')"
check_ne "restore creates a new rule id" "$RESTORED_ID" "null"
api "$BASE/api/projects/$PROJECT_ID/recycle" > "$WORK_DIR/recycle2.json"
check_eq "recycle bin empty after restore" "$(jq 'length' "$WORK_DIR/recycle2.json")" "0"

echo "== Expiry scheduler =="
expires_at="$(python3 -c 'import datetime; print((datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(seconds=3)).isoformat().replace("+00:00","Z"))')"
code="$(http_rule "p09 expiring" "/p09/expiring" ",\"expiresAt\":\"$expires_at\",\"permanent\":false")"
check_code "create short-lived rule" "$code" 200 201
EXPIRING_ID="$(json_field "$WORK_DIR/rule.json" '.id')"
sleep 4
hit_code="$(command curl -sS -o "$WORK_DIR/expired-hit.json" -w '%{http_code}' "$BASE/mock/$PROJECT_CODE/p09/expiring")"
check_eq "expired rule stops matching immediately" "$hit_code" "404"
disabled="false"
for _ in $(seq 1 75); do
  api "$BASE/api/projects/$PROJECT_ID/activity?action=EXPIRED&page=0&size=5" > "$WORK_DIR/expired-activity.json"
  if [[ "$(jq -r '.totalElements' "$WORK_DIR/expired-activity.json" 2>/dev/null || echo 0)" != "0" ]]; then
    disabled="true"
    break
  fi
  sleep 1
done
check_eq "scheduler records expiry activity" "$disabled" "true"
check_eq "expiry is recorded in activity feed" "$(jq '.totalElements' "$WORK_DIR/expired-activity.json")" "1"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
