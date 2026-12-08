#!/usr/bin/env bash
# MQ rule + cache environment isolation verification.
#
# P0-6 follow-up: MQ topics stay project-level containers, but MQ rules and cache keys are
# environment-scoped. Omitting the environment selects the default; an unknown code is a 404.
# Also covers portability (export/import carries the environment code) and the environment
# deletion guard. Works in local no-login and authenticated mode.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BASE="${BASE_URL:-http://127.0.0.1:8085}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
COOKIE_JAR="$(mktemp -t mock-mqenv-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-mqenv.XXXXXX)"
PROJECT_CODE="MQENV$(date +%s)$$"
PROJECT_ID=""
COPY_PROJECT_ID=""
FOREIGN_PROJECT_ID=""
PASS=0
FAIL=0

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

json_field() { # file jq-expression
  jq -r "$2" "$1" 2>/dev/null || true
}

cleanup() {
  [[ -n "$COPY_PROJECT_ID" ]] && api -X DELETE "$BASE/api/projects/$COPY_PROJECT_ID" >/dev/null 2>&1 || true
  [[ -n "$FOREIGN_PROJECT_ID" ]] && api -X DELETE "$BASE/api/projects/$FOREIGN_PROJECT_ID" >/dev/null 2>&1 || true
  [[ -n "$PROJECT_ID" ]] && api -X DELETE "$BASE/api/projects/$PROJECT_ID" >/dev/null 2>&1 || true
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

check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (actual: ${text:0:400})"; fi
}

check_code() {
  local desc="$1" actual="$2"; shift 2
  for expected in "$@"; do
    if [[ "$actual" == "$expected" ]]; then ok "$desc ($actual)"; return; fi
  done
  bad "$desc (got $actual, expected one of: $*)"
}

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for verify-mq-cache-environments.sh" >&2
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
  if [[ "$(json_field "$WORK_DIR/login.json" '.mustChangePassword // false')" == "true" ]]; then
    echo "Account '$ADMIN_USER' must change its password first; use an isolated verification instance." >&2
    exit 1
  fi
  ok "admin login"
fi

echo "== Project and environments =="
create_code="$(api -o "$WORK_DIR/project.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects" -H 'Content-Type: application/json' \
  -d "{\"code\":\"$PROJECT_CODE\",\"name\":\"MQ/cache env $PROJECT_CODE\",\"description\":\"MQ + cache environment verification\"}")"
check_code "create project" "$create_code" 201
PROJECT_ID="$(json_field "$WORK_DIR/project.json" '.id')"
if [[ -z "$PROJECT_ID" || "$PROJECT_ID" == "null" ]]; then
  echo "Unable to create verification project" >&2
  exit 1
fi

api "$BASE/api/projects/$PROJECT_ID/environments" > "$WORK_DIR/envs.json"
DEFAULT_ENV_ID="$(json_field "$WORK_DIR/envs.json" '[.[] | select(.isDefault == true)][0].id')"
check_eq "project starts with one default environment" \
  "$(json_field "$WORK_DIR/envs.json" '[.[] | select(.isDefault == true)] | length')" "1"

create_env() { # code name -> writes env json, echoes status
  local code="$1" name="$2"
  api -o "$WORK_DIR/env-$code.json" -w '%{http_code}' -X POST \
    "$BASE/api/projects/$PROJECT_ID/environments" -H 'Content-Type: application/json' \
    -d "{\"code\":\"$code\",\"name\":\"$name\"}"
}
dev_code="$(create_env dev Dev)"
check_code "create dev environment" "$dev_code" 201
DEV_ENV_ID="$(json_field "$WORK_DIR/env-dev.json" '.id')"
tmp_code="$(create_env tmp Tmp)"
check_code "create tmp environment" "$tmp_code" 201
TMP_ENV_ID="$(json_field "$WORK_DIR/env-tmp.json" '.id')"

echo "== MQ rules default to the project default environment =="
topic_code="$(api -o "$WORK_DIR/topic.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects/$PROJECT_ID/mq/topics" -H 'Content-Type: application/json' \
  -d '{"name":"env-topic","description":"environment scoped rules"}')"
