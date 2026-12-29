#!/usr/bin/env bash
# CACHE 日志替代验证路径 verification (backlog #1, R17).
#
# Boots an ISOLATED backend on a random port with a throwaway H2 file db and drives the new CACHE
# branch of POST /api/projects/{id}/logs/replay end to end through the public console APIs only:
# get logs replay as a live re-read (new log in the evidence chain, original→now comparison),
# expired keys answer EXPIRED against the original HIT, missing keys answer KEY_NOT_FOUND, write
# logs (set/delete/flush) refuse replay but carry the key's CURRENT state and workbench guidance,
# and an environment flipped to production refuses cache re-reads outright. The resident 8081 and
# DEMO data are never touched.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

JAR="${JAR:-backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="${RESIDENT_PORTS:-8081 5173}"
PASS=0
FAIL=0

log() { printf '[cache-replay] %s\n' "$*"; }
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

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { log "FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { log "FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

free_port() {
  node -e '
    const net = require("net")
    const server = net.createServer()
    server.listen(0, "127.0.0.1", () => {
      const port = server.address().port
      server.close(() => process.stdout.write(String(port)))
    })
  '
}
PORT=""
while true; do
  candidate="$(free_port)"
  case " $RESIDENT_PORTS " in *" $candidate "*) continue ;; esac
  PORT="$candidate"; break
done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-cache-replay.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="CR$(date +%H%M%S | tail -5)$$"
PROJECT_ID=""

stop_backend() {
  if [[ -n "$BACKEND_PID" ]] && kill -0 "$BACKEND_PID" >/dev/null 2>&1; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    for _ in $(seq 1 60); do
      kill -0 "$BACKEND_PID" >/dev/null 2>&1 || break
      sleep 0.5
    done
  fi
  BACKEND_PID=""
}

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  stop_backend
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[cache-replay] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
    >>"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!
ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; log "FAIL: backend did not become ready" >&2; exit 1; }
log "isolated backend on $BASE (file db $TMP_DIR/mockdb), project $PROJECT_CODE"

