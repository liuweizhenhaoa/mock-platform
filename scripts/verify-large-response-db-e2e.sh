#!/usr/bin/env bash
# Real PostgreSQL / MySQL end-to-end verification for >4 MB rule responses.
#
# For each requested engine this script:
#   * starts an isolated database container on a random loopback port and a tmpfs data dir;
#   * boots the backend once to create the fresh schema, then records the response_body type;
#   * rewrites response_body to the legacy width (PostgreSQL varchar(32600), MySQL text),
#     restarts with ddl-auto=none and asserts SchemaMigrations widens it again;
#   * saves a 4,456,462-byte rule through the API, checks the stored length, serves /mock
#     byte-for-byte with a full Content-Length, and makes a real -javaagent JVM reject the
#     declared length before reading and fall back to a real downstream;
#   * inserts 1,000 small rules in a separate environment and captures the database query plan
#     and execution time for the production rule lookup.
#
# Usage:
#   scripts/verify-large-response-db-e2e.sh              # PostgreSQL then MySQL
#   scripts/verify-large-response-db-e2e.sh postgres
#   scripts/verify-large-response-db-e2e.sh mysql
#
# Docker images can be overridden with PG_IMAGE / MYSQL_IMAGE. The resident 8081/5173
# processes are never touched: every port is ephemeral and loopback-only.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

BACKEND_JAR="$ROOT/backend/target/mock-platform-backend.jar"
AGENT_JAR="$ROOT/mock-agent/target/mock-agent.jar"
CP_FILE="$ROOT/mock-agent/target/e2e-cp.txt"
HARNESS="$ROOT/scripts/e2e/HttpAgentE2e.java"
DOWNSTREAM="$ROOT/scripts/e2e/downstream.py"

PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"
MYSQL_IMAGE="${MYSQL_IMAGE:-mysql:8.0}"

PASS=0
FAIL=0
WORK_DIR="$(mktemp -d -t mock-large-db-e2e.XXXXXX)"
BACKEND_PID=""
DOWN_PID=""
CONTAINER=""
CURRENT_ENGINE=""
DB_PORT=""
DB_PASS="mock-e2e-pass"
LARGE_SIZE=$((4 * 1024 * 1024 + 262144))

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

free_port() {
  python3 - <<'PY'
import socket
sock = socket.socket()
sock.bind(("127.0.0.1", 0))
print(sock.getsockname()[1])
sock.close()
PY
}

stop_backend() {
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" 2>/dev/null || true
    wait "$BACKEND_PID" 2>/dev/null || true
    BACKEND_PID=""
  fi
}

stop_downstream() {
  if [[ -n "$DOWN_PID" ]]; then
    kill "$DOWN_PID" 2>/dev/null || true
    wait "$DOWN_PID" 2>/dev/null || true
    DOWN_PID=""
  fi
}

stop_container() {
  if [[ -n "$CONTAINER" ]]; then
    docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
    CONTAINER=""
  fi
}