check_code "create MQ topic" "$topic_code" 201
TOPIC_ID="$(json_field "$WORK_DIR/topic.json" '.id')"

post_rule() { # file payload -> status
  api -o "$1" -w '%{http_code}' -X POST \
    "$BASE/api/mq/topics/$TOPIC_ID/rules" -H 'Content-Type: application/json' -d "$2"
}
default_rule_code="$(post_rule "$WORK_DIR/rule-default.json" \
  '{"name":"default-reply","matchType":"CONTAINS","matchValue":"defping","replyBody":"def-pong","delayMs":0,"enabled":true}')"
check_code "create MQ rule without environmentId" "$default_rule_code" 201
check_eq "rule without environmentId lands on default" \
  "$(json_field "$WORK_DIR/rule-default.json" '.environmentId')" "$DEFAULT_ENV_ID"

dev_rule_code="$(post_rule "$WORK_DIR/rule-dev.json" \
  "{\"name\":\"dev-reply\",\"matchType\":\"CONTAINS\",\"matchValue\":\"devping\",\"replyBody\":\"dev-pong\",\"delayMs\":0,\"enabled\":true,\"environmentId\":$DEV_ENV_ID}")"
check_code "create MQ rule on dev" "$dev_rule_code" 201
check_eq "dev rule keeps dev environmentId" \
  "$(json_field "$WORK_DIR/rule-dev.json" '.environmentId')" "$DEV_ENV_ID"

shared_default_code="$(post_rule "$WORK_DIR/rule-shared-default.json" \
  '{"name":"shared","matchType":"CONTAINS","matchValue":"sharedping","replyBody":"shared-default","delayMs":0,"enabled":true}')"
check_code "create shared-name rule on default" "$shared_default_code" 201
shared_dev_code="$(post_rule "$WORK_DIR/rule-shared-dev.json" \
  "{\"name\":\"shared\",\"matchType\":\"CONTAINS\",\"matchValue\":\"sharedping\",\"replyBody\":\"shared-dev\",\"delayMs\":0,\"enabled\":true,\"environmentId\":$DEV_ENV_ID}")"
check_code "same rule name is allowed on another environment" "$shared_dev_code" 201

unknown_env_code="$(post_rule "$WORK_DIR/rule-unknown.json" \
  '{"name":"ghost-env","matchType":"ANY","replyBody":"x","delayMs":0,"enabled":true,"environmentId":999999999}')"
check_code "nonexistent environmentId is rejected with a strict 404" "$unknown_env_code" 404

foreign_project_code="$(api -o "$WORK_DIR/foreign.json" -w '%{http_code}' -X POST \
  "$BASE/api/projects" -H 'Content-Type: application/json' \
  -d "{\"code\":\"${PROJECT_CODE}F\",\"name\":\"Foreign env project\"}")"
check_code "create foreign project" "$foreign_project_code" 201
FOREIGN_PROJECT_ID="$(json_field "$WORK_DIR/foreign.json" '.id')"
api "$BASE/api/projects/$FOREIGN_PROJECT_ID/environments" > "$WORK_DIR/foreign-envs.json"
FOREIGN_ENV_ID="$(json_field "$WORK_DIR/foreign-envs.json" '.[0].id')"
foreign_rule_code="$(post_rule "$WORK_DIR/rule-foreign.json" \
  "{\"name\":\"foreign-env\",\"matchType\":\"ANY\",\"replyBody\":\"x\",\"delayMs\":0,\"enabled\":true,\"environmentId\":$FOREIGN_ENV_ID}")"
check_code "environment from another project is rejected" "$foreign_rule_code" 400

echo "== MQ rule listing is environment-scoped =="
list_rules() { # file query-suffix -> status
  api -o "$1" -w '%{http_code}' "$BASE/api/mq/topics/$TOPIC_ID/rules$2"
}
code="$(list_rules "$WORK_DIR/rules-all.json" '')"
check_code "list rules without environment" "$code" 200
check_eq "listing without environment returns every environment" \
  "$(json_field "$WORK_DIR/rules-all.json" 'length')" "4"
