#!/usr/bin/env bash
# P0-4 HTTP completeness: body matching, specificity ordering and multi-value response headers.
# Requires a running instance; use BASE_URL / MOCK_ADMIN_* overrides. Never mutates resident 8081 data
# unless BASE_URL explicitly points there and the account has already completed its password change.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8083}"
PROJECT_CODE="${MOCK_PROJECT:-DEMO}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-http-completeness-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-http-completeness.XXXXXX)"
PASS=0
FAIL=0
CLEANUP_FILE="$WORK_DIR/cleanup-urls"
: > "$CLEANUP_FILE"

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

cleanup() {
  if [[ -f "$CLEANUP_FILE" ]]; then
    while IFS= read -r url; do
      [[ -n "$url" ]] && api -X DELETE "$url" >/dev/null 2>&1 || true
    done < "$CLEANUP_FILE"
  fi
  rm -f "$COOKIE_JAR"
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

ok() {
  PASS=$((PASS + 1))
  echo "  [PASS] $1"
}

bad() {
  FAIL=$((FAIL + 1))
  echo "  [FAIL] $1"
}

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:200})"; fi
}

check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (leaked '$needle')"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

post_rule_payload() { # name payload
  local name="$1" payload="$2" code
  code="$(api -o "$WORK_DIR/rule.json" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' -d "$payload")"
  if [[ "$code" != "201" ]]; then
    bad "create rule $name (HTTP $code: $(cat "$WORK_DIR/rule.json" 2>/dev/null))"
    echo ""
    return 1
  fi
  local id
  id="$(jq -r '.id // empty' "$WORK_DIR/rule.json")"
  printf '%s\n' "$BASE/api/http-rules/$id" >> "$CLEANUP_FILE"
  echo "$id"
}

create_rule() { # name path method bodyType bodyValue priority responseBody headersJson
  local name="$1" path="$2" method="$3" type="$4" value="$5" priority="$6" body="$7" headers="$8"
  local payload
  payload="$(jq -n \
    --arg name "$name" --arg path "$path" --arg method "$method" \
    --arg type "$type" --arg value "$value" --arg body "$body" \
    --argjson priority "$priority" --argjson headers "$headers" '
    {name:$name, path:$path, method:$method,
     bodyMatchType:$type,
     bodyMatchValue:(if $type == "NONE" then null else $value end),
     statusCode:200, contentType:"application/json", responseBody:$body,
     responseHeaders:$headers, delayMs:0, priority:$priority, enabled:true}')"
  post_rule_payload "$name" "$payload"
}

expect_rule_400() { # desc payload
  local desc="$1" payload="$2" code
  code="$(api -o "$WORK_DIR/rule-400.json" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$project_id/http-rules" -H 'Content-Type: application/json' -d "$payload")"
  check_code "$desc" "$code" 400
}

request() { # method path [body]
  local method="$1" path="$2" body="${3-}" code
  : > "$WORK_DIR/headers"
  : > "$WORK_DIR/body"
  if [[ -n "$body" ]]; then
    code="$(command curl -sS -D "$WORK_DIR/headers" -o "$WORK_DIR/body" -w '%{http_code}' \
      -X "$method" "$BASE/mock/$PROJECT_CODE$path" \
      -H 'Content-Type: application/json' --data-binary "$body")"
  else
    code="$(command curl -sS -D "$WORK_DIR/headers" -o "$WORK_DIR/body" -w '%{http_code}' \
      -X "$method" "$BASE/mock/$PROJECT_CODE$path")"
  fi
  echo "$code"
}

log_rows() {
  api "$BASE/api/projects/$project_id/logs?type=HTTP&matched=$1&size=200"
}

