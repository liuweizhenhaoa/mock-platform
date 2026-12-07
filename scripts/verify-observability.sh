#!/usr/bin/env bash
# End-to-end checks for P0-3 observability: rule ids, miss reasons, durations, redaction.
# Portable on macOS: no GNU date, jq falls back to python3.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://localhost:8081}"
PROJECT_CODE="${MOCK_PROJECT:-DEMO}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-observability-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-observability.XXXXXX)"
PASS=0
FAIL=0
cleanup_urls=()

HAVE_JQ=0
command -v jq >/dev/null 2>&1 && HAVE_JQ=1
HAVE_PY=0
command -v python3 >/dev/null 2>&1 && HAVE_PY=1

curl() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

cleanup() {
  for url in "${cleanup_urls[@]:-}"; do
    curl -X DELETE "$url" >/dev/null 2>&1 || true
  done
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

check_contains_i() {
  local desc="$1" text="$2" needle="$3"
  if printf '%s' "$text" | grep -qiF -- "$needle"; then ok "$desc"; else bad "$desc (actual: ${text:0:200})"; fi
}

check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (leaked '$needle')"; fi
}

check_positive() {
  local desc="$1" value="$2"
  if [[ "$value" =~ ^[0-9]+$ ]] && [[ "$value" -ge 1 ]]; then
    ok "$desc (${value}ms)"
  else
    bad "$desc (expected a positive integer, got '$value')"
  fi
}

check_id() {
  local desc="$1" value="$2"
  if [[ "$value" =~ ^[0-9]+$ ]] && [[ "$value" -ge 1 ]]; then
    ok "$desc (#$value)"
  else
    bad "$desc (expected a rule id, got '$value')"
  fi
}

check_min() {
  local desc="$1" value="$2" min="$3"
  if [[ "$value" =~ ^[0-9]+$ ]] && [[ "$value" -ge "$min" ]]; then
    ok "$desc (${value}ms >= ${min}ms)"
  else
    bad "$desc (expected >= ${min}ms, got '$value')"
  fi
}

logs_for() {
  curl "$BASE/api/projects/$project_id/logs?type=$1&matched=$2&size=100"
}