code="$(list_rules "$WORK_DIR/rules-default.json" '?environment=default')"
check_eq "default listing excludes dev rules" \
  "$(json_field "$WORK_DIR/rules-default.json" 'length')" "2"
check_eq "default listing only contains default rules" \
  "$(json_field "$WORK_DIR/rules-default.json" '[.[] | select(.environmentId != '"$DEFAULT_ENV_ID"')] | length')" "0"
code="$(list_rules "$WORK_DIR/rules-dev.json" '?environment=dev')"
check_eq "dev listing excludes default rules" \
  "$(json_field "$WORK_DIR/rules-dev.json" 'length')" "2"
check_eq "dev listing only contains dev rules" \
  "$(json_field "$WORK_DIR/rules-dev.json" '[.[] | select(.environmentId != '"$DEV_ENV_ID"')] | length')" "0"
code="$(list_rules "$WORK_DIR/rules-ghost.json" '?environment=ghost')"
check_code "unknown environment listing is a strict 404" "$code" 404
check_contains "unknown environment error is explicit" "$(cat "$WORK_DIR/rules-ghost.json")" "Environment code 'ghost' not found"

echo "== Publishing only matches the requested environment =="
publish() { # file content env-suffix -> status
  api -o "$1" -w '%{http_code}' -X POST "$BASE/api/mq/topics/$TOPIC_ID/publish$3" \
    -H 'Content-Type: application/json' -d "{\"content\":\"$2\"}"
}
code="$(publish "$WORK_DIR/pub-default-shared.json" sharedping '')"
check_code "publish without environment" "$code" 200
check_eq "default publish uses the default shared rule" \
  "$(json_field "$WORK_DIR/pub-default-shared.json" '.replies[0].content')" "shared-default"
code="$(publish "$WORK_DIR/pub-dev-shared.json" sharedping '?environment=dev')"
check_eq "dev publish uses the dev shared rule with the same name" \
  "$(json_field "$WORK_DIR/pub-dev-shared.json" '.replies[0].content')" "shared-dev"
code="$(publish "$WORK_DIR/pub-dev-defaultonly.json" defping '?environment=dev')"
check_code "dev publish with a default-only match" "$code" 200
check_eq "dev publish does not fall back to default rules" \
  "$(json_field "$WORK_DIR/pub-dev-defaultonly.json" '.replies | length')" "0"
code="$(publish "$WORK_DIR/pub-default-devonly.json" devping '')"
check_eq "default publish does not hit dev rules" \
  "$(json_field "$WORK_DIR/pub-default-devonly.json" '.replies | length')" "0"
code="$(publish "$WORK_DIR/pub-ghost.json" defping '?environment=ghost')"
check_code "publish to an unknown environment is rejected" "$code" 404

echo "== Cache keys are environment-scoped =="
cache_set() { # file key value env-suffix -> status
  api -o "$1" -w '%{http_code}' -X PUT "$BASE/api/projects/$PROJECT_ID/cache$4" \
    -H 'Content-Type: application/json' \
    -d "{\"key\":\"$2\",\"value\":\"$3\",\"ttlSeconds\":0}"
}
code="$(cache_set "$WORK_DIR/cache-default.json" env:shared cache-default '')"
check_code "set cache key on default" "$code" 200
code="$(cache_set "$WORK_DIR/cache-dev.json" env:shared cache-dev '?environment=dev')"
check_code "set same cache key on dev" "$code" 200
code="$(cache_set "$WORK_DIR/cache-ghost.json" env:shared value '?environment=ghost')"
check_code "cache set with unknown environment is a 404" "$code" 404

get_cache() { # file env-suffix -> status
  api -o "$1" -w '%{http_code}' "$BASE/api/projects/$PROJECT_ID/cache/item?key=env:shared$2"
}
code="$(get_cache "$WORK_DIR/get-default.json" '')"
check_eq "default cache read returns the default value" \
  "$(json_field "$WORK_DIR/get-default.json" '.value')" "cache-default"
