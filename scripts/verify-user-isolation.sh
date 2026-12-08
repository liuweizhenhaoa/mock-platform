#!/usr/bin/env bash
# P1 per-user isolation and shared-environment authorization verification.
#
# Requires an isolated authenticated instance with the admin plus the optional second
# account (MOCK_USER_USER / MOCK_USER_PASSWORD). Never points at resident 8081 by
# default; override with BASE_URL.
#
# Covers: project membership lifecycle, personal environments, shared-environment
# grants, ADMIN cross-project access, write enforcement, scoped observability and
# token restrictions. Both allow and deny cases are asserted.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8083}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
USER_USER="${MOCK_USER_USER:-user1}"
USER_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"

ADMIN_JAR="$(mktemp -t mock-isolation-admin.XXXXXX)"
USER_JAR="$(mktemp -t mock-isolation-user.XXXXXX)"
BODY="$(mktemp -t mock-isolation-body.XXXXXX)"
PASS=0
FAIL=0

cleanup() {
  rm -f "$ADMIN_JAR" "$USER_JAR" "$BODY"
}
trap cleanup EXIT

ok()  { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
eq()  { if [[ "$2" == "$3" ]]; then ok "$1"; else bad "$1 (want '$3' got '$2')"; fi; }
jget() { jq -r "$1" "$BODY" 2>/dev/null; }
fire() { command curl -sS -o "$BODY" "$@"; }
expect() { # desc expected-status curl-args...
  local desc="$1" expected="$2"; shift 2
  local actual
  actual="$(command curl -sS -o "$BODY" -w '%{http_code}' "$@")"
  for want in $expected; do
    if [[ "$actual" == "$want" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual want $expected)"
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required" >&2
  exit 1
fi

echo "== login =="
expect "admin login" 200 -c "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/auth/login"
expect "user login" 200 -c "$USER_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"password\":\"$USER_PASSWORD\"}" "$BASE/api/auth/login"

CODE="UI$RANDOM"
expect "admin creates project" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$CODE\",\"name\":\"isolation $CODE\"}" "$BASE/api/projects"
P="$(jget .id)"
expect "admin lists environments" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P/environments"
DEF_ID="$(jq -r '[.[]|select(.isDefault==true)][0].id' "$BODY")"
DEF_CODE="$(jq -r '[.[]|select(.isDefault==true)][0].code' "$BODY")"
eq "default environment code" "$DEF_CODE" "default"
eq "owner gets no implicit personal environment" \
  "$(jq '[.[]|select(.personal==true)]|length' "$BODY")" "0"

echo "== ADMIN cross-project access (non-member) =="
expect "admin reads project without membership" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P"
expect "admin reads environments without membership" 200 -b "$ADMIN_JAR" \
  "$BASE/api/projects/$P/environments"
expect "admin reads rules without membership" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P/http-rules"

echo "== personal environment: owner =="
expect "admin creates personal environment" 200 -b "$ADMIN_JAR" -X POST \
  "$BASE/api/projects/$P/environments/personal"
APRIV_ID="$(jget .id)"
APRIV_CODE="$(jget .code)"
eq "admin personal code" "$APRIV_CODE" "dev-$ADMIN_USER"
eq "admin personal is private" "$(jget .personal)" "true"
fire -b "$ADMIN_JAR" -X POST "$BASE/api/projects/$P/environments/personal"
eq "personal environment creation is idempotent" "$(jget .id)" "$APRIV_ID"

echo "== non-member is rejected =="
expect "non-member cannot read project" 403 -b "$USER_JAR" "$BASE/api/projects/$P"
expect "non-member cannot read stats" 403 -b "$USER_JAR" "$BASE/api/projects/$P/stats"
expect "non-member cannot read rules" 403 -b "$USER_JAR" "$BASE/api/projects/$P/http-rules"
fire -b "$USER_JAR" "$BASE/api/projects"
eq "project list hides non-member project" \
  "$(jq --argjson id "$P" '[.[]|select(.id==$id)]|length' "$BODY")" "0"

echo "== project members =="
expect "owner adds member as VIEWER" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"role\":\"VIEWER\"}" "$BASE/api/projects/$P/members"
eq "member role" "$(jget .role)" "VIEWER"
expect "owner lists members" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P/members"
eq "members contain owner and grantee" "$(jq 'length' "$BODY")" "2"
expect "duplicate member rejected" 400 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"role\":\"EDITOR\"}" "$BASE/api/projects/$P/members"
expect "OWNER role is not assignable" 400 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"role\":\"OWNER\"}" "$BASE/api/projects/$P/members"
expect "unknown user rejected" 400 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d '{"username":"ghost","role":"VIEWER"}' "$BASE/api/projects/$P/members"
expect "member cannot manage members" 403 -b "$USER_JAR" "$BASE/api/projects/$P/members"
fire -b "$USER_JAR" "$BASE/api/projects"
eq "member sees project with VIEWER access" \
  "$(jq -r --argjson id "$P" '.[]|select(.id==$id)|.access' "$BODY")" "VIEWER"

echo "== member environment visibility =="
expect "member lists environments" 200 -b "$USER_JAR" "$BASE/api/projects/$P/environments"
eq "member sees shared plus own personal only" \
  "$(jq -r '[.[].code]|sort|join(",")' "$BODY")" "default,dev-$USER_USER"
eq "member personal environment was lazily created" \
  "$(jq --arg code "dev-$USER_USER" '[.[]|select(.personal==true and .code==$code)]|length' "$BODY")" "1"
UP_CODE="dev-$USER_USER"
UP_ID="$(jq -r --arg code "$UP_CODE" '.[]|select(.code==$code)|.id' "$BODY")"
expect "member cannot read another personal environment" 404 -b "$USER_JAR" \
  "$BASE/api/projects/$P/http-rules?environment=$APRIV_CODE"
expect "member cannot read unknown environment" 404 -b "$USER_JAR" \
  "$BASE/api/projects/$P/http-rules?environment=nope"
expect "member stats on another personal environment" 404 -b "$USER_JAR" \
  "$BASE/api/projects/$P/stats?environment=$APRIV_CODE"
expect "member logs on another personal environment" 404 -b "$USER_JAR" \
  "$BASE/api/projects/$P/logs?environment=$APRIV_CODE"
expect "member active rules on another personal environment" 404 -b "$USER_JAR" \
  "$BASE/api/projects/$P/active-rules?environment=$APRIV_CODE"
expect "member reads own personal environment" 200 -b "$USER_JAR" \
  "$BASE/api/projects/$P/http-rules?environment=$UP_CODE"
expect "project owner reads member personal environment" 200 -b "$ADMIN_JAR" \
  "$BASE/api/projects/$P/http-rules?environment=$UP_CODE"

echo "== VIEWER read-only, shared environment =="
expect "viewer reads shared rules" 200 -b "$USER_JAR" "$BASE/api/projects/$P/http-rules"
expect "viewer cannot create shared rule" 403 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"v","path":"/ui/v","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"x","priority":0,"enabled":true}' \
  "$BASE/api/projects/$P/http-rules"
expect "viewer cannot write cache" 403 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"key":"k","value":"v"}' -X PUT "$BASE/api/projects/$P/cache"
expect "viewer reads cache list" 200 -b "$USER_JAR" "$BASE/api/projects/$P/cache"
expect "viewer cannot create environment" 403 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"code":"x","name":"X"}' "$BASE/api/projects/$P/environments"
expect "viewer cannot reveal tokens" 403 -b "$USER_JAR" "$BASE/api/projects/$P/tokens"
expect "viewer cannot rotate token" 403 -b "$USER_JAR" -X POST \
  "$BASE/api/projects/$P/agent-token/rotate"
expect "viewer cannot create topic" 403 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"t"}' "$BASE/api/projects/$P/mq/topics"

