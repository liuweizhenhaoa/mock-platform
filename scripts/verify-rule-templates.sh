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
  # Re-read /me with the session cookie so actor assertions use the logged-in username.
  me_json="$(api "$BASE/api/auth/me")"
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

echo "== Version history =="
api "$BASE/api/projects/$PROJECT_ID/rule-templates/$HTTP_TEMPLATE_ID/versions" > "$WORK_DIR/versions1.json"
check_eq "create records version 1" "$(jq 'length' "$WORK_DIR/versions1.json")" "1"
check_eq "version 1 summary" "$(jq -r '.[0].summary' "$WORK_DIR/versions1.json")" "创建模板"
check_eq "version 1 number" "$(jq -r '.[0].versionNumber' "$WORK_DIR/versions1.json")" "1"
check_eq "version actor is current user" \
  "$(jq -r '.[0].actor' "$WORK_DIR/versions1.json")" "$(echo "$me_json" | jq -r '.username')"
check_eq "version 1 payload" "$(jq -r '.[0].payload' "$WORK_DIR/versions1.json")" "$http_payload"

http_payload_v2='{"name":"JSON list v2","path":"/api/list2","method":"GET","bodyMatchType":"NONE","statusCode":200,"contentType":"application/json","responseBody":"{\"items\":[1]}","delayMs":0,"priority":1}'
code="$(api -o "$WORK_DIR/updated.json" -w '%{http_code}' -X PUT -H 'Content-Type: application/json' \
  -d "{\"name\":\"JSON list\",\"resourceType\":\"HTTP\",\"payload\":$(jq -Rn --arg v "$http_payload_v2" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/$HTTP_TEMPLATE_ID")"
check_code "update template" "$code" 200
check_eq "update keeps template id" "$(json_field "$WORK_DIR/updated.json" '.id')" "$HTTP_TEMPLATE_ID"
api "$BASE/api/projects/$PROJECT_ID/rule-templates/$HTTP_TEMPLATE_ID/versions" > "$WORK_DIR/versions2.json"
check_eq "update records version 2" "$(jq 'length' "$WORK_DIR/versions2.json")" "2"
check_eq "latest version summary" "$(jq -r '.[0].summary' "$WORK_DIR/versions2.json")" "更新模板"
check_eq "latest version payload" "$(jq -r '.[0].payload' "$WORK_DIR/versions2.json")" "$http_payload_v2"
check_eq "version 1 keeps original payload" \
  "$(jq -r '.[1].payload' "$WORK_DIR/versions2.json")" "$http_payload"

code="$(api -o "$WORK_DIR/type-change.json" -w '%{http_code}' -X PUT -H 'Content-Type: application/json' \
  -d "{\"name\":\"JSON list\",\"resourceType\":\"METHOD\",\"payload\":$(jq -Rn --arg v "$method_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/$HTTP_TEMPLATE_ID")"
check_code "template type change rejected" "$code" 400

code="$(api -o "$WORK_DIR/rename-fixture.json" -w '%{http_code}' -H 'Content-Type: application/json' \
  -d "{\"name\":\"Rename me\",\"resourceType\":\"HTTP\",\"payload\":$(jq -Rn --arg v "$http_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates")"
check_code "create rename fixture" "$code" 201
rename_id="$(json_field "$WORK_DIR/rename-fixture.json" '.id')"
code="$(api -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: application/json' \
  -d "{\"name\":\"json list\",\"resourceType\":\"HTTP\",\"payload\":$(jq -Rn --arg v "$http_payload" '$v')}" \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/$rename_id")"
check_code "rename to existing name rejected" "$code" 409
code="$(api -o /dev/null -w '%{http_code}' -X DELETE \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/$rename_id")"
check_code "delete rename fixture" "$code" 204

echo "== Export & import =="
code="$(api -D "$WORK_DIR/export.headers" -o "$WORK_DIR/pack.json" -w '%{http_code}' \
  "$BASE/api/projects/$PROJECT_ID/rule-templates/export")"
check_code "export template pack" "$code" 200
check_eq "export schema version" "$(jq -r '.schemaVersion' "$WORK_DIR/pack.json")" "1"
check_eq "export project code" "$(jq -r '.projectCode' "$WORK_DIR/pack.json")" "$PROJECT_CODE"
check_eq "export template count" "$(jq '.templates | length' "$WORK_DIR/pack.json")" "2"
if grep -qi '^content-disposition:.*attachment' "$WORK_DIR/export.headers"; then
  ok "export sets download filename"
else
  bad "export missing content-disposition attachment"
fi

code="$(api -o "$WORK_DIR/dry-other.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "dry-run into empty project" "$code" 200
check_eq "dry-run total" "$(jq -r '.total' "$WORK_DIR/dry-other.json")" "2"
check_eq "dry-run create count" "$(jq -r '.create' "$WORK_DIR/dry-other.json")" "2"
check_eq "dry-run update count" "$(jq -r '.update' "$WORK_DIR/dry-other.json")" "0"
check_eq "dry-run canImport" "$(jq -r '.canImport' "$WORK_DIR/dry-other.json")" "true"

code="$(api -o "$WORK_DIR/import-merge.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" -F "mode=merge" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/execute")"
check_code "execute merge import" "$code" 200
check_eq "merge import created" "$(jq -r '.created' "$WORK_DIR/import-merge.json")" "2"
check_eq "merge import updated" "$(jq -r '.updated' "$WORK_DIR/import-merge.json")" "0"
api "$BASE/api/projects/$OTHER_ID/rule-templates" > "$WORK_DIR/other-list1.json"
check_eq "imported templates listed" "$(jq 'length' "$WORK_DIR/other-list1.json")" "2"
imported_id="$(jq -r '.[] | select(.resourceType=="HTTP") | .id' "$WORK_DIR/other-list1.json" | head -1)"
api "$BASE/api/projects/$OTHER_ID/rule-templates/$imported_id/versions" > "$WORK_DIR/imported-versions.json"
check_eq "imported template records version" "$(jq 'length' "$WORK_DIR/imported-versions.json")" "1"
check_eq "imported version summary" "$(jq -r '.[0].summary' "$WORK_DIR/imported-versions.json")" "导入创建模板"

code="$(api -o "$WORK_DIR/dry-same.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "dry-run with same names" "$code" 200
check_eq "dry-run conflict update count" "$(jq -r '.update' "$WORK_DIR/dry-same.json")" "2"
check_eq "dry-run conflict hints" "$(jq '.conflicts | length' "$WORK_DIR/dry-same.json")" "2"

code="$(api -o "$WORK_DIR/import-overwrite.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" -F "mode=merge" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/execute")"
check_code "execute merge overwrite" "$code" 200
check_eq "merge overwrite updated" "$(jq -r '.updated' "$WORK_DIR/import-overwrite.json")" "2"
api "$BASE/api/projects/$OTHER_ID/rule-templates/$imported_id/versions" > "$WORK_DIR/overwrite-versions.json"
check_eq "overwrite appends version" "$(jq 'length' "$WORK_DIR/overwrite-versions.json")" "2"
check_eq "overwrite version summary" "$(jq -r '.[0].summary' "$WORK_DIR/overwrite-versions.json")" "导入覆盖模板内容"

