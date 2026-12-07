#!/usr/bin/env bash
# P0-7 import/export verification.
#
# Requires an isolated instance started with:
#   MOCK_SKIP_PASSWORD_CHANGE=true MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass
# Never points at resident 8081 by default; pass BASE_URL to override.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8084}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
USER_USER="${MOCK_USER_USER:-user1}"
USER_PASSWORD="${MOCK_USER_PASSWORD:-user1pass}"
COOKIE="$(mktemp -t mock-import-admin.XXXXXX)"
USER_COOKIE="$(mktemp -t mock-import-user.XXXXXX)"
WORK="$(mktemp -d -t mock-import.XXXXXX)"
SRC="IMP$(date +%s)$$"
SRC_ID=""
COPY_CODE="${SRC}-imp"
COPY_ID=""
COPY2_ID=""
PASS=0
FAIL=0

admin_api() {
  command curl -sS -b "$COOKIE" -c "$COOKIE" "$@"
}
user_api() {
  command curl -sS -b "$USER_COOKIE" -c "$USER_COOKIE" "$@"
}

cleanup() {
  for id in "$SRC_ID" "$COPY_ID" "$COPY2_ID"; do
    if [[ -n "$id" ]]; then
      admin_api -X DELETE "$BASE/api/projects/$id" >/dev/null 2>&1 || true
    fi
  done
  rm -f "$COOKIE" "$USER_COOKIE"
  rm -rf "$WORK"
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

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:300})"; fi
}

check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpected: $needle)"; fi
}

jf() { jq -r "$2" "$1" 2>/dev/null || true; }

count_eq() { # desc file category field expected
  local desc="$1" file="$2" category="$3" field="$4" expected="$5"
  check_eq "$desc" "$(jf "$file" ".counts.$category.$field // 0")" "$expected"
}

login() { # jar user password label
  local jar="$1" username="$2" password="$3" label="$4"
  local code
  code="$(command curl -sS -o "$WORK/login-$label.json" -w '%{http_code}' -c "$jar" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$username\",\"password\":\"$password\"}" \
    "$BASE/api/auth/login")"
  if [[ "$code" != "200" ]]; then
    echo "Login as '$username' failed with HTTP $code: $(cat "$WORK/login-$label.json" 2>/dev/null)" >&2
    exit 1
  fi
  if [[ "$(jf "$WORK/login-$label.json" '.mustChangePassword // false')" == "true" ]]; then
    echo "Account '$username' must change its password first; use an isolated verification instance." >&2
    exit 1
  fi
}

dry_run() { # jar file -> writes $WORK/dry.json, echoes status
  local jar="$1" file="$2"
  command curl -sS -o "$WORK/dry.json" -w '%{http_code}' -b "$jar" -c "$jar" \
    -F "file=@$file;type=application/json" "$BASE/api/import/dry-run"
}

execute_import() { # jar file mode -> writes $WORK/exec.json, echoes status
  local jar="$1" file="$2" mode="${3-}"
  local args=(-F "file=@$file;type=application/json")
  if [[ -n "$mode" ]]; then args+=(-F "mode=$mode"); fi
  command curl -sS -o "$WORK/exec.json" -w '%{http_code}' -b "$jar" -c "$jar" \
    "${args[@]}" "$BASE/api/import/execute"
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-import-export.sh" >&2
  exit 1
fi

echo "== Mode =="
mode="$(command curl -sS "$BASE/api/auth/me" | jq -r '.mode // "authenticated"')"
if [[ "$mode" == "local" ]]; then
  echo "verify-import-export.sh needs an authenticated instance with an admin and a secondary user." >&2
  echo "Start one with MOCK_ADMIN_PASSWORD and MOCK_USER_USER/MOCK_USER_PASSWORD, then set BASE_URL." >&2
  exit 1
fi

echo "== Login (admin + secondary user) =="
login "$COOKIE" "$ADMIN_USER" "$ADMIN_PASSWORD" admin
ok "admin login"
login "$USER_COOKIE" "$USER_USER" "$USER_PASSWORD" user
ok "secondary user login"

echo "== Create a project with every exported config type =="
create_code="$(admin_api -o "$WORK/project.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$SRC\",\"name\":\"Import verify $SRC\",\"description\":\"P0-7 source\"}")"
check_code "create source project" "$create_code" 201
SRC_ID="$(jf "$WORK/project.json" '.id')"
if [[ -z "$SRC_ID" || "$SRC_ID" == "null" ]]; then
  echo "Unable to create source project" >&2
  exit 1
fi

