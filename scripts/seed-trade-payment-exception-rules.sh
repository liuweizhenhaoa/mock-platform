#!/usr/bin/env bash
# Replays the TradeAgent payment exception scenarios (pay-timeout / 5xx / duplicate-pay /
# balance-insufficient).
#
# Behaviour:
#   - Resolves the project and environment by code through the existing REST API.
#   - Creates only missing rules; method + path + matchHeaders must all differ, so the four
#     scenario rules can coexist on /pay. Existing runtime rules are never modified.
#   - Created rules are enabled and permanent. They live on the real /pay path and are selected
#     only by X-Mock-Scenario; without that header the base /pay rule answers.
#   - Safe to re-run: the second run reports "skipped" for every rule.
#
# Usage:
#   scripts/seed-trade-payment-exception-rules.sh
#   BASE_URL=http://127.0.0.1:8081 PROJECT_CODE=trade ENVIRONMENT_CODE=dev \
#     scripts/seed-trade-payment-exception-rules.sh
#   DRY_RUN=1 ...   # resolve scope and print actions without writing
#
# Authenticated instances: set MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD (defaults admin/admin123).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SEED_FILE="${SEED_FILE:-$ROOT/scripts/seeds/trade-payment-exception-rules.json}"
BASE="${BASE_URL:-http://127.0.0.1:8081}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
DRY_RUN="${DRY_RUN:-0}"
COOKIE_JAR="$(mktemp -t mock-seed-cookie.XXXXXX)"
WORK_DIR="$(mktemp -d -t mock-seed.XXXXXX)"

cleanup() {
  rm -f "$COOKIE_JAR"
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

if ! command -v jq >/dev/null 2>&1; then
  echo "jq is required for seed-trade-payment-exception-rules.sh" >&2
  exit 1
fi
if [[ ! -f "$SEED_FILE" ]]; then
  echo "Seed file not found: $SEED_FILE" >&2
  exit 1
fi

PROJECT_CODE="${PROJECT_CODE:-$(jq -r '.projectCode' "$SEED_FILE")}"
ENVIRONMENT_CODE="${ENVIRONMENT_CODE:-$(jq -r '.environmentCode' "$SEED_FILE")}"

api() {
  command curl -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "$@"
}

echo "== Seed: $SEED_FILE"
echo "   base=$BASE project=$PROJECT_CODE environment=$ENVIRONMENT_CODE dryRun=$DRY_RUN"

me_json="$(command curl -sS "$BASE/api/auth/me" 2>/dev/null || true)"
mode="$(printf '%s' "$me_json" | jq -r '.mode // "authenticated"' 2>/dev/null || echo authenticated)"
if [[ "$mode" != "local" ]]; then
  login_code="$(command curl -sS -o "$WORK_DIR/login.json" -w '%{http_code}' -c "$COOKIE_JAR" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" \
    "$BASE/api/auth/login" 2>/dev/null || echo 000)"
  if [[ "$login_code" != "200" ]]; then
    echo "Login failed with HTTP $login_code; set MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD" >&2
    exit 1
  fi
  echo "   authenticated as $ADMIN_USER"
else
  echo "   local single-user mode"
fi

projects_json="$(api "$BASE/api/projects")"
project_id="$(printf '%s' "$projects_json" \
  | jq -r --arg code "$PROJECT_CODE" '.[] | select(.code == $code) | .id' | head -n 1)"
if [[ -z "$project_id" ]]; then
  echo "Project '$PROJECT_CODE' not found. Available codes:" >&2
  printf '%s' "$projects_json" | jq -r '.[].code' >&2
  exit 1
fi

environments_json="$(api "$BASE/api/projects/$project_id/environments")"
environment_id="$(printf '%s' "$environments_json" \
  | jq -r --arg code "$ENVIRONMENT_CODE" '.[] | select(.code == $code) | .id' | head -n 1)"
if [[ -z "$environment_id" ]]; then
  echo "Environment '$ENVIRONMENT_CODE' not found in project '$PROJECT_CODE'. Available codes:" >&2
  printf '%s' "$environments_json" | jq -r '.[].code' >&2
  exit 1
fi

echo "   projectId=$project_id environmentId=$environment_id"
rules_json="$(api "$BASE/api/projects/$project_id/http-rules")"
rule_count="$(jq '.rules | length' "$SEED_FILE")"
created=0
skipped=0
failed=0

for ((i = 0; i < rule_count; i++)); do
  rule_json="$(jq -c --argjson i "$i" '.rules[$i]' "$SEED_FILE")"
  name="$(printf '%s' "$rule_json" | jq -r '.name')"
  method="$(printf '%s' "$rule_json" | jq -r '.method')"
  path="$(printf '%s' "$rule_json" | jq -r '.path')"
  headers="$(printf '%s' "$rule_json" | jq -c '.matchHeaders // {}')"

  # The rules API serializes matchHeaders as a JSON string while the seed keeps it as an
  # object, so decode the stored value before comparing; otherwise existing rules are never
  # recognized and a re-run would create duplicates.
  existing="$(printf '%s' "$rules_json" | jq -r \
    --arg method "$method" --arg path "$path" --argjson envId "$environment_id" \
    --argjson headers "$headers" \
    '[.[] | select(.environmentId == $envId and .method == $method and .path == $path
                   and ((.matchHeaders // {}) |
                        if type == "string" then (try fromjson catch {}) else . end
                       ) == $headers)] | length')"
  if [[ "$existing" != "0" ]]; then
    echo "  [skip]  $method $path $headers already exists (id kept untouched): $name"
    skipped=$((skipped + 1))
    continue
  fi

  if [[ "$DRY_RUN" == "1" || "$DRY_RUN" == "true" ]]; then
    echo "  [plan]  $method $path $headers -> enabled/permanent: $name"
    created=$((created + 1))
    continue
  fi

  payload="$(printf '%s' "$rule_json" | jq -c --argjson envId "$environment_id" '. + {environmentId: $envId}')"
  http_code="$(api -o "$WORK_DIR/create-$i.json" -w '%{http_code}' -X POST \
    -H 'Content-Type: application/json' -d "$payload" \
    "$BASE/api/projects/$project_id/http-rules")"
  if [[ "$http_code" == "201" || "$http_code" == "200" ]]; then
    created_id="$(jq -r '.id' "$WORK_DIR/create-$i.json")"
    echo "  [create] $method $path $headers -> id=$created_id enabled/permanent: $name"
    created=$((created + 1))
  else
    echo "  [fail]  $method $path -> HTTP $http_code: $(cat "$WORK_DIR/create-$i.json")" >&2
    failed=$((failed + 1))
  fi
done

echo "== Done: created=$created skipped=$skipped failed=$failed"
[[ "$failed" -eq 0 ]]