code="$(api -o "$WORK_DIR/import-copy.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" -F "mode=copy" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/execute")"
check_code "execute copy import" "$code" 200
check_eq "copy import created" "$(jq -r '.created' "$WORK_DIR/import-copy.json")" "2"
api "$BASE/api/projects/$OTHER_ID/rule-templates" > "$WORK_DIR/other-list2.json"
check_eq "copy import keeps originals" "$(jq 'length' "$WORK_DIR/other-list2.json")" "4"
check_eq "copy import renames duplicates" \
  "$(jq '[.[] | select(.name | endswith("(副本)"))] | length' "$WORK_DIR/other-list2.json")" "2"

echo "== Invalid packs are atomic =="
jq -n '{schemaVersion:1,templates:[
  {name:"Good",resourceType:"HTTP",payload:"{\"path\":\"/ok\",\"method\":\"GET\"}"},
  {name:"Bad",resourceType:"HTTP",payload:"{}"}
]}' > "$WORK_DIR/bad-pack.json"
code="$(api -o "$WORK_DIR/bad-dry.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/bad-pack.json;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "invalid payload rejected on dry-run" "$code" 400
code="$(api -o "$WORK_DIR/bad-execute.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/bad-pack.json;type=application/json" -F "mode=merge" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/execute")"
check_code "invalid payload rejected on execute" "$code" 400
api "$BASE/api/projects/$OTHER_ID/rule-templates" > "$WORK_DIR/other-list3.json"
check_eq "invalid pack writes nothing" "$(jq 'length' "$WORK_DIR/other-list3.json")" "4"

code="$(api -o "$WORK_DIR/bad-json.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/export.headers;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "non-JSON file rejected" "$code" 400

jq -n '{schemaVersion:2,templates:[]}' > "$WORK_DIR/future-pack.json"
code="$(api -o "$WORK_DIR/future.json" -w '%{http_code}' \
  -F "file=@$WORK_DIR/future-pack.json;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "unsupported schema rejected" "$code" 400

jq -n '{schemaVersion:1,templates:[]}' > "$WORK_DIR/empty-pack.json"
code="$(api -o /dev/null -w '%{http_code}' \
  -F "file=@$WORK_DIR/empty-pack.json;type=application/json" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/dry-run")"
check_code "empty pack rejected" "$code" 400

code="$(api -o /dev/null -w '%{http_code}' \
  -F "file=@$WORK_DIR/pack.json;type=application/json" -F "mode=replace" \
  "$BASE/api/projects/$OTHER_ID/rule-templates/import/execute")"
check_code "unsupported import mode rejected" "$code" 400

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