admin_api "$BASE/api/projects/$SRC_ID/environments" > "$WORK/envs.json"
DEFAULT_ENV_ID="$(jf "$WORK/envs.json" '[.[] | select(.isDefault == true)][0].id')"
dev_code="$(admin_api -o "$WORK/env-dev.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$SRC_ID/environments" -H 'Content-Type: application/json' \
  -d '{"code":"dev","name":"Dev","description":"development environment"}')"
check_code "create dev environment" "$dev_code" 201
DEV_ENV_ID="$(jf "$WORK/env-dev.json" '.id')"

http_code="$(admin_api -o "$WORK/http.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$SRC_ID/http-rules" -H 'Content-Type: application/json' \
  -d "{\"name\":\"src http\",\"path\":\"/import/src\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"value\\\":\\\"v1\\\"}\",\"delayMs\":0,\"priority\":0,\"enabled\":true,\"environmentId\":$DEV_ENV_ID}")"
check_code "create HTTP rule on dev" "$http_code" 201

method_code="$(admin_api -o "$WORK/method.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$SRC_ID/method-rules" -H 'Content-Type: application/json' \
  -d '{"className":"com.example.ImportService","methodName":"hello","argMatchType":"NONE","returnJson":"{\"ok\":1}","priority":0,"enabled":true}')"
check_code "create method rule on default env" "$method_code" 201

topic_code="$(admin_api -o "$WORK/topic.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$SRC_ID/mq/topics" -H 'Content-Type: application/json' \
  -d '{"name":"src-topic","description":"source topic"}')"
check_code "create MQ topic" "$topic_code" 201
TOPIC_ID="$(jf "$WORK/topic.json" '.id')"
rule_code="$(admin_api -o "$WORK/mqrule.json" -w '%{http_code}' -X POST \
  "$BASE/api/mq/topics/$TOPIC_ID/rules" -H 'Content-Type: application/json' \
  -d '{"name":"reply","matchType":"ANY","replyBody":"pong","delayMs":0,"enabled":true}')"
check_code "create MQ reply rule" "$rule_code" 201

cache_code="$(admin_api -o "$WORK/cache.json" -w '%{http_code}' -X PUT \
  "$BASE/api/projects/$SRC_ID/cache" -H 'Content-Type: application/json' \
  -d '{"key":"CACHE-SECRET-KEY","value":"CACHE-SECRET-VALUE","ttlSeconds":60}')"
check_code "seed cache entry" "$cache_code" 200
pub_code="$(admin_api -o "$WORK/pub.json" -w '%{http_code}' -X POST \
  "$BASE/api/mq/topics/$TOPIC_ID/publish" -H 'Content-Type: application/json' \
  -d '{"content":"MQ-SECRET-MESSAGE"}')"
check_code "seed MQ message" "$pub_code" 200

echo "== Export is credential-free and carries schema metadata =="
export_code="$(admin_api -o "$WORK/bundle.json" -w '%{http_code}' \
  "$BASE/api/projects/$SRC_ID/export")"
check_code "admin export" "$export_code" 200
check_eq "schemaVersion is 1" "$(jf "$WORK/bundle.json" '.schemaVersion')" "1"
check_eq "exported project code" "$(jf "$WORK/bundle.json" '.project.code')" "$SRC"
if [[ -n "$(jf "$WORK/bundle.json" '.exportedAt // empty')" ]]; then ok "exportedAt is present"; else bad "exportedAt is missing"; fi
if [[ -n "$(jf "$WORK/bundle.json" '.platformVersion // empty')" ]]; then ok "platformVersion is present"; else bad "platformVersion is missing"; fi
check_eq "environment is exported by code, not id" \
  "$(jf "$WORK/bundle.json" '[.project.httpRules[] | select(.name == "src http")][0].environment')" "dev"
check_eq "method rule exported on default env" \
  "$(jf "$WORK/bundle.json" '[.project.methodRules[] | select(.methodName == "hello")][0].environment')" "default"
check_eq "MQ topic exported" "$(jf "$WORK/bundle.json" '.project.mqTopics | length')" "1"

RAW_EXPORT="$(cat "$WORK/bundle.json")"
check_not_contains "export has no agentToken" "$RAW_EXPORT" "agentToken"
check_not_contains "export has no mockToken" "$RAW_EXPORT" "mockToken"
check_not_contains "export has no createdBy/updatedBy" "$RAW_EXPORT" "createdBy"
check_not_contains "export has no audit owner" "$RAW_EXPORT" "updatedBy"
check_not_contains "export has no cache keys" "$RAW_EXPORT" "CACHE-SECRET-KEY"
check_not_contains "export has no cache values" "$RAW_EXPORT" "CACHE-SECRET-VALUE"
check_not_contains "export has no MQ messages" "$RAW_EXPORT" "MQ-SECRET-MESSAGE"
check_not_contains "export has no invocation logs" "$RAW_EXPORT" "InvocationLog"

