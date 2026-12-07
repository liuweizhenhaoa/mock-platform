#!/usr/bin/env bash
# Recycle-bin restore semantics (P0-9 fix 3).
#
# Requires a running isolated instance. Works in local no-login mode and authenticated mode.
# Covers: RESTORED activity instead of CREATED, annotation provenance preserved, and expired
# snapshots restored as disabled with a message.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-recycle-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-recycle.XXXXXX)"
PROJECT_CODE="RCY$(date +%s)$$"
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
  echo "jq is required for verify-recycle-restore.sh" >&2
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
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"Recycle verification\",\"description\":\"restore\"}" \
  "$BASE/api/projects")"
check_code "create project" "$code" 200 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"

code="$(api -o "$WORK_DIR/env.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d '{"code":"dev","name":"Development","description":"recycle"}' \
  "$BASE/api/projects/$PROJECT_ID/environments")"
check_code "create dev environment" "$code" 200 201
ENV_ID="$(json_field "$WORK_DIR/env.json" '.id')"

echo "== HTTP restore records RESTORED, not CREATED =="
code="$(api -o "$WORK_DIR/http.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"recycle http\",\"path\":\"/recycle/http\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"environmentId\":$ENV_ID,\"permanent\":true}" \
  "$BASE/api/projects/$PROJECT_ID/http-rules")"
check_code "create HTTP rule" "$code" 200 201
HTTP_ID="$(json_field "$WORK_DIR/http.json" '.id')"
code="$(api -o "$WORK_DIR/delete.json" -w '%{http_code}' -X DELETE "$BASE/api/http-rules/$HTTP_ID")"
check_code "delete HTTP rule" "$code" 200
RECYCLE_ID="$(json_field "$WORK_DIR/delete.json" '.recycleItemId')"
api "$BASE/api/projects/$PROJECT_ID/recycle" > "$WORK_DIR/recycle-http.json"
check_eq "recycle list marks HTTP rule source MANUAL" \
  "$(jq -r --argjson id "$RECYCLE_ID" '.[] | select(.id==$id) | .source' "$WORK_DIR/recycle-http.json")" "MANUAL"

code="$(api -o "$WORK_DIR/restore.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/recycle/$RECYCLE_ID/restore")"
check_code "restore HTTP rule" "$code" 200
RESTORED_HTTP_ID="$(json_field "$WORK_DIR/restore.json" '.restoredRuleId')"
check_eq "restore not flagged as disabled" "$(json_field "$WORK_DIR/restore.json" '.restoredAsDisabled')" "false"
check_eq "restored rule is enabled" \
  "$(jq -r --argjson id "$RESTORED_HTTP_ID" '.[] | select(.id==$id) | .enabled' <(api "$BASE/api/projects/$PROJECT_ID/http-rules?environment=dev"))" "true"

api "$BASE/api/projects/$PROJECT_ID/activity?resourceType=HTTP_RULE&page=0&size=50" > "$WORK_DIR/activity-http.json"
check_eq "restored rule has a RESTORED activity" \
  "$(jq --argjson id "$RESTORED_HTTP_ID" '[.content[] | select(.resourceId==$id and .action=="RESTORED")] | length' "$WORK_DIR/activity-http.json")" "1"
check_eq "restored rule has no CREATED activity" \
  "$(jq --argjson id "$RESTORED_HTTP_ID" '[.content[] | select(.resourceId==$id and .action=="CREATED")] | length' "$WORK_DIR/activity-http.json")" "0"