echo "== shared-environment grant upgrade and downgrade =="
expect "owner grants EDIT on shared default" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"permission\":\"EDIT\"}" \
  "$BASE/api/projects/$P/environments/$DEF_ID/members"
expect "granted viewer writes shared rule" 201 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"granted","path":"/ui/granted","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"g","priority":0,"enabled":true}' \
  "$BASE/api/projects/$P/http-rules"
GRANT_RULE="$(jget .id)"
expect "granted viewer writes cache" 200 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"key":"granted","value":"v"}' -X PUT "$BASE/api/projects/$P/cache"
expect "owner downgrades grant to VIEW" 200 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"permission\":\"VIEW\"}" -X PUT \
  "$BASE/api/projects/$P/environments/$DEF_ID/members/$USER_USER"
expect "downgraded member cannot create" 403 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"down","path":"/ui/down","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"x","priority":0,"enabled":true}' \
  "$BASE/api/projects/$P/http-rules"
expect "grant deleted" 204 -b "$ADMIN_JAR" -X DELETE \
  "$BASE/api/projects/$P/environments/$DEF_ID/members/$USER_USER"
expect "personal environment cannot be granted" 400 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"permission\":\"EDIT\"}" \
  "$BASE/api/projects/$P/environments/$APRIV_ID/members"