code="$(get_cache "$WORK_DIR/get-dev.json" '&environment=dev')"
check_eq "dev cache read returns the dev value" \
  "$(json_field "$WORK_DIR/get-dev.json" '.value')" "cache-dev"
code="$(get_cache "$WORK_DIR/get-ghost.json" '&environment=ghost')"
check_code "cache read with unknown environment is a 404" "$code" 404

list_cache() { # file env-suffix -> status
  api -o "$1" -w '%{http_code}' "$BASE/api/projects/$PROJECT_ID/cache$2"
}
code="$(list_cache "$WORK_DIR/cache-list-all.json" '')"
check_eq "cache listing without environment shows every environment" \
  "$(json_field "$WORK_DIR/cache-list-all.json" 'length')" "2"
code="$(list_cache "$WORK_DIR/cache-list-default.json" '?environment=default')"
check_eq "default cache listing has one key" \
  "$(json_field "$WORK_DIR/cache-list-default.json" 'length')" "1"
check_eq "default cache listing value" \
  "$(json_field "$WORK_DIR/cache-list-default.json" '.[0].value')" "cache-default"
code="$(list_cache "$WORK_DIR/cache-list-dev.json" '?environment=dev')"
check_eq "dev cache listing has one key" \
  "$(json_field "$WORK_DIR/cache-list-dev.json" 'length')" "1"
check_eq "dev cache listing value" \
  "$(json_field "$WORK_DIR/cache-list-dev.json" '.[0].value')" "cache-dev"

code="$(api -o "$WORK_DIR/flush-dev.json" -w '%{http_code}' -X DELETE \
  "$BASE/api/projects/$PROJECT_ID/cache?environment=dev")"
check_code "flush dev cache" "$code" 200
check_eq "flush dev removed exactly one key" "$(json_field "$WORK_DIR/flush-dev.json" '.deleted')" "1"
code="$(get_cache "$WORK_DIR/get-dev-after.json" '&environment=dev')"
check_eq "dev key is gone after flush" "$(json_field "$WORK_DIR/get-dev-after.json" '.found')" "false"
code="$(get_cache "$WORK_DIR/get-default-after.json" '')"
check_eq "default key survives the dev flush" \
  "$(json_field "$WORK_DIR/get-default-after.json" '.value')" "cache-default"
code="$(api -o "$WORK_DIR/flush-ghost.json" -w '%{http_code}' -X DELETE \
  "$BASE/api/projects/$PROJECT_ID/cache?environment=ghost")"
check_code "flush with unknown environment is a 404" "$code" 404

echo "== Stats and deletion guard are environment aware =="
code="$(api -o "$WORK_DIR/stats-dev.json" -w '%{http_code}' "$BASE/api/projects/$PROJECT_ID/stats?environment=dev")"
check_code "stats for dev" "$code" 200
api "$BASE/api/projects/$PROJECT_ID/stats" > "$WORK_DIR/stats-all.json"
check_eq "stats cacheEntries without environment counts the whole project" \
  "$(json_field "$WORK_DIR/stats-all.json" '.cacheEntries')" "1"
check_eq "stats cacheEntries filters by environment" \
  "$(json_field "$WORK_DIR/stats-dev.json" '.cacheEntries')" "0"
check_eq "stats mqTopics remains project-level" \
  "$(json_field "$WORK_DIR/stats-dev.json" '.mqTopics')" "1"

guard_rule_code="$(post_rule "$WORK_DIR/rule-tmp.json" \
  "{\"name\":\"tmp-guard\",\"matchType\":\"ANY\",\"replyBody\":\"x\",\"delayMs\":0,\"enabled\":true,\"environmentId\":$TMP_ENV_ID}")"