echo "== Admin-only endpoints =="
code="$(user_api -o "$WORK/user-export.json" -w '%{http_code}' "$BASE/api/projects/$SRC_ID/export")"
check_code "non-admin cannot export" "$code" 403
code="$(dry_run "$USER_COOKIE" "$WORK/bundle.json")"
check_code "non-admin cannot dry-run import" "$code" 403
code="$(execute_import "$USER_COOKIE" "$WORK/bundle.json" copy)"
check_code "non-admin cannot execute import" "$code" 403
check_not_contains "non-admin execute created nothing" "$(jf "$WORK/exec.json" '.projectCode // empty')" "$SRC"

echo "== Rejected schema versions =="
jq '.schemaVersion = 999' "$WORK/bundle.json" > "$WORK/bad-schema.json"
code="$(dry_run "$COOKIE" "$WORK/bad-schema.json")"
check_code "unsupported schemaVersion rejected" "$code" 400
check_eq "unsupported schemaVersion code" "$(jf "$WORK/dry.json" '.code')" "UNSUPPORTED_SCHEMA_VERSION"
check_eq "unsupported schemaVersion error field" "$(jf "$WORK/dry.json" '.errors[0].field')" "schemaVersion"
code="$(execute_import "$COOKIE" "$WORK/bad-schema.json" copy)"
check_code "unsupported schemaVersion execute rejected" "$code" 400
jq 'del(.schemaVersion)' "$WORK/bundle.json" > "$WORK/no-schema.json"
code="$(execute_import "$COOKIE" "$WORK/no-schema.json" copy)"
check_code "missing schemaVersion rejected" "$code" 400
check_eq "missing schemaVersion code" "$(jf "$WORK/exec.json" '.code')" "UNSUPPORTED_SCHEMA_VERSION"

echo "== Invalid field rejects the whole file and writes nothing =="
INVALID_CODE="${SRC}-bad"
jq --arg code "$INVALID_CODE" '
  .project.code = $code
  | .project.httpRules[0].statusCode = 9999
  | .project.httpRules[0].path = "/should-not-exist"