echo "== project EDITOR writes all shared environments =="
expect "owner promotes member to EDITOR" 200 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"role\":\"EDITOR\"}" -X PUT \
  "$BASE/api/projects/$P/members/$USER_USER"
fire -b "$USER_JAR" "$BASE/api/projects"
eq "member sees project with EDITOR access" \
  "$(jq -r --argjson id "$P" '.[]|select(.id==$id)|.access' "$BODY")" "EDITOR"
expect "editor writes shared rule" 201 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"editor","path":"/ui/editor","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"e","priority":0,"enabled":true}' \
  "$BASE/api/projects/$P/http-rules"
EDITOR_RULE="$(jget .id)"

echo "== personal environment: owner read and write =="
expect "member writes personal rule" 201 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d "{\"name\":\"personal\",\"path\":\"/ui/personal\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"text/plain\",\"responseBody\":\"p\",\"priority\":0,\"enabled\":true,\"environmentId\":$UP_ID}" \
  "$BASE/api/projects/$P/http-rules"
UP_RULE="$(jget .id)"
expect "project owner reads member personal rules" 200 -b "$ADMIN_JAR" \
  "$BASE/api/projects/$P/http-rules?environment=$UP_CODE"
eq "project owner sees personal rule" \
  "$(jq --argjson id "$UP_RULE" '[.[]|select(.id==$id)]|length' "$BODY")" "1"
expect "project owner writes member personal rule" 200 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"personal2","path":"/ui/personal","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"p","priority":0,"enabled":true}' \
  -X PUT "$BASE/api/http-rules/$UP_RULE"
expect "admin writes own private rule" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"name\":\"priv\",\"path\":\"/ui/priv\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"text/plain\",\"responseBody\":\"x\",\"priority\":0,\"enabled\":true,\"environmentId\":$APRIV_ID}" \
  "$BASE/api/projects/$P/http-rules"
PRIV_RULE="$(jget .id)"

echo "== scoped stats, logs, activity and recycle bin =="
fire -b "$ADMIN_JAR" -H 'Content-Type: application/json' -d '{"key":"privkey","value":"v"}' \
  -X PUT "$BASE/api/projects/$P/cache?environment=$APRIV_CODE"
fire -b "$USER_JAR" -H 'Content-Type: application/json' -d '{"key":"sharedkey","value":"v"}' \
  -X PUT "$BASE/api/projects/$P/cache"
expect "project owner sees full stats" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P/stats"
FULL_HTTP="$(jget .httpRules)"
expect "member sees scoped stats" 200 -b "$USER_JAR" "$BASE/api/projects/$P/stats"
SCOPED_HTTP="$(jget .httpRules)"
eq "scoped stats exclude other personal environment" "$SCOPED_HTTP" "$((FULL_HTTP - 1))"
expect "member lists logs" 200 -b "$USER_JAR" "$BASE/api/projects/$P/logs?size=200"
eq "scoped logs exclude other personal environment" \
  "$(jq --arg code "$APRIV_CODE" '[.content[]|select(.environment==$code)]|length' "$BODY")" "0"
expect "member lists activity" 200 -b "$USER_JAR" "$BASE/api/projects/$P/activity?size=200"
eq "scoped activity excludes other personal environment" \
  "$(jq --arg code "$APRIV_CODE" '[.content[]|select(.environmentCode==$code)]|length' "$BODY")" "0"
expect "project owner activity includes personal environment" 200 -b "$ADMIN_JAR" \
  "$BASE/api/projects/$P/activity?size=200"
eq "project owner sees personal activity" \
  "$(jq --arg code "$APRIV_CODE" '[.content[]|select(.environmentCode==$code)]|length > 0' "$BODY")" "true"
expect "project owner deletes private rule" 200 -b "$ADMIN_JAR" -X DELETE "$BASE/api/http-rules/$PRIV_RULE"
RECYCLE_ITEM="$(jget .recycleItemId)"
expect "member lists recycle bin" 200 -b "$USER_JAR" "$BASE/api/projects/$P/recycle"
eq "scoped recycle excludes private environment item" \
  "$(jq --argjson id "$RECYCLE_ITEM" '[.[]|select(.id==$id)]|length' "$BODY")" "0"
