#!/usr/bin/env bash
# Legacy database upgrade verification.
#
# A populated legacy database cannot gain a NOT NULL environment_id column through
# ddl-auto=update. This script boots a disposable instance (default port 18086, temp H2),
# strips the four environment_id columns to mimic such a database, then restarts and checks
# that SchemaMigrations re-adds them, backfills the default environment, preserves every row,
# and tightens the columns to NOT NULL. The resident 8081/5173 instances are never touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PORT="${LEGACY_UPGRADE_PORT:-18086}"
BASE="http://127.0.0.1:$PORT"
WORK="$(mktemp -d -t mock-legacy-upgrade.XXXXXX)"
DB="$WORK/db"
LOG1="$WORK/first.log"
LOG2="$WORK/second.log"
H2_JAR="$WORK/h2.jar"
PASS=0
FAIL=0
PID=""

ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle')"; fi
}

stop_instance() {
  if [[ -n "${PID:-}" ]]; then
    kill "$PID" 2>/dev/null || true
    wait "$PID" 2>/dev/null || true
    PID=""
  fi
  for _ in $(seq 1 20); do
    lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1 || return 0
    sleep 1
  done
}

cleanup() {
  stop_instance
  rm -rf "$WORK"
}
trap cleanup EXIT

JAR="$ROOT/backend/target/mock-platform-backend.jar"
if [[ ! -f "$JAR" ]]; then
  echo "backend jar missing: $JAR (run ./start.sh or mvn package first)" >&2
  exit 1
fi
if lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "port $PORT is already in use; set LEGACY_UPGRADE_PORT" >&2
  exit 1
fi
unzip -p "$JAR" 'BOOT-INF/lib/h2-*.jar' > "$H2_JAR"
if [[ ! -s "$H2_JAR" ]]; then
  echo "could not extract the H2 shell from $JAR" >&2
  exit 1
fi

start_instance() { # start_instance <log>
  local log="$1"
  stop_instance
  (
    unset MOCK_ADMIN_USER MOCK_ADMIN_PASSWORD MOCK_USER_USER MOCK_USER_PASSWORD \
      MOCK_AUTH_ENABLED MOCK_SKIP_PASSWORD_CHANGE
    exec java -jar "$JAR" --server.port="$PORT" --server.address=127.0.0.1 \
      --spring.datasource.url="jdbc:h2:file:$DB"
  ) >"$log" 2>&1 &
  PID=$!
  for _ in $(seq 1 60); do
    if ! kill -0 "$PID" 2>/dev/null; then
      echo "instance exited before becoming ready"; tail -30 "$log" | sed 's/^/    /'; return 1
    fi
    if command curl -sf "$BASE/api/health" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "instance did not become ready"; tail -30 "$log" | sed 's/^/    /'; return 1
}

h2_sql() {
  java -cp "$H2_JAR" org.h2.tools.Shell -url "jdbc:h2:file:$DB" -user SA -password '' -sql "$1"
}

row_counts() {
  h2_sql "select (select count(*) from mock_http_rules) http, (select count(*) from mock_method_rules) method, (select count(*) from mq_rules) mq, (select count(*) from cache_entries) cache" \
    | awk -F'|' 'NR==2 {gsub(/ /, "", $1); gsub(/ /, "", $2); gsub(/ /, "", $3); gsub(/ /, "", $4); print $1","$2","$3","$4}'
}

env_column_count() {
  h2_sql "select count(*) c from information_schema.columns where column_name='ENVIRONMENT_ID' and table_name in ('MQ_RULES','CACHE_ENTRIES','MOCK_HTTP_RULES','MOCK_METHOD_RULES')" \
    | awk 'NR==2 {gsub(/ /, "", $1); print $1}'
}

echo "== Initialize a disposable database (port $PORT) =="
if ! start_instance "$LOG1"; then
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "fresh database boots and seeds data"
stop_instance
BEFORE_COUNTS="$(row_counts)"
check_eq "seed data contains all four rule tables" "$(echo "$BEFORE_COUNTS" | awk -F, '{print ($1>0 && $2>0 && $3>0 && $4>0) ? "yes" : "no"}')" "yes"

echo "== Strip environment_id to mimic a populated legacy database =="
h2_sql "DROP INDEX IF EXISTS idx_cache_environment; DROP INDEX IF EXISTS idx_mq_rule_environment; \
  ALTER TABLE cache_entries DROP CONSTRAINT IF EXISTS uk_cache_project_env_key; \
  ALTER TABLE mock_http_rules DROP COLUMN environment_id; \
  ALTER TABLE mock_method_rules DROP COLUMN environment_id; \
  ALTER TABLE mq_rules DROP COLUMN environment_id; \
  ALTER TABLE cache_entries DROP COLUMN environment_id;" >/dev/null
check_eq "legacy shape has no environment_id columns" "$(env_column_count)" "0"
check_eq "legacy conversion preserves every row" "$(row_counts)" "$BEFORE_COUNTS"

echo "== Restart the legacy database =="
if ! start_instance "$LOG2"; then
  echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "legacy database starts without aborting"
MIGRATION_LOG="$(cat "$LOG2")"
check_contains "MQ/cache rows are backfilled" "$MIGRATION_LOG" \
  "Migrated 1 MQ rules and 1 cache entries to their default environment"
check_contains "HTTP/method rows are backfilled" "$MIGRATION_LOG" \
  "Migrated 2 HTTP and 2 method rules to their default environment"
stop_instance
check_eq "all four environment_id columns are re-added" "$(env_column_count)" "4"

echo "== Post-upgrade schema and data checks =="
check_eq "row counts are unchanged" "$(row_counts)" "$BEFORE_COUNTS"
check_eq "every environment_id is filled" "$(h2_sql "select (select count(*) from mock_http_rules where environment_id is null) http_null, (select count(*) from mock_method_rules where environment_id is null) method_null, (select count(*) from mq_rules where environment_id is null) mq_null, (select count(*) from cache_entries where environment_id is null) cache_null" \
    | awk -F'|' 'NR==2 {gsub(/ /, "", $1); gsub(/ /, "", $2); gsub(/ /, "", $3); gsub(/ /, "", $4); print $1","$2","$3","$4}')" "0,0,0,0"
check_eq "environment_id columns are NOT NULL" "$(h2_sql "select count(*) c from information_schema.columns where column_name='ENVIRONMENT_ID' and table_name in ('MQ_RULES','CACHE_ENTRIES','MOCK_HTTP_RULES','MOCK_METHOD_RULES') and is_nullable='YES'" \
  | awk 'NR==2 {gsub(/ /, "", $1); print $1}')" "0"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