check_code "create rule on tmp environment" "$guard_rule_code" 201
code="$(cache_set "$WORK_DIR/cache-tmp.json" env:tmp guard-value '?environment=tmp')"
check_code "set cache key on tmp environment" "$code" 200
code="$(api -o "$WORK_DIR/del-tmp.json" -w '%{http_code}' -X DELETE "$BASE/api/environments/$TMP_ENV_ID")"
check_code "environment referenced by MQ/cache is protected" "$code" 409
body="$(cat "$WORK_DIR/del-tmp.json")"
check_contains "guard reports MQ rule reference" "$body" "1 MQ rule(s)"
check_contains "guard reports cache key reference" "$body" "1 cache key(s)"

echo "== Portability carries the environment code =="
code="$(api -o "$WORK_DIR/bundle.json" -w '%{http_code}' "$BASE/api/projects/$PROJECT_ID/export")"
check_code "export project" "$code" 200
check_eq "exported dev MQ rule carries its environment code" \
  "$(json_field "$WORK_DIR/bundle.json" '[.project.mqTopics[].rules[] | select(.name == "dev-reply")][0].environment')" "dev"
check_eq "exported default MQ rule carries the default code" \
  "$(json_field "$WORK_DIR/bundle.json" '[.project.mqTopics[].rules[] | select(.name == "default-reply")][0].environment')" "default"

dry_run() { # file -> status
  api -o "$WORK_DIR/dry.json" -w '%{http_code}' -F "file=@$1;type=application/json" \
    "$BASE/api/import/dry-run"
}
code="$(dry_run "$WORK_DIR/bundle.json")"
check_code "dry-run exported bundle" "$code" 200
check_eq "dry-run sees the MQ rules" "$(json_field "$WORK_DIR/dry.json" '.canImport')" "true"

jq '.project.mqTopics[].rules[] |= del(.environment)' "$WORK_DIR/bundle.json" > "$WORK_DIR/legacy.json"
code="$(dry_run "$WORK_DIR/legacy.json")"
check_code "dry-run legacy pack without MQ environment" "$code" 200
check_eq "legacy pack is still importable" "$(json_field "$WORK_DIR/dry.json" '.canImport')" "true"
execute_code="$(api -o "$WORK_DIR/exec.json" -w '%{http_code}' -F "file=@$WORK_DIR/legacy.json;type=application/json" \
  -F 'mode=copy' "$BASE/api/import/execute")"
check_code "legacy pack imports as a copy" "$execute_code" 200
COPY_PROJECT_ID="$(json_field "$WORK_DIR/exec.json" '.projectId')"
if [[ -n "$COPY_PROJECT_ID" && "$COPY_PROJECT_ID" != "null" ]]; then
  ok "legacy import created a copy project"
else
  bad "legacy import did not return a project id"
fi
api "$BASE/api/projects/$COPY_PROJECT_ID/environments" > "$WORK_DIR/copy-envs.json"
COPY_DEFAULT_ENV_ID="$(json_field "$WORK_DIR/copy-envs.json" '[.[] | select(.isDefault == true)][0].id')"
api "$BASE/api/projects/$COPY_PROJECT_ID/mq/topics" > "$WORK_DIR/copy-topics.json"
COPY_TOPIC_ID="$(json_field "$WORK_DIR/copy-topics.json" '.[0].id')"
api "$BASE/api/mq/topics/$COPY_TOPIC_ID/rules" > "$WORK_DIR/copy-rules.json"
check_eq "legacy MQ rules imported into the default environment" \
  "$(json_field "$WORK_DIR/copy-rules.json" "[.[] | select(.name == \"dev-reply\")][0].environmentId")" "$COPY_DEFAULT_ENV_ID"

jq '.project.mqTopics[0].rules[0].environment = "ghost"' "$WORK_DIR/bundle.json" > "$WORK_DIR/bad-env.json"
code="$(dry_run "$WORK_DIR/bad-env.json")"
check_code "unknown environment in an MQ rule is rejected" "$code" 400
check_contains "unknown environment import error names the field" "$(cat "$WORK_DIR/dry.json")" '"field":"environment"'

echo
echo "PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -gt 0 ]]; then
  exit 1
fi