cleanup() {
  stop_backend
  stop_downstream
  stop_container
  if [[ "$FAIL" -ne 0 ]]; then
    echo "  work dir kept for diagnostics: $WORK_DIR"
    return
  fi
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

for tool in docker java javac python3 curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "$tool is required for verify-large-response-db-e2e.sh" >&2
    exit 1
  fi
done
if ! docker info >/dev/null 2>&1; then
  echo "docker daemon is not available; cannot start isolated PostgreSQL/MySQL" >&2
  exit 1
fi
for file in "$BACKEND_JAR" "$AGENT_JAR" "$CP_FILE" "$HARNESS" "$DOWNSTREAM"; do
  if [[ ! -f "$file" ]]; then
    echo "missing $file; run 'mvn -DskipTests package' first" >&2
    exit 1
  fi
done

if [[ "$#" -eq 0 || "$1" == "all" ]]; then
  ENGINES=(postgres mysql)
else
  ENGINES=("$@")
fi
for engine in "${ENGINES[@]}"; do
  if [[ "$engine" != "postgres" && "$engine" != "mysql" ]]; then
    echo "unknown engine '$engine' (expected postgres, mysql or all)" >&2
    exit 1
  fi
done

db_sql() { # db_sql <sql>
  if [[ "$CURRENT_ENGINE" == "postgres" ]]; then
    docker exec "$CONTAINER" psql -U postgres -d mock_platform -Atc "$1"
  else
    docker exec "$CONTAINER" mysql -h127.0.0.1 -uroot -p"$DB_PASS" -Nse "$1" mock_platform 2>/dev/null
  fi
}

db_version() {
  if [[ "$CURRENT_ENGINE" == "postgres" ]]; then
    db_sql "SHOW server_version"
  else
    db_sql "SELECT VERSION()"
  fi
}

column_type() {
  if [[ "$CURRENT_ENGINE" == "postgres" ]]; then
    db_sql "SELECT data_type || '|' || COALESCE(character_maximum_length::text, 'unbounded') FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'mock_http_rules' AND column_name = 'response_body'"
  else
    db_sql "SELECT CONCAT(DATA_TYPE, '|', IFNULL(CHARACTER_MAXIMUM_LENGTH, 'unbounded')) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = 'mock_platform' AND TABLE_NAME = 'mock_http_rules' AND COLUMN_NAME = 'response_body'"
  fi
}

start_container() {
  local engine="$1" name log
  name="mock-large-${engine}-$$"
  DB_PORT="$(free_port)"
  local image="$PG_IMAGE"
  local port_spec="127.0.0.1:$DB_PORT:5432"
  if [[ "$engine" == "mysql" ]]; then
    image="$MYSQL_IMAGE"
    port_spec="127.0.0.1:$DB_PORT:3306"
  fi
  log="$WORK_DIR/${engine}-container.log"
  if [[ "$engine" == "postgres" ]]; then
    docker run --rm -d --name "$name" -p "$port_spec" \
      -e POSTGRES_PASSWORD="$DB_PASS" -e POSTGRES_DB=mock_platform \
      --tmpfs /var/lib/postgresql/data "$image" >/dev/null
  else
    docker run --rm -d --name "$name" -p "$port_spec" \
      -e MYSQL_ROOT_PASSWORD="$DB_PASS" -e MYSQL_DATABASE=mock_platform \
      --tmpfs /var/lib/mysql "$image" >/dev/null
  fi
  CONTAINER="$name"
  local ready=0
  for _ in $(seq 1 180); do
    if [[ "$engine" == "postgres" ]]; then
      if docker exec "$name" psql -U postgres -d mock_platform -Atc "SELECT 1" >/dev/null 2>&1; then
        ready=1
        break
      fi
    else
      if docker exec "$name" mysql -h127.0.0.1 -uroot -p"$DB_PASS" -Nse "SELECT 1" mock_platform >/dev/null 2>&1; then
        ready=1
        break
      fi
    fi
    if ! docker ps --format '{{.Names}}' | grep -qx "$name"; then
      break
    fi
    sleep 1
  done
  if [[ "$ready" != "1" ]]; then
    echo "  container $name did not become ready" >&2
    docker logs "$name" >"$log" 2>&1 || true
    tail -40 "$log" 2>/dev/null | sed 's/^/    /' >&2 || true
    return 1
  fi
  docker logs "$name" >"$log" 2>&1 || true
  return 0
}

start_backend() { # start_backend <log> [ddl-auto]
  local log="$1" ddl="${2:-update}"
  stop_backend
  (
    if [[ "$CURRENT_ENGINE" == "postgres" ]]; then
      export SPRING_PROFILES_ACTIVE=postgres
      export POSTGRES_HOST=127.0.0.1 POSTGRES_PORT="$DB_PORT" POSTGRES_DB=mock_platform
      export POSTGRES_USER=postgres POSTGRES_PASSWORD="$DB_PASS"
    else
      export SPRING_PROFILES_ACTIVE=mysql
      export MYSQL_HOST=127.0.0.1 MYSQL_PORT="$DB_PORT" MYSQL_DB=mock_platform
      export MYSQL_USER=root MYSQL_PASSWORD="$DB_PASS"
    fi
    export BACKEND_PORT="$APP_PORT" MOCK_AUTH_ENABLED=false
    export MOCK_AGENT_CLEANUP_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false
    if [[ "$ddl" == "none" ]]; then
      export SPRING_JPA_HIBERNATE_DDL_AUTO=none
    else
      unset SPRING_JPA_HIBERNATE_DDL_AUTO
    fi
    exec java -jar "$BACKEND_JAR" --server.address=127.0.0.1
  ) >"$log" 2>&1 &
  BACKEND_PID=$!
  local projects=""
  for _ in $(seq 1 180); do
    projects="$(curl -fsS "$BASE/api/projects" 2>/dev/null || true)"
    if [[ -n "$projects" ]] && jq -e '.[] | select(.code == "DEMO")' >/dev/null 2>&1 <<<"$projects"; then
      return 0
    fi
    if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
      return 1
    fi
    sleep 0.5
  done
  return 1
}

create_env() {
  local code="$1" name="$2" response id
  response="$(curl -sS -X POST "$BASE/api/projects/$PROJECT_ID/environments" \
    -H 'Content-Type: application/json' \
    -d "$(jq -n --arg code "$code" --arg name "$name" \
      '{code:$code, name:$name, description:"large-response db e2e", production:false}')")"
  id="$(jq -r '.id // empty' <<<"$response")"
  if [[ -z "$id" ]]; then
    echo "could not create environment $code: $response" >&2
    return 1
  fi
  printf '%s' "$id"
}

create_large_rule() {
  local env="$1" request="$WORK_DIR/large-rule.json"
  local expected="$WORK_DIR/large-body.txt" result="$WORK_DIR/large-rule-response.json"
  python3 - "$request" "$expected" "127.0.0.1:$DOWN_PORT" "$env" "$LARGE_SIZE" <<'PY'
import json
import sys

request_path, expected_path, downstream, environment, size = sys.argv[1:]
body = '{"payload":"' + ('x' * int(size)) + '"}'
payload = {
    "name": "db-e2e-large",
    "path": "/api/e2e/large",
    "method": "GET",
    "bodyMatchType": "NONE",
    "statusCode": 200,
    "contentType": "application/json",
    "responseBody": body,
    "delayMs": 0,
    "priority": 10,
    "enabled": True,
    "environmentId": int(environment),
    "permanent": True,
    "targetHost": downstream,
}
with open(request_path, "w", encoding="utf-8") as handle:
    json.dump(payload, handle)
with open(expected_path, "w", encoding="utf-8") as handle:
    handle.write(body)
PY
  local status
  status="$(curl -sS -o "$result" -w '%{http_code}' \
    -X POST "$BASE/api/projects/$PROJECT_ID/http-rules" \
    -H 'Content-Type: application/json' --data-binary @"$request")"
  if [[ "$status" != "200" && "$status" != "201" ]]; then
    echo "could not create >4 MB rule (HTTP $status): $(head -c 500 "$result")" >&2
    return 1
  fi
  jq -r '.id // empty' "$result"
}

run_engine() {
  local engine="$1"
  stop_backend
  stop_downstream
  stop_container
  CURRENT_ENGINE="$engine"
  APP_PORT="$(free_port)"
  BASE="http://127.0.0.1:$APP_PORT"
  local container_log="$WORK_DIR/${engine}-container.log"
  local first_log="$WORK_DIR/${engine}-first.log"
  local migrated_log="$WORK_DIR/${engine}-migrated.log"
  local down_log="$WORK_DIR/${engine}-downstream.log"
  local down_err="$WORK_DIR/${engine}-downstream.err"
  local large_out="$WORK_DIR/${engine}-large.out"
  local large_err="$WORK_DIR/${engine}-large.err"

  echo
  echo "== $engine: isolated database =="
  if ! start_container "$engine"; then
    bad "$engine container started"
    return
  fi
  ok "$engine container started on random loopback port $DB_PORT"
  local version
  version="$(db_version)"
  if [[ -n "$version" ]]; then
    echo "  version: $version"
    ok "$engine reports its version"
  else
    bad "$engine version query"
  fi

  echo "== $engine: fresh schema =="
  if ! start_backend "$first_log" update; then
    bad "$engine fresh backend became ready"
    tail -40 "$first_log" 2>/dev/null | sed 's/^/    /' || true
    return
  fi
  ok "$engine fresh backend became ready"
  local fresh_type
  fresh_type="$(column_type)"
  if [[ "$engine" == "postgres" ]]; then
    check_eq "$engine fresh response_body is unbounded text" "$fresh_type" "text|unbounded"
  else
    check_eq "$engine fresh response_body is LONGTEXT" "$fresh_type" "longtext|4294967295"
  fi

  echo "== $engine: legacy response_body migration =="
  stop_backend
  if [[ "$engine" == "postgres" ]]; then
    db_sql "ALTER TABLE mock_http_rules ALTER COLUMN response_body TYPE varchar(32600)" >/dev/null
    check_eq "$engine legacy column is varchar(32600)" "$(column_type)" "character varying|32600"
  else
    db_sql "ALTER TABLE mock_http_rules MODIFY COLUMN response_body TEXT" >/dev/null
    check_eq "$engine legacy column is TEXT" "$(column_type)" "text|65535"
  fi
  if ! start_backend "$migrated_log" none; then
    bad "$engine legacy backend became ready with ddl-auto=none"
    tail -50 "$migrated_log" 2>/dev/null | sed 's/^/    /' || true
    return
  fi
  ok "$engine legacy backend became ready with ddl-auto=none"
  if [[ "$engine" == "postgres" ]]; then
    check_contains "$engine startup widened the legacy column" "$(cat "$migrated_log")" \
      "Widened 1 PostgreSQL varchar(32600) columns to text"
    check_eq "$engine migrated response_body is text" "$(column_type)" "text|unbounded"
  else
    check_contains "$engine startup widened the legacy column" "$(cat "$migrated_log")" \
      "Widened 1 MySQL text columns to LONGTEXT"
    check_eq "$engine migrated response_body is LONGTEXT" "$(column_type)" "longtext|4294967295"
  fi

  echo "== $engine: real downstream and >4 MB rule =="
  python3 "$DOWNSTREAM" >"$down_log" 2>"$down_err" &
  DOWN_PID=$!
  for _ in $(seq 1 50); do
    if [[ -s "$down_log" ]]; then break; fi
    sleep 0.1
  done
  DOWN_PORT="$(head -1 "$down_log" 2>/dev/null)"
  if [[ ! "$DOWN_PORT" =~ ^[0-9]+$ ]]; then
    bad "$engine downstream started"
    return
  fi
  ok "$engine downstream listening on $DOWN_PORT"

  local projects project_response
  projects="$(curl -fsS "$BASE/api/projects")"
  PROJECT_ID="$(jq -r '.[] | select(.code == "DEMO") | .id' <<<"$projects" | head -1)"
  if [[ -z "$PROJECT_ID" || "$PROJECT_ID" == "null" ]]; then
    bad "$engine DEMO project id"
    return
  fi
  local env_id
  env_id="$(create_env 'db-large' 'DB Large Response')" || { bad "$engine environment creation"; return; }
  local rule_id
  rule_id="$(create_large_rule "$env_id")" || { bad "$engine >4 MB rule save"; return; }
  ok "$engine saved >4 MB rule id=$rule_id"

  LARGE_BYTES="$(wc -c < "$WORK_DIR/large-body.txt" | tr -d ' ')"
  local stored_length
  if [[ "$engine" == "postgres" ]]; then
    stored_length="$(db_sql "SELECT length(response_body) FROM mock_http_rules WHERE id = $rule_id")"
  else
    stored_length="$(db_sql "SELECT CHAR_LENGTH(response_body) FROM mock_http_rules WHERE id = $rule_id")"
  fi
  check_eq "$engine stored response_body completes without truncation" "$stored_length" "$LARGE_BYTES"

  local large_status
  large_status="$(curl -sS -D "$WORK_DIR/${engine}-large.headers" -o "$WORK_DIR/${engine}-large.response" \
    -w '%{http_code}' -H 'X-Mock-Env: db-large' "$BASE/mock/DEMO/api/e2e/large")"
  check_eq "$engine /mock serves the >4 MB rule" "$large_status" "200"
  check_eq "$engine /mock body length matches" \
    "$(wc -c < "$WORK_DIR/${engine}-large.response" | tr -d ' ')" "$LARGE_BYTES"
  if cmp -s "$WORK_DIR/${engine}-large.response" "$WORK_DIR/large-body.txt"; then
    ok "$engine /mock body matches byte-for-byte"
  else
    bad "$engine /mock body differs from the stored rule"
  fi
  check_eq "$engine /mock declares the full Content-Length" \
    "$(awk 'tolower($1) == "content-length:" {print $2}' "$WORK_DIR/${engine}-large.headers" | tr -d '\r' | tail -1)" \
    "$LARGE_BYTES"

  local cp
  cp="$(cat "$CP_FILE")"
  mkdir -p "$WORK_DIR/classes"
  javac -cp "$cp" -d "$WORK_DIR/classes" "$HARNESS" || { bad "$engine agent harness compiled"; return; }
  MOCK_AGENT_HTTP_INTERCEPT_CLIENTS=resttemplate \
  java -javaagent:"$AGENT_JAR=base_url=$BASE,project=DEMO,environment=db-large,refreshSeconds=1" \
    -cp "$WORK_DIR/classes:$cp" e2e.HttpAgentE2e large "http://127.0.0.1:$DOWN_PORT" \
    >"$large_out" 2>"$large_err"
  local agent_exit=$?
  check_eq "$engine large-response agent JVM exited cleanly" "$agent_exit" "0"
  check_eq "$engine agent falls back to the real downstream" \
    "$(sed -n 's/^LARGE_FALLBACK=//p' "$large_out" | head -1)" "REAL-LARGE"
  check_contains "$engine agent rejects the declared length before reading" \
    "$(cat "$large_err")" "above the 4194304-byte cap"
  check_eq "$engine over-cap mock reached the real downstream once" \
    "$(grep -c '^/api/e2e/large$' "$down_log" || true)" "1"

  echo "== $engine: indexes and 1,000-rule query plan =="
  local indexes
  if [[ "$engine" == "postgres" ]]; then
    indexes="$(db_sql "SELECT indexname FROM pg_indexes WHERE schemaname = current_schema() AND tablename = 'mock_http_rules'")"
  else
    indexes="$(db_sql "SHOW INDEX FROM mock_http_rules")"
  fi
  check_contains "$engine keeps idx_http_rule_project" "$indexes" "idx_http_rule_project"

  local perf_env
  perf_env="$(create_env 'db-perf' 'DB Perf Rules')" || { bad "$engine perf environment creation"; return; }
  if [[ "$engine" == "postgres" ]]; then
    db_sql "INSERT INTO mock_http_rules
      (project_id, environment_id, name, path, method, body_match_type, status_code,
       content_type, delay_ms, priority, enabled, response_body, created_at, updated_at)
      SELECT $PROJECT_ID, $perf_env, 'perf-' || g, '/api/perf/' || g, 'GET', 'NONE', 200,
             'text/plain', 0, 0, TRUE, 'perf', now(), now()
      FROM generate_series(1, 1000) AS g" >/dev/null
  else
    db_sql "SET SESSION cte_max_recursion_depth = 2000;
      INSERT INTO mock_http_rules
        (project_id, environment_id, name, path, method, body_match_type, status_code,
         content_type, delay_ms, priority, enabled, response_body, created_at, updated_at)
      WITH RECURSIVE seq AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM seq WHERE n < 1000)
      SELECT $PROJECT_ID, $perf_env, CONCAT('perf-', n), CONCAT('/api/perf/', n), 'GET', 'NONE', 200,
             'text/plain', 0, 0, b'1', 'perf', NOW(), NOW()
      FROM seq" >/dev/null
  fi
  local perf_count
  perf_count="$(db_sql "SELECT COUNT(*) FROM mock_http_rules WHERE environment_id = $perf_env")"
  check_eq "$engine inserted 1,000 perf rules" "$perf_count" "1000"

  local plan
  if [[ "$engine" == "postgres" ]]; then
    plan="$(db_sql "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM mock_http_rules
      WHERE project_id = $PROJECT_ID AND enabled = TRUE AND environment_id = $perf_env
      ORDER BY priority DESC, id ASC")"
  else
    plan="$(db_sql "EXPLAIN ANALYZE SELECT * FROM mock_http_rules
      WHERE project_id = $PROJECT_ID AND enabled = b'1' AND environment_id = $perf_env
      ORDER BY priority DESC, id ASC")"
  fi
  printf '%s\n' "$plan" >"$WORK_DIR/${engine}-query-plan.txt"
  if [[ -n "$plan" ]]; then
    ok "$engine rule lookup query plan captured"
  else
    bad "$engine rule lookup query plan"
  fi
  echo "  plan:"
  printf '%s\n' "$plan" | sed 's/^/    /'

  echo "== $engine: cleanup =="
  stop_backend
  stop_downstream
  stop_container
  echo "  $engine checks complete"
}

for engine in "${ENGINES[@]}"; do
  run_engine "$engine"
done

echo
echo "== Summary =="
echo "  passed: $PASS, failed: $FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
echo "  PostgreSQL/MySQL large-response E2E passed"