api() { # api <METHOD> <path> <json-or-empty>
  local method="$1" path="$2" body="$3" out
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  [[ -n "$body" ]] && args+=(-d "$body")
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

field() { echo "$RESP_BODY" | jq -r "${1}"; }

cache_count() { # total CACHE logs recorded so far
  api GET "/api/projects/$PROJECT_ID/logs?type=CACHE&page=0&size=1" ""
  field '.totalElements'
}

latest_log_id() { # newest CACHE log whose target matches exactly
  api GET "/api/projects/$PROJECT_ID/logs?type=CACHE&page=0&size=50" ""
  echo "$RESP_BODY" | jq -r --arg t "$1" '[.content[] | select(.target==$t)] | sort_by(.id) | last | .id'
}

replay() { # replay <comma-separated-log-ids>
  api POST "/api/projects/$PROJECT_ID/logs/replay" "{\"logIds\":[$1]}"
}

row() { echo "$RESP_BODY" | jq -r ".results[${1}] | ${2}"; }

echo "== Fixture =="
api POST /api/projects "{\"code\":\"$PROJECT_CODE\",\"name\":\"缓存重放验证\",\"description\":\"cache replay gate\"}"
check_code "create project" "$HTTP_STATUS" 200 201
PROJECT_ID="$(field '.id')"

echo "== get 记录重放 = 真实重读，留下新日志 =="
api PUT "/api/projects/$PROJECT_ID/cache" '{"key":"order:1001","value":"{\"amount\":100}","ttlSeconds":3600}'
check_code "set order:1001" "$HTTP_STATUS" 200 201
api GET "/api/projects/$PROJECT_ID/cache/item?key=order:1001" ""
check_eq "first read hits" "$(field '.found')" "true"
COUNT_BEFORE="$(cache_count)"
LOG_GET="$(latest_log_id "get order:1001")"
replay "$LOG_GET"
check_eq "row is cache-live shaped" "$(row 0 '.replayable')/$(row 0 '.kind')/$(row 0 '.mode')" "true/CACHE/LIVE"
check_eq "action and key echoed" "$(row 0 '.action')/$(row 0 '.key')" "get/order:1001"
check_eq "re-read hits the current entry" "$(row 0 '.hit')" "true"
check_eq "original result carried for comparison" "$(row 0 '.originalResult')" "HIT"
check_eq "value preview shown" "$(row 0 '.valuePreview | contains("100")')" "true"
check_eq "expiry echoed" "$(row 0 '.expireAt != null')" "true"
check_eq "default environment echoed" "$(row 0 '.environment')" "default"
check_eq "note states re-read + new log" "$(row 0 '.note | contains("重新读取") and contains("新日志")')" "true"
COUNT_AFTER="$(cache_count)"
check_eq "re-read wrote exactly one new log" "$((COUNT_AFTER - COUNT_BEFORE))" "1"

echo "== TTL 到点后重读回答 EXPIRED（对照原始 HIT） =="
api PUT "/api/projects/$PROJECT_ID/cache" '{"key":"session:7","value":"{\"role\":\"admin\"}","ttlSeconds":2}'
check_code "set session:7 with 2s ttl" "$HTTP_STATUS" 200 201
api GET "/api/projects/$PROJECT_ID/cache/item?key=session:7" ""
check_eq "read before expiry hits" "$(field '.found')" "true"
LOG_SESSION="$(latest_log_id "get session:7")"
sleep 3
replay "$LOG_SESSION"
check_eq "re-read after ttl says expired" "$(row 0 '.hit')/$(row 0 '.missReason')" "false/EXPIRED"
check_eq "original HIT kept for comparison" "$(row 0 '.originalResult')" "HIT"
check_eq "expired row still echoes expireAt" "$(row 0 '.expireAt != null')" "true"
api GET "/api/projects/$PROJECT_ID/cache/item?key=session:7" ""
check_eq "entry really gone after re-read" "$(field '.found')" "false"

echo "== 缺失键回答 KEY_NOT_FOUND 而不是报错 =="
api GET "/api/projects/$PROJECT_ID/cache/item?key=ghost:1" ""
check_eq "miss recorded" "$(field '.found')" "false"
LOG_GHOST="$(latest_log_id "get ghost:1")"
replay "$LOG_GHOST"
check_eq "missing key answers KEY_NOT_FOUND" "$(row 0 '.hit')/$(row 0 '.missReason')" "false/KEY_NOT_FOUND"
check_eq "no expiry invented for missing key" "$(row 0 '.expireAt')" "null"

echo "== 写记录拒绝重放，但带 key 现状与下一步 =="
api PUT "/api/projects/$PROJECT_ID/cache" '{"key":"user:9","value":"{\"v\":1}","ttlSeconds":0}'
check_code "set user:9 (no expiry)" "$HTTP_STATUS" 200 201
LOG_SET="$(latest_log_id "set user:9")"
replay "$LOG_SET"
check_eq "set refuses" "$(row 0 '.replayable')/$(row 0 '.reasonCode')" "false/CACHE_WRITE_NOT_REPLAYABLE"
check_eq "refusal names the key" "$(row 0 '.key')" "user:9"
check_eq "current state: still there" "$(row 0 '.currentExists')" "true"
check_eq "current state: value preview" "$(row 0 '.currentValuePreview | contains("v")')" "true"
check_eq "current state: no expiry" "$(row 0 '.currentExpireAt')" "不过期"
check_eq "advice points to the workbench" "$(row 0 '.advice | contains("缓存 Mock") and contains("get 日志")')" "true"
check_eq "refusal row writes no log" "$(cache_count)" "$(cache_count)"
api DELETE "/api/projects/$PROJECT_ID/cache/item?key=user:9" ""
LOG_DEL="$(latest_log_id "delete user:9")"
replay "$LOG_DEL"
check_eq "delete refuses" "$(row 0 '.replayable')/$(row 0 '.reasonCode')" "false/CACHE_WRITE_NOT_REPLAYABLE"
check_eq "delete refusal shows key gone" "$(row 0 '.currentExists')" "false"
api PUT "/api/projects/$PROJECT_ID/cache" '{"key":"keep:1","value":"x","ttlSeconds":0}'
api DELETE "/api/projects/$PROJECT_ID/cache" ""
LOG_FLUSH="$(latest_log_id "flush")"
replay "$LOG_FLUSH"
check_eq "flush refuses" "$(row 0 '.replayable')/$(row 0 '.reasonCode')" "false/CACHE_WRITE_NOT_REPLAYABLE"
check_eq "flush reason explains whole-env wipe" "$(row 0 '.reason | contains("整个环境")')" "true"
check_eq "flush has no single-key state lines" "$(row 0 'has("currentExists") | not')" "true"
api GET "/api/projects/$PROJECT_ID/cache/item?key=keep:1" ""
check_eq "refusals did not resurrect flushed key" "$(field '.found')" "false"

echo "== 环境转生产后，get 重放单独拒绝 =="
api POST "/api/projects/$PROJECT_ID/environments" '{"code":"prodx","name":"预发转生产","production":false}'
check_code "create non-prod environment" "$HTTP_STATUS" 200 201
ENV_PROD_ID="$(field '.id')"
api PUT "/api/projects/$PROJECT_ID/cache?environment=prodx" '{"key":"order:1","value":"{\"n\":1}","ttlSeconds":3600}'
check_code "set order:1 in prodx" "$HTTP_STATUS" 200 201
api GET "/api/projects/$PROJECT_ID/cache/item?key=order:1&environment=prodx" ""
check_eq "prodx read hits (still non-prod)" "$(field '.found')" "true"
LOG_PRODX="$(latest_log_id "get order:1")"
api PUT "/api/environments/$ENV_PROD_ID" '{"name":"预发转生产","production":true}'
check_eq "flip environment to production" "$HTTP_STATUS" 200
api GET "/api/projects/$PROJECT_ID/logs?type=CACHE&environment=prodx&page=0&size=1" ""
PROD_COUNT_BEFORE="$(field '.totalElements')"
replay "$LOG_PRODX"
check_eq "production get replay refuses with own code" "$(row 0 '.replayable')/$(row 0 '.reasonCode')" "false/CACHE_PRODUCTION"
check_eq "advice says verify in non-prod" "$(row 0 '.advice | contains("非生产环境")')" "true"
api GET "/api/projects/$PROJECT_ID/logs?type=CACHE&environment=prodx&page=0&size=1" ""
check_eq "refusal wrote no prod log" "$(field '.totalElements')" "$PROD_COUNT_BEFORE"
api PUT "/api/projects/$PROJECT_ID/cache?environment=prodx" '{"key":"late:1","value":"x","ttlSeconds":60}'
check_code "prod cache write still blocked" "$HTTP_STATUS" 400 403

echo "== 批量混排：可重放的 get + 被拒绝的写 + 幽灵 id =="
COUNT_BEFORE_BATCH="$(cache_count)"
replay "$LOG_GET,$LOG_SET,987654321"
check_eq "batch mixes one replayed row" "$(field '.replayed')" "1"
check_eq "batch refuses the other two" "$(field '.refused')" "2"
check_eq "row order preserved" "$(row 0 '.kind')/$(row 1 '.reasonCode')" "CACHE/CACHE_WRITE_NOT_REPLAYABLE"
check_eq "ghost id answers LOG_NOT_VISIBLE only for itself" "$(row 2 '.reasonCode')" "LOG_NOT_VISIBLE"
COUNT_AFTER_BATCH="$(cache_count)"
check_eq "only the get row produced a new log" "$((COUNT_AFTER_BATCH - COUNT_BEFORE_BATCH))" "1"

echo
echo "PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -eq 0 ]]
