#!/usr/bin/env bash
# Isolated end-to-end verification for 录制批量转规则提交端点幂等键 (R25).
#
# Starts a temporary H2 backend on a random loopback port, seeds two recordings through the
# agent ingest endpoint, then proves: an unkeyed duplicate-strategy rerun still duplicates (old
# baseline), an invalid key is refused, preview never consumes a key, first keyed commit stores
# a snapshot, same-key reruns replay that snapshot without writing, same key with a different
# request fingerprint is 409 and keeps the snapshot, a fresh key is a fresh commit, and the same
# key in another environment is independent. It never contacts 8081/5173 and removes its temp dir.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[to-rules-idem] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in ${text:0:220})"; fi
}
check_not_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" != *"$needle"* ]]; then ok "$desc"; else bad "$desc (unexpected '$needle' in ${text:0:220})"; fi
}
check_ge() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" =~ ^[0-9]+$ && "$actual" -ge "$expected" ]]; then ok "$desc"; else bad "$desc (expected >= $expected, got '$actual')"; fi
}

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[to-rules-idem] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[to-rules-idem] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-to-rules-idem.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="TRI$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[to-rules-idem] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (db $TMP_DIR/mockdb), project $PROJECT_CODE"
env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  MOCK_RECORDING_MAX_BODY_BYTES=65536 \
  MOCK_RECORDING_MAX_ENTRIES=200 \
  MOCK_RECORDING_RETENTION_SECONDS=86400 \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PORT" \
    --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
    >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!

ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
if [[ "$ready" != "1" ]]; then
  tail -40 "$TMP_DIR/backend.log" >&2
  echo "[to-rules-idem] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> <json-body-or-empty> [extra curl args...]
  local method="$1" path="$2" body="$3"
  shift 3
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' "$@")
  if [[ -n "$body" ]]; then args+=(-d "$body"); fi
  local out
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}
MOCK_HEADERS=""
mock_call() { # mock_call <METHOD> <path> [extra curl args...]
  local method="$1" path="$2"
  shift 2
  local out
  out="$(command curl -sS -D "$TMP_DIR/mock.headers" -X "$method" "$BASE/mock/$PROJECT_CODE$path" "$@" -w $'\n%{http_code}')" || true
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
  MOCK_HEADERS="$(tr -d '\r' < "$TMP_DIR/mock.headers" 2>/dev/null || true)"
}


echo "== 幂等键：校验与回放（duplicate 策略重跑不重复生成）=="
call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"批量转规则幂等 E2E"}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[to-rules-idem] FAIL: create project $HTTP_STATUS $RESP_BODY" >&2; exit 1; }
PROJECT_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[to-rules-idem] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"other","name":"other","production":false}'
OTHER_ID="$(jq -r '.id' <<<"$RESP_BODY")"

rule_count() { command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules" | jq 'length'; }
COMMIT_PATH="/api/projects/$PROJECT_ID/recordings/to-rules"
PREVIEW_PATH="/api/projects/$PROJECT_ID/recordings/to-rules/preview"

NOW="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
upload="$(jq -nc --arg pc "$PROJECT_CODE" --arg now "$NOW" '{
  projectCode:$pc, environment:"dev", agentId:"idem-agent",
  records:[
    {method:"GET", path:"/idem/orders", status:200, contentType:"application/json", responseBody:"{\"total\":1}", recordedAt:$now},
    {method:"POST", path:"/idem/pay", status:200, contentType:"application/json", responseBody:"{\"paid\":true}", recordedAt:$now}
  ]
}')"
call POST "/api/agent/recordings" "$upload"
check_eq "录制入库" "$HTTP_STATUS" "202"
call GET "/api/projects/$PROJECT_ID/recordings?environment=dev" ""
REC_ORDERS="$(jq -r '.items[] | select(.path=="/idem/orders") | .id' <<<"$RESP_BODY")"
REC_PAY="$(jq -r '.items[] | select(.path=="/idem/pay") | .id' <<<"$RESP_BODY")"
RECS="[$REC_ORDERS,$REC_PAY]"
BASE_PAYLOAD="$(jq -nc --argjson env "$DEV_ID" --argjson ids "$RECS" '{environmentId:$env, recordingIds:$ids, conflictStrategy:"duplicate"}')"