# Extracts a field from the newest log row whose target contains $2.
log_field() {
  local json="$1" target="$2" field="$3"
  if [[ "$HAVE_JQ" == "1" ]]; then
    printf '%s' "$json" | jq -r --arg t "$target" --arg f "$field" '
      .content
      | map(select((.target // "") | contains($t))) as $rows
      | if ($rows | length) == 0 then ""
        else ($rows[0][$f] | if . == null then "" else tostring end)
        end'
  elif [[ "$HAVE_PY" == "1" ]]; then
    printf '%s' "$json" | TARGET="$target" FIELD="$field" python3 -c '
import json, os, sys
data = json.load(sys.stdin)
target = os.environ["TARGET"]
field = os.environ["FIELD"]
for row in data.get("content", []):
    if target in (row.get("target") or ""):
        value = row.get(field)
        if isinstance(value, bool):
            print("true" if value else "false")
        elif value is None:
            print("")
        else:
            print(value)
        break
'
  else
    echo ""
  fi
}

json_scalar() {
  local json="$1" jq_expr="$2" py_expr="$3"
  if [[ "$HAVE_JQ" == "1" ]]; then
    printf '%s' "$json" | jq -r "$jq_expr"
  elif [[ "$HAVE_PY" == "1" ]]; then
    printf '%s' "$json" | python3 -c '
import json, sys
d = json.load(sys.stdin)
v = '"$py_expr"'
if isinstance(v, bool):
    print("true" if v else "false")
elif v is None:
    print("")
else:
    print(v)
'
  else
    echo ""
  fi
}

if [[ "$HAVE_JQ" != "1" && "$HAVE_PY" != "1" ]]; then
  echo "jq or python3 is required for JSON assertions."
  exit 1
fi

echo "== Mode =="
me_json="$(command curl -sS "$BASE/api/auth/me")"
mode="$(json_scalar "$me_json" '.mode // "authenticated"' 'd.get("mode", "authenticated")')"
if [[ "$mode" == "local" ]]; then
  echo "  local single-user mode (no login)"
else
  echo "== Login =="
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login")"
  if [[ "$login_code" != "200" ]]; then
    echo "Login as '$ADMIN_USER' failed with HTTP $login_code: $(cat "$WORK_DIR/login.json" 2>/dev/null)"
    exit 1
  fi
  must_change="$(json_scalar "$(cat "$WORK_DIR/login.json")" '.mustChangePassword // false' 'str(d.get("mustChangePassword", False)).lower()')"
  if [[ "$must_change" == "true" ]]; then
    echo "Account '$ADMIN_USER' must change its password first."
    echo "Use a temporary instance with MOCK_SKIP_PASSWORD_CHANGE=true, or change the password via the UI."
    exit 1
  fi
  echo "  logged in as $ADMIN_USER"
fi

projects="$(curl "$BASE/api/projects")"
project_id="$(json_scalar "$projects" ".[] | select(.code==\"$PROJECT_CODE\") | .id" \
  'next((p["id"] for p in d if p.get("code") == "'"$PROJECT_CODE"'"), "")')"
if [[ -z "$project_id" || "$project_id" == "null" ]]; then
  echo "Project '$PROJECT_CODE' not found."
  exit 1
fi
agent_token="$(json_scalar "$(curl "$BASE/api/projects/$project_id/tokens")" '.agentToken // empty' 'd.get("agentToken") or ""')"
suffix="$RANDOM$RANDOM$RANDOM"
echo "  project $PROJECT_CODE id=$project_id"

echo "== HTTP: hit with headers/body redaction =="
http_path="/obs/http-hit-$suffix"
http_payload="$(printf '{"name":"obs-http-%s","path":"%s","method":"POST","statusCode":200,"contentType":"application/json","responseBody":"{\\"ok\\":true}","delayMs":30,"priority":0,"enabled":true}' "$suffix" "$http_path")"
http_rule="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" \
  -H 'Content-Type: application/json' -d "$http_payload")"
http_rule_id="$(json_scalar "$http_rule" '.id' 'd.get("id")')"
cleanup_urls+=("$BASE/api/http-rules/$http_rule_id")

http_response="$(curl -w $'\n%{http_code}' -X POST \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer topsecret-$suffix" \
  -H 'X-Obs-Test: yes' \
  -d "{\"user\":\"alice\",\"password\":\"supersecret-$suffix\"}" \
  "$BASE/mock/$PROJECT_CODE$http_path")"
check_eq "HTTP hit status" "${http_response##*$'\n'}" "200"

http_logs="$(logs_for HTTP true)"
http_headers="$(log_field "$http_logs" "$http_path" requestHeaders)"
http_body="$(log_field "$http_logs" "$http_path" requestBody)"
check_eq "HTTP hit log matched" "$(log_field "$http_logs" "$http_path" matched)" "true"
check_eq "HTTP hit log ruleId" "$(log_field "$http_logs" "$http_path" ruleId)" "$http_rule_id"
check_eq "HTTP hit log ruleName" "$(log_field "$http_logs" "$http_path" ruleName)" "obs-http-$suffix"
check_min "HTTP hit duration includes 30ms delay" "$(log_field "$http_logs" "$http_path" durationMs)" 30
check_contains_i "HTTP request headers captured" "$http_headers" "x-obs-test: yes"
check_contains_i "Authorization header redacted" "$http_headers" "authorization: ***"
check_not_contains "Authorization secret not logged" "$http_headers" "topsecret-$suffix"
check_contains "password field redacted in body" "$http_body" '"password":"***"'
check_not_contains "password secret not logged" "$http_body" "supersecret-$suffix"

echo "== HTTP: no rule / header mismatch =="
miss_path="/obs/http-miss-$suffix"
miss_response="$(curl -w $'\n%{http_code}' "$BASE/mock/$PROJECT_CODE$miss_path")"
check_eq "HTTP miss status" "${miss_response##*$'\n'}" "404"
http_miss_logs="$(logs_for HTTP false)"
check_eq "HTTP miss log matched" "$(log_field "$http_miss_logs" "$miss_path" matched)" "false"
check_eq "HTTP miss reason" "$(log_field "$http_miss_logs" "$miss_path" missReason)" "NO_RULE"
check_positive "HTTP miss duration" "$(log_field "$http_miss_logs" "$miss_path" durationMs)"

header_path="/obs/http-header-$suffix"
header_payload="$(printf '{"name":"obs-hdr-%s","path":"%s","method":"GET","statusCode":200,"contentType":"application/json","responseBody":"{}","matchHeaders":{"X-Required":"yes"},"delayMs":0,"priority":0,"enabled":true}' "$suffix" "$header_path")"
header_rule="$(curl -X POST "$BASE/api/projects/$project_id/http-rules" \
  -H 'Content-Type: application/json' -d "$header_payload")"
header_rule_id="$(json_scalar "$header_rule" '.id' 'd.get("id")')"
cleanup_urls+=("$BASE/api/http-rules/$header_rule_id")
header_response="$(curl -w $'\n%{http_code}' "$BASE/mock/$PROJECT_CODE$header_path")"
check_eq "HTTP header-mismatch status" "${header_response##*$'\n'}" "404"
check_eq "HTTP header-mismatch reason" "$(log_field "$(logs_for HTTP false)" "$header_path" missReason)" "HEADERS_MISMATCH"

echo "== METHOD: hit / args mismatch / conversion failure =="
if MOCK_SERVER="$BASE" MOCK_PROJECT="$PROJECT_CODE" MOCK_AGENT_TOKEN="$agent_token" \
    "$ROOT/scripts/demo-method.sh" > "$WORK_DIR/demo.log" 2>&1; then
  check_contains "agent demo still passes" "$(cat "$WORK_DIR/demo.log")" "RESULT: PASS"
else
  bad "agent demo failed"
  tail -30 "$WORK_DIR/demo.log"
fi

method_target="com.example.demo.UserService#getUser"
method_hit_logs="$(logs_for METHOD true)"
check_eq "METHOD hit matched" "$(log_field "$method_hit_logs" "$method_target" matched)" "true"
check_id "METHOD hit ruleId" "$(log_field "$method_hit_logs" "$method_target" ruleId)"
check_positive "METHOD hit duration" "$(log_field "$method_hit_logs" "$method_target" durationMs)"
check_contains "METHOD hit ruleName" "$(log_field "$method_hit_logs" "$method_target" ruleName)" "getUser"

method_miss_logs="$(logs_for METHOD false)"
check_contains "METHOD args mismatch reported" "$method_miss_logs" '"missReason":"ARGS_MISMATCH"'

conv_payload='{"className":"com.example.demo.UserService","methodName":"getUser","argMatchType":"EQUALS","argMatchValue":"conversion-probe","returnJson":"\"not-a-user-object\"","priority":100,"enabled":true}'
conv_rule="$(curl -X POST "$BASE/api/projects/$project_id/method-rules" \
  -H 'Content-Type: application/json' -d "$conv_payload")"
conv_rule_id="$(json_scalar "$conv_rule" '.id' 'd.get("id")')"
cleanup_urls+=("$BASE/api/method-rules/$conv_rule_id")

mkdir -p "$WORK_DIR/classes"
cat > "$WORK_DIR/ObsProbe.java" <<'JAVA'
public final class ObsProbe {
    public static void main(String[] args) {
        com.example.demo.UserService service = new com.example.demo.UserService();
        System.out.println("PROBE=" + service.getUser(args[0]).getName());
    }
}
JAVA
if command -v javac >/dev/null 2>&1 && javac -cp "$ROOT/demo-app/target/classes" -d "$WORK_DIR/classes" "$WORK_DIR/ObsProbe.java" 2> "$WORK_DIR/javac.log"; then
  probe_output="$(java -javaagent:"$ROOT/mock-agent/target/mock-agent.jar"=server="$BASE",projectCode="$PROJECT_CODE",token="$agent_token",refreshSeconds=0 \
    -cp "$WORK_DIR/classes:$ROOT/demo-app/target/classes" ObsProbe conversion-probe 2>&1)"
  check_contains "conversion failure falls back to real method" "$probe_output" "PROBE=real-user-conversion-probe"
  conv_logs="$(logs_for METHOD false)"
  check_eq "METHOD conversion log ruleId" "$(log_field "$conv_logs" "$method_target" ruleId)" "$conv_rule_id"
  check_eq "METHOD conversion missReason" "$(log_field "$conv_logs" "$method_target" missReason)" "CONVERSION_FAILED"
  check_positive "METHOD conversion duration" "$(log_field "$conv_logs" "$method_target" durationMs)"
else
  bad "javac unavailable or ObsProbe failed to compile: $(cat "$WORK_DIR/javac.log" 2>/dev/null)"
fi

echo "== MQ: auto reply / no rule match / consume =="
topic_payload="$(printf '{"name":"obs-topic-%s","description":"observability"}' "$suffix")"
topic_json="$(curl -X POST "$BASE/api/projects/$project_id/mq/topics" \
  -H 'Content-Type: application/json' -d "$topic_payload")"
topic_id="$(json_scalar "$topic_json" '.id' 'd.get("id")')"
cleanup_urls+=("$BASE/api/mq/topics/$topic_id")
mq_rule_json="$(curl -X POST "$BASE/api/mq/topics/$topic_id/rules" \
  -H 'Content-Type: application/json' \
  -d '{"name":"obs-reply","matchType":"CONTAINS","matchValue":"ping","replyBody":"{\"pong\":true}","delayMs":0,"enabled":true}')"
mq_rule_id="$(json_scalar "$mq_rule_json" '.id' 'd.get("id")')"

mq_payload="$(printf '{"content":"{\\"password\\":\\"mq-secret-%s\\",\\"msg\\":\\"ping\\"}","headers":{"traceId":"obs-%s"}}' "$suffix" "$suffix")"
publish_result="$(curl -X POST "$BASE/api/mq/topics/$topic_id/publish" \
  -H 'Content-Type: application/json' -d "$mq_payload")"
check_eq "MQ auto reply still works" "$(json_scalar "$publish_result" '.replies[0].content' 'd["replies"][0]["content"]')" '{"pong":true}'

mq_logs_true="$(logs_for MQ true)"
mq_target="publish obs-topic-$suffix"
check_eq "MQ publish matched" "$(log_field "$mq_logs_true" "$mq_target" matched)" "true"
check_eq "MQ publish ruleId" "$(log_field "$mq_logs_true" "$mq_target" ruleId)" "$mq_rule_id"
check_eq "MQ publish ruleName" "$(log_field "$mq_logs_true" "$mq_target" ruleName)" "obs-reply"
check_positive "MQ publish duration" "$(log_field "$mq_logs_true" "$mq_target" durationMs)"
mq_request_body="$(log_field "$mq_logs_true" "$mq_target" requestBody)"
check_contains "MQ content password redacted" "$mq_request_body" '"password":"***"'
check_not_contains "MQ content secret not logged" "$mq_request_body" "mq-secret-$suffix"

curl -X POST "$BASE/api/mq/topics/$topic_id/publish" \
  -H 'Content-Type: application/json' -d '{"content":"other"}' >/dev/null
mq_logs_false="$(logs_for MQ false)"
check_eq "MQ no-rule missReason" "$(log_field "$mq_logs_false" "$mq_target" missReason)" "NO_RULE_MATCH"

curl -X POST "$BASE/api/mq/topics/$topic_id/consume" >/dev/null
consume_target="consume obs-topic-$suffix"
check_eq "MQ consume matched" "$(log_field "$(logs_for MQ true)" "$consume_target" matched)" "true"
check_positive "MQ consume duration" "$(log_field "$(logs_for MQ true)" "$consume_target" durationMs)"

echo "== CACHE: hit / missing / expired =="
cache_key="obs:cache:$suffix"
curl -X PUT "$BASE/api/projects/$project_id/cache" -H 'Content-Type: application/json' \
  -d "{\"key\":\"$cache_key\",\"value\":\"v1\",\"ttlSeconds\":1}" >/dev/null
check_positive "CACHE set duration" "$(log_field "$(logs_for CACHE true)" "set $cache_key" durationMs)"
found_json="$(curl "$BASE/api/projects/$project_id/cache/item?key=$cache_key")"
found="$(json_scalar "$found_json" '.found' 'd.get("found")')"
check_eq "CACHE hit still works" "$found" "true"
check_positive "CACHE get-hit duration" "$(log_field "$(logs_for CACHE true)" "get $cache_key" durationMs)"

missing_key="obs:missing:$suffix"
curl "$BASE/api/projects/$project_id/cache/item?key=$missing_key" >/dev/null
check_eq "CACHE key-not-found reason" "$(log_field "$(logs_for CACHE false)" "get $missing_key" missReason)" "KEY_NOT_FOUND"
check_positive "CACHE key-not-found duration" "$(log_field "$(logs_for CACHE false)" "get $missing_key" durationMs)"

sleep 2
curl "$BASE/api/projects/$project_id/cache/item?key=$cache_key" >/dev/null
check_eq "CACHE expired reason" "$(log_field "$(logs_for CACHE false)" "get $cache_key" missReason)" "EXPIRED"
cleanup_urls+=("$BASE/api/projects/$project_id/cache/item?key=$cache_key")

echo "== Logs API filters =="
filtered="$(curl "$BASE/api/projects/$project_id/logs?type=CACHE&matched=false&size=100")"
check_contains "matched=false filter returns rows" "$filtered" '"matched":false'
check_not_contains "matched=false filter excludes hits" "$filtered" '"matched":true'
check_contains "new fields exposed by API" "$(logs_for HTTP false)" '"missReason"'
check_contains "durationMs exposed by API" "$(logs_for HTTP true)" '"durationMs"'

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