log_field() { # matched target field [ruleId]
  local matched="$1" target="$2" field="$3" rule_id="${4-}"
  log_rows "$matched" | jq -r \
    --arg t "$target" --arg f "$field" --arg rid "$rule_id" '
      .content
      | map(select((.target // "") == $t and ($rid == "" or ((.ruleId // "") | tostring) == $rid)))
      | if length == 0 then "" else (.[0][$f] | if . == null then "" else tostring end) end'
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-http-completeness.sh" >&2
  exit 1
fi

echo "== Mode =="
mode="$(command curl -sS "$BASE/api/auth/me" | jq -r '.mode // "authenticated"')"
if [[ "$mode" == "local" ]]; then
  echo "  local single-user mode (no login)"
else
  echo "== Login =="
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login as '$ADMIN_USER' failed with HTTP $login_code: $(cat "$WORK_DIR/login.json" 2>/dev/null)" >&2
    exit 1
  fi
  if [[ "$(jq -r '.mustChangePassword // false' "$WORK_DIR/login.json")" == "true" ]]; then
    echo "Account '$ADMIN_USER' must change its password first." >&2
    echo "Use an isolated instance with MOCK_SKIP_PASSWORD_CHANGE=true or complete the change first." >&2
    exit 1
  fi
fi

project_id="$(api "$BASE/api/projects" | jq -r --arg code "$PROJECT_CODE" '.[] | select(.code==$code) | .id' | head -1)"
if [[ -z "$project_id" || "$project_id" == "null" ]]; then
  echo "Project '$PROJECT_CODE' not found." >&2
  exit 1
fi
suffix="$RANDOM$RANDOM$RANDOM"
base_path="/pc-$suffix"
echo "  project $PROJECT_CODE id=$project_id"

echo "== Rule model defaults and validation =="
seeded_type="$(api "$BASE/api/projects/$project_id/http-rules" | jq -r '.[0].bodyMatchType // empty')"
check_eq "seed/legacy rule reports bodyMatchType=NONE" "$seeded_type" "NONE"
seeded_headers="$(api "$BASE/api/projects/$project_id/http-rules" | jq -r '.[0].responseHeaders // {} | type')"
check_eq "responseHeaders is serialized as an object" "$seeded_headers" "object"

expect_rule_400 "invalid JSON bodyMatchValue is rejected" "$(jq -n \
  --arg name "bad-json-$suffix" --arg path "$base_path/bad" \
  '{name:$name,path:$path,method:"POST",bodyMatchType:"JSON",bodyMatchValue:"{bad",
    statusCode:200,contentType:"application/json",responseBody:"{}"}')"
expect_rule_400 "empty EXACT bodyMatchValue is rejected" "$(jq -n \
  --arg name "empty-exact-$suffix" --arg path "$base_path/empty" \
  '{name:$name,path:$path,method:"POST",bodyMatchType:"EXACT",bodyMatchValue:" ",
    statusCode:200,contentType:"application/json",responseBody:"{}"}')"
expect_rule_400 "unknown bodyMatchType is rejected" "$(jq -n \
  --arg name "bad-type-$suffix" --arg path "$base_path/type" \
  '{name:$name,path:$path,method:"POST",bodyMatchType:"REGEX",bodyMatchValue:"x",
    statusCode:200,contentType:"application/json",responseBody:"{}"}')"

echo "== Same path, different EXACT bodies =="
exact_a="$(create_rule "exact-a-$suffix" "$base_path/exact" "POST" "EXACT" '{"kind":"a"}' 10 '{"rule":"exact-a"}' '{"X-Case":["a"]}')" || exit 1
exact_b="$(create_rule "exact-b-$suffix" "$base_path/exact" "POST" "EXACT" '{"kind":"b"}' 10 '{"rule":"exact-b"}' '{"X-Case":["b"]}')" || exit 1
if [[ -z "$exact_a" || -z "$exact_b" ]]; then exit 1; fi

code="$(request POST "$base_path/exact" '{"kind":"a"}')"
check_eq "EXACT body a status" "$code" "200"
check_contains "EXACT body a hits rule a" "$(cat "$WORK_DIR/body")" '"rule":"exact-a"'
check_eq "EXACT body a response rule id" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$exact_a"

code="$(request POST "$base_path/exact" '{"kind":"b"}')"
check_eq "EXACT body b status" "$code" "200"
check_contains "EXACT body b hits rule b" "$(cat "$WORK_DIR/body")" '"rule":"exact-b"'
check_eq "EXACT body b response rule id" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$exact_b"
check_eq "EXACT hit log ruleId" "$(log_field true "POST $base_path/exact" ruleId "$exact_b")" "$exact_b"
check_eq "EXACT hit log ruleName" "$(log_field true "POST $base_path/exact" ruleName "$exact_b")" "exact-b-$suffix"

echo "== CONTAINS =="
contains_id="$(create_rule "contains-$suffix" "$base_path/contains" "POST" "CONTAINS" 'needle' 10 '{"rule":"contains"}' '{"X-Custom":["contains"]}')" || exit 1
code="$(request POST "$base_path/contains" 'prefix needle suffix')"
check_eq "CONTAINS hit status" "$code" "200"
check_contains "CONTAINS hit body" "$(cat "$WORK_DIR/body")" '"rule":"contains"'
code="$(request POST "$base_path/contains" 'haystack only')"
check_eq "CONTAINS miss status" "$code" "404"
check_eq "CONTAINS miss reason" "$(log_field false "POST $base_path/contains" missReason)" "BODY_MISMATCH"

echo "== JSON subset =="
json_id="$(create_rule "json-$suffix" "$base_path/json" "POST" "JSON" \
  '{"user":{"name":"alice","roles":["admin","dev"]},"active":true}' 10 \
  '{"rule":"json-subset"}' '{"X-Custom":["json"]}')" || exit 1
json_hit='{"user":{"name":"alice","roles":["admin","dev"],"id":7},"active":true,"extra":"ignored"}'
code="$(request POST "$base_path/json" "$json_hit")"
check_eq "JSON superset object/array hit status" "$code" "200"
check_contains "JSON subset hit body" "$(cat "$WORK_DIR/body")" '"rule":"json-subset"'
code="$(request POST "$base_path/json" '{"user":{"name":"alice","roles":["admin"]},"active":true}')"
check_eq "JSON array length mismatch status" "$code" "404"
check_eq "JSON array length mismatch reason" "$(log_field false "POST $base_path/json" missReason)" "BODY_MISMATCH"
code="$(request POST "$base_path/json" '{"user":{"name":"alice","roles":["admin","dev"]},"active":"true"}')"
check_eq "JSON type mismatch status" "$code" "404"
code="$(request POST "$base_path/json" '{not json')"
check_eq "invalid request JSON status" "$code" "404"
check_eq "invalid request JSON reason" "$(log_field false "POST $base_path/json" missReason)" "BODY_INVALID"

echo "== Specificity: generic vs body rule (same priority) =="
generic_id="$(create_rule "generic-$suffix" "$base_path/order" "POST" "NONE" '' 5 '{"winner":"generic"}' '{}')" || exit 1
specific_id="$(create_rule "specific-$suffix" "$base_path/order" "POST" "EXACT" '{"type":"create"}' 5 '{"winner":"specific"}' '{}')" || exit 1
code="$(request POST "$base_path/order" '{"type":"create"}')"
check_eq "body rule wins over generic rule status" "$code" "200"
check_contains "body rule wins over generic rule body" "$(cat "$WORK_DIR/body")" '"winner":"specific"'
check_eq "body rule wins rule id" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$specific_id"
check_not_contains "generic rule did not win" "$(cat "$WORK_DIR/body")" '"winner":"generic"'

echo "== Specificity: condition count and literal path =="
cond_generic_id="$(post_rule_payload "cond-generic-$suffix" "$(jq -n \
  --arg name "cond-generic-$suffix" --arg path "$base_path/cond" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{\"winner\":\"cond-generic\"}",priority:5,enabled:true}')")" || exit 1
cond_query_id="$(post_rule_payload "cond-query-$suffix" "$(jq -n \
  --arg name "cond-query-$suffix" --arg path "$base_path/cond" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{\"winner\":\"cond-query\"}",matchQuery:{phase:"one"},priority:5,enabled:true}')")" || exit 1
code="$(request GET "$base_path/cond?phase=one")"
check_eq "query-condition rule beats generic rule status" "$code" "200"
check_contains "more query conditions win" "$(cat "$WORK_DIR/body")" '"winner":"cond-query"'
check_eq "query-condition rule id used" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$cond_query_id"
code="$(request GET "$base_path/cond")"
check_contains "generic rule still serves requests without the query" "$(cat "$WORK_DIR/body")" '"winner":"cond-generic"'

path_wildcard_id="$(create_rule "path-wild-$suffix" "$base_path/lit/**" "GET" "NONE" '' 5 '{"winner":"path-wildcard"}' '{}')" || exit 1
path_literal_id="$(create_rule "path-literal-$suffix" "$base_path/lit/item" "GET" "NONE" '' 5 '{"winner":"path-literal"}' '{}')" || exit 1
code="$(request GET "$base_path/lit/item")"
check_eq "literal path rule status" "$code" "200"
check_contains "more literal / fewer wildcard segments win" "$(cat "$WORK_DIR/body")" '"winner":"path-literal"'
check_eq "literal path rule id used" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$path_literal_id"
code="$(request GET "$base_path/lit/other")"
check_contains "wildcard rule still matches other paths" "$(cat "$WORK_DIR/body")" '"winner":"path-wildcard"'

echo "== Body too large =="
large_id="$(create_rule "large-$suffix" "$base_path/large" "POST" "CONTAINS" 'needle' 10 '{"rule":"large"}' '{}')" || exit 1
python3 - "$WORK_DIR/large.bin" <<'PY'
import sys
with open(sys.argv[1], "wb") as handle:
    handle.write(b"needle")
    handle.write(b"x" * (1024 * 1024))
PY
code="$(request POST "$base_path/large" "@$WORK_DIR/large.bin")"
check_eq "body over 1MB status" "$code" "404"
check_eq "body over 1MB reason" "$(log_field false "POST $base_path/large" missReason)" "BODY_TOO_LARGE"

echo "== Multi-value response headers =="
headers_id="$(create_rule "headers-$suffix" "$base_path/headers" "GET" "NONE" '' 10 '{"rule":"headers"}' \
  '{"Location":["/after"],"Set-Cookie":["a=1; Path=/","b=2; Path=/"],"X-Custom":["custom"],"Content-Type":["text/plain"],"X-Mock-Rule-Id":["999"]}')" || exit 1
code="$(request GET "$base_path/headers")"
check_eq "response header rule status" "$code" "200"
headers_dump="$(cat "$WORK_DIR/headers")"
check_contains "Location header returned" "$headers_dump" "Location: /after"
check_eq "two Set-Cookie headers returned" "$(grep -ci '^set-cookie:' "$WORK_DIR/headers")" "2"
check_contains "first Set-Cookie value returned" "$headers_dump" "a=1; Path=/"
check_contains "second Set-Cookie value returned" "$headers_dump" "b=2; Path=/"
check_contains "X-Custom header returned" "$headers_dump" "X-Custom: custom"
check_eq "platform X-Mock-Rule-Id not overridden" "$(grep -i '^x-mock-rule-id:' "$WORK_DIR/headers" | tr -d '\r' | awk '{print $2}')" "$headers_id"
check_contains "contentType field wins over responseHeaders Content-Type" "$headers_dump" "Content-Type: application/json"
check_not_contains "Content-Type response header override ignored" "$headers_dump" "Content-Type: text/plain"
stored_headers="$(api "$BASE/api/projects/$project_id/http-rules" | jq -r --arg id "$headers_id" '.[] | select(.id==($id|tonumber)) | .responseHeaders["Set-Cookie"] | length')"
check_eq "responseHeaders stores both Set-Cookie values" "$stored_headers" "2"

expect_rule_400 "Content-Length is rejected" "$(jq -n \
  --arg name "hop-$suffix" --arg path "$base_path/hop" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{}",responseHeaders:{"Content-Length":["10"]}}')"
expect_rule_400 "Transfer-Encoding is rejected" "$(jq -n \
  --arg name "hop2-$suffix" --arg path "$base_path/hop2" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{}",responseHeaders:{"Transfer-Encoding":["chunked"]}}')"
expect_rule_400 "Connection is rejected" "$(jq -n \
  --arg name "hop3-$suffix" --arg path "$base_path/hop3" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{}",responseHeaders:{"Connection":["close"]}}')"
expect_rule_400 "invalid header name is rejected" "$(jq -n \
  --arg name "badhdr-$suffix" --arg path "$base_path/badhdr" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{}",responseHeaders:{"Bad Header":["x"]}}')"
expect_rule_400 "CR/LF in header value is rejected" "$(jq -n \
  --arg name "crlf-$suffix" --arg path "$base_path/crlf" \
  '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
    responseBody:"{}",responseHeaders:{"X-Custom":["ok\r\nInjected: yes"]}}')"

echo "== 404 does not inherit response headers =="
code="$(request POST "$base_path/headers")"
check_eq "method mismatch returns 404" "$code" "404"
check_not_contains "404 has no X-Custom" "$(cat "$WORK_DIR/headers")" "X-Custom: custom"
check_not_contains "404 has no Location" "$(cat "$WORK_DIR/headers")" "Location: /after"
check_eq "404 has no Set-Cookie" "$(grep -ci '^set-cookie:' "$WORK_DIR/headers")" "0"

echo "== Logs expose hit rule and body miss reasons =="
check_eq "BODY_INVALID reason present" "$(log_field false "POST $base_path/json" missReason)" "BODY_INVALID"
check_eq "BODY_MISMATCH reason present" "$(log_field false "POST $base_path/contains" missReason)" "BODY_MISMATCH"
check_eq "BODY_TOO_LARGE reason present" "$(log_field false "POST $base_path/large" missReason)" "BODY_TOO_LARGE"
check_eq "JSON hit log ruleId" "$(log_field true "POST $base_path/json" ruleId "$json_id")" "$json_id"
check_eq "specific rule hit log ruleName" "$(log_field true "POST $base_path/order" ruleName "$specific_id")" "specific-$suffix"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