COUNT0="$(rule_count)"
check_eq "起点无规则" "$COUNT0" "0"

# 无幂等键的旧行为基线：duplicate 重跑会重复生成（证明幂等键确实堵住了这个坑）
call POST "$COMMIT_PATH" "$(jq -c '. + {conflictStrategy:"duplicate"}' <<<"$BASE_PAYLOAD")"
check_eq "无键首次提交 200" "$HTTP_STATUS" "200"
check_eq "无键提交不返回回放标记" "$(jq -r '.idempotentReplay // "absent"' <<<"$RESP_BODY")" "absent"
check_eq "无键首次生成 2 条" "$(rule_count)" "2"

echo "== 校验类 =="
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"bad key"}' <<<"$BASE_PAYLOAD")"
check_eq "非法幂等键字符 400" "$HTTP_STATUS" "400"
check_contains "非法幂等键提示" "$RESP_BODY" "idempotencyKey"
LONGKEY="$(printf 'a%.0s' $(seq 1 129))"
call POST "$COMMIT_PATH" "$(jq -c --arg k "$LONGKEY" '. + {idempotencyKey:$k}' <<<"$BASE_PAYLOAD")"
check_eq "超 128 字符幂等键 400" "$HTTP_STATUS" "400"

echo "== 预检不占用键、首次提交落快照 =="
call POST "$PREVIEW_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "预检携带幂等键 200" "$HTTP_STATUS" "200"
check_eq "预检零写入" "$(rule_count)" "2"
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "首次带键提交 200" "$HTTP_STATUS" "200"
check_eq "首次提交 idempotentReplay=false" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "false"
check_eq "首次提交回显幂等键" "$(jq -r '.idempotencyKey' <<<"$RESP_BODY")" "key-dup-1"
check_eq "首次提交生成 2 条副本" "$(rule_count)" "4"
FIRST_IDS="$(jq -r '[.results[].ruleId] | sort | join(",")' <<<"$RESP_BODY")"

echo "== 同键重跑：回放上次结果，不重复生成 =="
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "重跑 200" "$HTTP_STATUS" "200"
check_eq "重跑 idempotentReplay=true" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "true"
check_eq "重跑回放同一批规则 id" "$(jq -r '[.results[].ruleId] | sort | join(",")' <<<"$RESP_BODY")" "$FIRST_IDS"
check_eq "重跑结果条数不变" "$(jq -r '.results | length' <<<"$RESP_BODY")" "2"
check_contains "重跑文案说明幂等命中" "$(jq -r '.message' <<<"$RESP_BODY")" "幂等命中"
check_eq "重跑不新增规则" "$(rule_count)" "4"
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "第三次同键重跑仍不新增" "$(rule_count)" "4"

echo "== 同键不同请求：409 且不覆盖快照 =="
call POST "$COMMIT_PATH" "$(jq -c '. + {conflictStrategy:"skip", idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "同键换策略 409" "$HTTP_STATUS" "409"
check_contains "409 说明幂等键冲突" "$RESP_BODY" "幂等键"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$DEV_ID" --argjson id "$REC_ORDERS" '{environmentId:$env, recordingIds:[$id], conflictStrategy:"duplicate", idempotencyKey:"key-dup-1"}')"
check_eq "同键换来源 409" "$HTTP_STATUS" "409"
check_eq "冲突后零写入" "$(rule_count)" "4"
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-1"}' <<<"$BASE_PAYLOAD")"
check_eq "冲突后原键仍回放" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "true"

echo "== 键作用域：环境隔离 + 不同键各算各的 =="
call POST "$COMMIT_PATH" "$(jq -c '. + {idempotencyKey:"key-dup-2"}' <<<"$BASE_PAYLOAD")"
check_eq "换新键视为新提交" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "false"
check_eq "新键再生成 2 条" "$(rule_count)" "6"
call POST "$COMMIT_PATH" "$(jq -nc --argjson env "$OTHER_ID" --argjson ids "$RECS" '{environmentId:$env, recordingIds:$ids, idempotencyKey:"key-dup-1"}')"
check_eq "另一环境同键互不干扰 200" "$HTTP_STATUS" "200"
check_eq "另一环境同键非回放" "$(jq -r '.idempotentReplay' <<<"$RESP_BODY")" "false"

echo
echo "[to-rules-idem] PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