expect "member cannot restore private environment item" 404 -b "$USER_JAR" -X POST \
  "$BASE/api/projects/$P/recycle/$RECYCLE_ITEM/restore"
expect "project owner restores private environment item" 200 -b "$ADMIN_JAR" -X POST \
  "$BASE/api/projects/$P/recycle/$RECYCLE_ITEM/restore"

echo "== export excludes personal environments =="
expect "admin exports project" 200 -b "$ADMIN_JAR" "$BASE/api/projects/$P/export"
eq "export contains shared environments only" \
  "$(jq --arg a "$APRIV_CODE" --arg u "$UP_CODE" \
    '[.project.environments[].code | select(.==$a or .==$u)]|length' "$BODY")" "0"
eq "export rules reference shared environments only" \
  "$(jq --arg a "$APRIV_CODE" --arg u "$UP_CODE" \
    '[.project.httpRules[].environment | select(.==$a or .==$u)]|length' "$BODY")" "0"

echo "== MQ project editor paths =="
expect "editor creates topic" 201 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"uitopic"}' "$BASE/api/projects/$P/mq/topics"
TOPIC="$(jget .id)"
expect "editor creates MQ rule" 201 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"r","matchType":"ANY","replyBody":"ok","delayMs":0,"enabled":true}' \
  "$BASE/api/mq/topics/$TOPIC/rules"
expect "editor publishes" 200 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"content":"x"}' "$BASE/api/mq/topics/$TOPIC/publish"
expect "editor reads messages" 200 -b "$USER_JAR" "$BASE/api/mq/topics/$TOPIC/messages"

echo "== environment id boundaries =="
expect "same-project private env id is hidden" 404 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d "{\"name\":\"private\",\"path\":\"/ui/p\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"text/plain\",\"responseBody\":\"x\",\"priority\":0,\"enabled\":true,\"environmentId\":$APRIV_ID}" \
  "$BASE/api/projects/$P/http-rules"
expect "unknown env id is 404" 404 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d '{"name":"unknown","path":"/ui/u","method":"GET","statusCode":200,"contentType":"text/plain","responseBody":"x","priority":0,"enabled":true,"environmentId":999999}' \
  "$BASE/api/projects/$P/http-rules"
expect "admin creates unrelated project" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"code\":\"Q$RANDOM\",\"name\":\"other\"}" "$BASE/api/projects"
Q="$(jget .id)"
fire -b "$ADMIN_JAR" "$BASE/api/projects/$Q/environments"
QENV="$(jq -r '.[0].id' "$BODY")"
expect "cross-project env id rejected" 400 -b "$USER_JAR" -H 'Content-Type: application/json' \
  -d "{\"name\":\"foreign\",\"path\":\"/ui/f\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"text/plain\",\"responseBody\":\"x\",\"priority\":0,\"enabled\":true,\"environmentId\":$QENV}" \
  "$BASE/api/projects/$P/http-rules"
fire -b "$ADMIN_JAR" -X DELETE "$BASE/api/projects/$Q"

echo "== member removal cleans grants =="
fire -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"permission\":\"VIEW\"}" \
  "$BASE/api/projects/$P/environments/$DEF_ID/members"
expect "owner removes member" 204 -b "$ADMIN_JAR" -X DELETE \
  "$BASE/api/projects/$P/members/$USER_USER"
expect "removed member loses project" 403 -b "$USER_JAR" "$BASE/api/projects/$P"
fire -b "$USER_JAR" "$BASE/api/projects"
eq "removed project disappears from list" \
  "$(jq --argjson id "$P" '[.[]|select(.id==$id)]|length' "$BODY")" "0"
expect "owner re-adds member" 201 -b "$ADMIN_JAR" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER_USER\",\"role\":\"VIEWER\"}" "$BASE/api/projects/$P/members"
expect "owner lists environment grants" 200 -b "$ADMIN_JAR" \
  "$BASE/api/projects/$P/environments/$DEF_ID/members"
eq "grants cleared on member removal" "$(jq 'length' "$BODY")" "0"
expect "owner removes member again" 204 -b "$ADMIN_JAR" -X DELETE \
  "$BASE/api/projects/$P/members/$USER_USER"

echo "== cleanup =="
expect "admin deletes project" 204 -b "$ADMIN_JAR" -X DELETE "$BASE/api/projects/$P"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