echo "== Annotation provenance survives restore =="
api "$BASE/api/projects/$PROJECT_ID/tokens" > "$WORK_DIR/tokens.json"
TOKEN="$(json_field "$WORK_DIR/tokens.json" '.agentToken')"
jq -n --arg code "$PROJECT_CODE" '{
  projectCode: $code,
  agentId: "recycle-annotation-agent",
  environment: "dev",
  annotations: [{
    className: "com.example.RecycleProbe",
    methodName: "annotated",
    signature: "com.example.RecycleProbe#annotated()",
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
ORIGINAL_KEY="$(jq -r --argjson id "$DRAFT_ID" '.[] | select(.id==$id) | .annotationKey' "$WORK_DIR/methods.json")"
code="$(api -o "$WORK_DIR/confirmed.json" -w '%{http_code}' -X PUT "$BASE/api/method-rules/$DRAFT_ID" \
  -H 'Content-Type: application/json' \
  -d "{\"className\":\"com.example.RecycleProbe\",\"methodName\":\"annotated\",\"argMatchType\":\"NONE\",\"returnJson\":\"\\\"probe\\\"\",\"priority\":0,\"enabled\":true,\"environmentId\":$ENV_ID,\"confirmAnnotation\":true,\"permanent\":true}")"
check_code "confirm annotation rule" "$code" 200
code="$(api -o "$WORK_DIR/delete-method.json" -w '%{http_code}' -X DELETE "$BASE/api/method-rules/$DRAFT_ID")"
check_code "delete annotation rule" "$code" 200
METHOD_RECYCLE_ID="$(json_field "$WORK_DIR/delete-method.json" '.recycleItemId')"
api "$BASE/api/projects/$PROJECT_ID/recycle" > "$WORK_DIR/recycle-method.json"
check_eq "recycle list keeps annotation source" \
  "$(jq -r --argjson id "$METHOD_RECYCLE_ID" '.[] | select(.id==$id) | .source' "$WORK_DIR/recycle-method.json")" "ANNOTATION"
check_eq "recycle list keeps annotationKey" \
  "$(jq -r --argjson id "$METHOD_RECYCLE_ID" '.[] | select(.id==$id) | .annotationKey' "$WORK_DIR/recycle-method.json")" "$ORIGINAL_KEY"
check_eq "recycle list keeps agentId" \
  "$(jq -r --argjson id "$METHOD_RECYCLE_ID" '.[] | select(.id==$id) | .agentId' "$WORK_DIR/recycle-method.json")" "recycle-annotation-agent"
code="$(api -o "$WORK_DIR/restore-method.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/recycle/$METHOD_RECYCLE_ID/restore")"
check_code "restore annotation rule" "$code" 200
RESTORED_METHOD_ID="$(json_field "$WORK_DIR/restore-method.json" '.restoredRuleId')"
api "$BASE/api/projects/$PROJECT_ID/method-rules?environment=dev" > "$WORK_DIR/methods-after.json"
check_eq "restored rule keeps source ANNOTATION" \
  "$(jq -r --argjson id "$RESTORED_METHOD_ID" '.[] | select(.id==$id) | .source' "$WORK_DIR/methods-after.json")" "ANNOTATION"
check_eq "restored rule keeps annotationKey" \
  "$(jq -r --argjson id "$RESTORED_METHOD_ID" '.[] | select(.id==$id) | .annotationKey' "$WORK_DIR/methods-after.json")" "$ORIGINAL_KEY"
check_eq "restored rule keeps agentId" \
  "$(jq -r --argjson id "$RESTORED_METHOD_ID" '.[] | select(.id==$id) | .agentId' "$WORK_DIR/methods-after.json")" "recycle-annotation-agent"
check_eq "restored annotation rule stays confirmed" \
  "$(jq -r --argjson id "$RESTORED_METHOD_ID" '.[] | select(.id==$id) | .annotationConfirmed' "$WORK_DIR/methods-after.json")" "true"
api "$BASE/api/projects/$PROJECT_ID/activity?resourceType=METHOD_RULE&page=0&size=50" > "$WORK_DIR/activity-method.json"
check_eq "annotation restore is recorded as RESTORED" \
  "$(jq --argjson id "$RESTORED_METHOD_ID" '[.content[] | select(.resourceId==$id and .action=="RESTORED")] | length' "$WORK_DIR/activity-method.json")" "1"

echo "== Expired snapshot restores disabled with a message =="
expires_at="$(python3 -c 'import datetime; print((datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(seconds=3)).isoformat().replace("+00:00","Z"))')"
code="$(api -o "$WORK_DIR/expiring.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"recycle expiring\",\"path\":\"/recycle/expiring\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",\"delayMs\":0,\"priority\":0,\"environmentId\":$ENV_ID,\"expiresAt\":\"$expires_at\",\"permanent\":false}" \
  "$BASE/api/projects/$PROJECT_ID/http-rules")"
check_code "create short-lived rule" "$code" 200 201
EXPIRING_ID="$(json_field "$WORK_DIR/expiring.json" '.id')"
code="$(api -o "$WORK_DIR/delete-expiring.json" -w '%{http_code}' -X DELETE "$BASE/api/http-rules/$EXPIRING_ID")"
check_code "delete short-lived rule" "$code" 200
EXPIRING_RECYCLE_ID="$(json_field "$WORK_DIR/delete-expiring.json" '.recycleItemId')"
sleep 4
code="$(api -o "$WORK_DIR/restore-expiring.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/recycle/$EXPIRING_RECYCLE_ID/restore")"
check_code "restore expired rule" "$code" 200
RESTORED_EXPIRED_ID="$(json_field "$WORK_DIR/restore-expiring.json" '.restoredRuleId')"
check_eq "expired restore is flagged" "$(json_field "$WORK_DIR/restore-expiring.json" '.restoredAsDisabled')" "true"
check_eq "expired restore carries a message" \
  "$(jq -r '.message | contains("已过期")' "$WORK_DIR/restore-expiring.json")" "true"
check_eq "expired rule stays disabled" \
  "$(jq -r --argjson id "$RESTORED_EXPIRED_ID" '.[] | select(.id==$id) | .enabled' <(api "$BASE/api/projects/$PROJECT_ID/http-rules?environment=dev"))" "false"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