' "$WORK/bundle.json" > "$WORK/invalid.json"
code="$(execute_import "$COOKIE" "$WORK/invalid.json" copy)"
check_code "invalid field rejected" "$code" 400
check_eq "invalid field code" "$(jf "$WORK/exec.json" '.code')" "IMPORT_VALIDATION_FAILED"
check_eq "invalid field error points at rule" "$(jf "$WORK/exec.json" '.errors[0].rule')" "src http"
check_eq "invalid field error points at field" "$(jf "$WORK/exec.json" '.errors[0].field')" "statusCode"
admin_api "$BASE/api/projects" > "$WORK/projects.json"
check_eq "invalid import created no project" \
  "$(jf "$WORK/projects.json" "[.[] | select(.code == \"$INVALID_CODE\")] | length")" "0"
check_eq "invalid import did not touch source HTTP rule" \
  "$(jf "$WORK/bundle.json" '.project.httpRules[0].path')" "/import/src"

echo "== Copy mode: dry-run counts equal execute counts =="
jq --arg code "$COPY_CODE" --arg name "Copy of $SRC" '
  .project.code = $code | .project.name = $name
' "$WORK/bundle.json" > "$WORK/copy.json"
code="$(dry_run "$COOKIE" "$WORK/copy.json")"
check_code "copy dry-run" "$code" 200
check_eq "copy dry-run project does not exist" "$(jf "$WORK/dry.json" '.projectExists')" "false"
check_eq "copy dry-run env create count" "$(jf "$WORK/dry.json" '.counts.environments.create')" "1"
check_eq "copy dry-run http create count" "$(jf "$WORK/dry.json" '.counts.httpRules.create')" "1"
DRY_COUNTS="$(jq -S -c '.counts' "$WORK/dry.json")"
code="$(execute_import "$COOKIE" "$WORK/copy.json" copy)"
check_code "copy execute" "$code" 200
COPY_ID="$(jf "$WORK/exec.json" '.projectId')"
check_eq "copy created a new project code" "$(jf "$WORK/exec.json" '.projectCode')" "$COPY_CODE"
check_eq "copy execute counts equal dry-run" "$(jq -S -c '.counts' "$WORK/exec.json")" "$DRY_COUNTS"
check_eq "copy result reports copy mode" "$(jf "$WORK/exec.json" '.mode')" "copy"
check_eq "copy reports token regenerated" "$(jf "$WORK/exec.json" '.agentTokenRegenerated')" "true"
check_eq "copy requires agent reattach" "$(jf "$WORK/exec.json" '.requiresAgentReattach')" "true"
admin_api "$BASE/api/projects/$COPY_ID/http-rules" > "$WORK/copy-http.json"
check_eq "copied HTTP rule path" "$(jf "$WORK/copy-http.json" '[.[] | select(.name == "src http")][0].path')" "/import/src"
admin_api "$BASE/api/projects/$COPY_ID/environments" > "$WORK/copy-envs.json"
check_eq "copied project has dev environment" \
  "$(jf "$WORK/copy-envs.json" '[.[] | select(.code == "dev")] | length')" "1"

echo "== Merge mode: update by natural key, create new rows =="
jq '
  .project.environments += [{"code":"qa","name":"QA","description":"qa environment","isDefault":false}]
  | .project.httpRules[0].responseBody = "{\"value\":\"v2\"}"
  | .project.httpRules += [{"environment":"qa","name":"src http qa","path":"/import/qa","method":"GET","statusCode":200,"contentType":"application/json","responseBody":"qa","delayMs":0,"priority":0,"enabled":true}]
  | .project.methodRules[0].returnJson = "{\"ok\":2}"
  | .project.mqTopics[0].rules[0].replyBody = "pong2"
' "$WORK/bundle.json" > "$WORK/merge.json"

admin_api "$BASE/api/projects/$SRC_ID/tokens" > "$WORK/tokens-before.json"
TOKEN_BEFORE="$(jf "$WORK/tokens-before.json" '.agentToken')"

code="$(dry_run "$COOKIE" "$WORK/merge.json")"
check_code "merge dry-run" "$code" 200
check_eq "same code detected as existing" "$(jf "$WORK/dry.json" '.projectExists')" "true"
check_eq "copy suggestion with suffix" "$(jf "$WORK/dry.json" '.suggestedCopyCode')" "${SRC}-2"
count_eq "merge env creates" "$WORK/dry.json" environments create 1
count_eq "merge env skips" "$WORK/dry.json" environments skip 2
count_eq "merge http updates" "$WORK/dry.json" httpRules update 1
count_eq "merge http creates" "$WORK/dry.json" httpRules create 1
count_eq "merge method updates" "$WORK/dry.json" methodRules update 1
count_eq "merge topic skips" "$WORK/dry.json" mqTopics skip 1
count_eq "merge mq rule updates" "$WORK/dry.json" mqRules update 1
DRY_COUNTS="$(jq -S -c '.counts' "$WORK/dry.json")"

code="$(execute_import "$COOKIE" "$WORK/merge.json" merge)"
check_code "merge execute" "$code" 200
check_eq "merge targets the existing project" "$(jf "$WORK/exec.json" '.projectId')" "$SRC_ID"
check_eq "merge keeps the existing code" "$(jf "$WORK/exec.json" '.projectCode')" "$SRC"
check_eq "merge execute counts equal dry-run" "$(jq -S -c '.counts' "$WORK/exec.json")" "$DRY_COUNTS"
check_eq "merge result reports merge mode" "$(jf "$WORK/exec.json" '.mode')" "merge"
check_contains "merge result states one-way import" "$(jf "$WORK/exec.json" '.notes | join(" ")')" "不会删除"

admin_api "$BASE/api/projects/$SRC_ID/tokens" > "$WORK/tokens-after.json"
TOKEN_AFTER="$(jf "$WORK/tokens-after.json" '.agentToken')"
if [[ -n "$TOKEN_BEFORE" && -n "$TOKEN_AFTER" && "$TOKEN_BEFORE" != "$TOKEN_AFTER" ]]; then
  ok "merge regenerated the Agent Token"
else
  bad "merge must regenerate the Agent Token"
fi
admin_api "$BASE/api/projects/$SRC_ID/http-rules" > "$WORK/merged-http.json"
check_eq "merged HTTP rule was overwritten" \
  "$(jf "$WORK/merged-http.json" '[.[] | select(.name == "src http")][0].responseBody')" '{"value":"v2"}'
check_eq "merged project has qa environment" \
  "$(admin_api "$BASE/api/projects/$SRC_ID/environments" | jq '[.[] | select(.code == "qa")] | length')" "1"
check_eq "merged project still has one HTTP rule per key (no duplicates)" \
  "$(jf "$WORK/merged-http.json" '[.[] | select(.name == "src http")] | length')" "1"

echo "== Merge is idempotent on natural keys =="
code="$(dry_run "$COOKIE" "$WORK/merge.json")"
check_code "idempotent dry-run" "$code" 200
count_eq "second merge creates nothing" "$WORK/dry.json" environments create 0
count_eq "second merge updates nothing (env)" "$WORK/dry.json" environments update 0
count_eq "second merge updates nothing (http)" "$WORK/dry.json" httpRules update 0
count_eq "second merge updates nothing (method)" "$WORK/dry.json" methodRules update 0
count_eq "second merge updates nothing (mq rule)" "$WORK/dry.json" mqRules update 0
count_eq "second merge skips every HTTP rule" "$WORK/dry.json" httpRules skip 2

echo "== Default environment conflict keeps the target default =="
jq '(.project.environments[] | select(.code == "default")).isDefault = false
  | (.project.environments[] | select(.code == "dev")).isDefault = true' "$WORK/merge.json" > "$WORK/conflict.json"
code="$(dry_run "$COOKIE" "$WORK/conflict.json")"
check_code "conflict dry-run" "$code" 200
DRY_CONFLICT="$(cat "$WORK/dry.json")"
check_contains "dry-run reports default conflict" "$DRY_CONFLICT" "默认环境冲突"
check_eq "dry-run does not freeze the file default" "$(jf "$WORK/dry.json" '.canImport')" "true"
code="$(execute_import "$COOKIE" "$WORK/conflict.json" merge)"
check_code "conflict merge executes" "$code" 200
EXEC_CONFLICT="$(cat "$WORK/exec.json")"
check_contains "result notes the default conflict" "$EXEC_CONFLICT" "默认环境冲突"
admin_api "$BASE/api/projects/$SRC_ID/environments" > "$WORK/after-conflict-envs.json"
check_eq "target keeps exactly one default environment" \
  "$(jf "$WORK/after-conflict-envs.json" '[.[] | select(.isDefault == true)] | length')" "1"
check_eq "target default environment is still default" \
  "$(jf "$WORK/after-conflict-envs.json" '[.[] | select(.isDefault == true)][0].code')" "default"

echo "== Same-code copy mode creates a suffixed project =="
code="$(dry_run "$COOKIE" "$WORK/merge.json")"
check_code "same-code copy dry-run" "$code" 200
check_eq "same-code copy suggestion" "$(jf "$WORK/dry.json" '.suggestedCopyCode')" "${SRC}-2"
code="$(execute_import "$COOKIE" "$WORK/merge.json" copy)"
check_code "same-code copy execute" "$code" 200
COPY2_ID="$(jf "$WORK/exec.json" '.projectId')"
check_eq "copy has suffixed code" "$(jf "$WORK/exec.json" '.projectCode')" "${SRC}-2"
check_eq "copy name is marked as 副本" \
  "$(jf "$WORK/exec.json" '.projectName')" "Import verify $SRC (副本)"
check_eq "copy result notes the copy action" "$(jf "$WORK/exec.json" '.notes | map(select(test("已新建副本"))) | length')" "1"

echo "== 20MB limit returns a structured 413 =="
python3 - "$WORK/big.json" <<'PY'
import json, sys
pad = "x" * (21 * 1024 * 1024)
with open(sys.argv[1], "w") as handle:
    json.dump({"schemaVersion": 1, "project": {"code": "BIG", "name": "big", "description": pad}}, handle)
PY
code="$(execute_import "$COOKIE" "$WORK/big.json" copy)"
check_code "over-20MB file rejected" "$code" 413
check_eq "over-20MB error code" "$(jf "$WORK/exec.json" '.code')" "IMPORT_FILE_TOO_LARGE"
admin_api "$BASE/api/projects" > "$WORK/projects-final.json"
check_eq "over-20MB import created no project" \
  "$(jf "$WORK/projects-final.json" '[.[] | select(.code == "BIG")] | length')" "0"

echo "== Invalid JSON is rejected =="
printf '{not-json' > "$WORK/broken.json"
code="$(execute_import "$COOKIE" "$WORK/broken.json" copy)"
check_code "invalid JSON rejected" "$code" 400
check_eq "invalid JSON error code" "$(jf "$WORK/exec.json" '.code')" "IMPORT_VALIDATION_FAILED"

echo
echo "PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -gt 0 ]]; then
  exit 1
fi
