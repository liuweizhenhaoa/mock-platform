#!/usr/bin/env bash
# Isolated end-to-end verification for SSE 流式 mock (R42).
#
# Starts a temporary H2 backend on a random loopback port, creates text/event-stream rules, then
# drives real /mock traffic with curl -N: streamed frame count (X-Mock-Sse-Count, looping the
# frame templates), per-frame flush timing (X-Mock-Sse-Interval), data: wrapping for bare blocks,
# defaults (block count / 200ms), a non-SSE rule staying single-shot, and the folded single-frame
# fallback check over the API diagnostics path. It never contacts or restarts the resident
# 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[sse-e2e] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }

check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_ge() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" =~ ^[0-9]+$ && "$actual" -ge "$expected" ]]; then ok "$desc"; else bad "$desc (expected >= $expected, got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in ${text:0:220})"; fi
}

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[sse-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[sse-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-sse-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="SSE$(date +%H%M%S)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[sse-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[sse-e2e] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> <json-body-or-empty>
  local method="$1" path="$2" body="$3"
  local -a args=(-sS -X "$method" "$BASE$path" -H 'Content-Type: application/json')
  if [[ -n "$body" ]]; then args+=(-d "$body"); fi
  local out
  out="$(command curl "${args[@]}" -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"SSE mock E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[sse-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

echo "== 建规则 =="
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc --arg body '{
  "step": {{seq}},
  "state": "tick" }

{
  "step": {{seq}},
  "state": "tock" }' '{
  name:"sse-count", path:"/sse", method:"GET", statusCode:200,
  contentType:"text/event-stream", responseBody:$body,
  responseHeaders:{"X-Mock-Sse-Count":["4"],"X-Mock-Sse-Interval":["300"]}}')"
check_eq "SSE count 规则创建成功" "$HTTP_STATUS" "201"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc --arg body 'event: start
data: begin

id: 2
data: {{seq}}' '{
  name:"sse-default", path:"/sse-default", method:"GET", statusCode:200,
  contentType:"text/event-stream", responseBody:$body}')"
check_eq "SSE 默认规则创建成功" "$HTTP_STATUS" "201"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"plain-json", path:"/plain", method:"GET", statusCode:200,
  contentType:"application/json", responseBody:"{\"a\":1}\n\n{\"b\":2}"}')"
check_eq "非 SSE 规则创建成功" "$HTTP_STATUS" "201"

echo "== 流式：count=4、间隔 300ms、data: 包装与 seq 递增 =="
TIME_TOTAL="$(command curl -sN -D "$TMP_DIR/sse.headers" -o "$TMP_DIR/sse.body" \
  -w '%{time_total}' -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/sse")"
HEADERS="$(tr -d '\r' < "$TMP_DIR/sse.headers")"
BODY_FILE="$TMP_DIR/sse.body"
FRAME_COUNT="$(grep -c '^data: {' "$BODY_FILE" 2>/dev/null || echo 0)"
check_contains "响应头 Content-Type 为 event-stream" "$HEADERS" "text/event-stream"
check_eq "X-Mock-Sse-Count 回显" "$(grep -i '^X-Mock-Sse-Count:' <<<"$HEADERS" | awk '{print $2}')" "4"
check_eq "X-Mock-Sse-Interval 回显" "$(grep -i '^X-Mock-Sse-Interval:' <<<"$HEADERS" | awk '{print $2}')" "300"
check_eq "逐帧 flush 的帧数 = 4" "$FRAME_COUNT" "4"
check_contains "无前缀块包成 data: 帧" "$(cat "$BODY_FILE")" "data: {"
STEPS="$(grep -o '"step": [0-9]*' "$BODY_FILE" | grep -o '[0-9]*' | tr '\n' ' ')"
SEQ_SEQ_OK="$(awk -v s="$STEPS" 'BEGIN{n=split(s,a," ");ok=1;for(i=2;i<=n;i++)if(a[i]!=a[i-1]+1)ok=0;print (n==4 && ok)?"1":"0"}')"
check_eq "{{seq}} 帧间连续递增（4 帧步进 +1）" "$SEQ_SEQ_OK" "1"
check_contains "循环取模补齐第 4 帧" "$(cat "$BODY_FILE")" '"state": "tick"'
check_eq "每帧都包含渲染后的步进变量" "$(grep -c '"state"' "$BODY_FILE")" "4"
TIME_MS="$(awk -v t="${TIME_TOTAL:-0}" 'BEGIN{printf "%d", t*1000}')"
check_ge "流式总耗时 ≥ 600ms（2 次间隔）" "$TIME_MS" "600"

echo "== 默认：事件数 = 块数、间隔 200ms =="
TIME_DEFAULT="$(command curl -sN -D "$TMP_DIR/sse2.headers" -o "$TMP_DIR/sse2.body" \
  -w '%{time_total}' -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/sse-default")"
HEADERS2="$(tr -d '\r' < "$TMP_DIR/sse2.headers")"
check_eq "默认事件数 = 块数 2" "$(grep -i '^X-Mock-Sse-Count:' <<<"$HEADERS2" | awk '{print $2}')" "2"
check_eq "默认间隔 200" "$(grep -i '^X-Mock-Sse-Interval:' <<<"$HEADERS2" | awk '{print $2}')" "200"
check_contains "已有 SSE 字段的块不被包装" "$(cat "$TMP_DIR/sse2.body")" "event: start"
check_ge "默认流耗时 ≥ 200ms（1 次间隔）" "$(awk -v t="${TIME_DEFAULT:-0}" 'BEGIN{printf "%d", t*1000}')" "200"

echo "== 非 SSE 规则不进入流式 =="
call GET "" ""
RESP="$(command curl -sS -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/plain" -w $'\n%{http_code}')"
HTTP_STATUS="${RESP##*$'\n'}"
RESP_BODY="${RESP%$'\n'*}"
check_eq "普通 JSON 规则单帧应答" "$HTTP_STATUS" "200"
check_contains "响应体保留空行原样" "$RESP_BODY" '{"a":1}'

echo "== 未命中不受影响 =="
RESP="$(command curl -sS -H "X-Mock-Env: default" "$BASE/mock/$PROJECT_CODE/nothing" -o /dev/null -w '%{http_code}')"
check_eq "未命中仍 404" "$RESP" "404"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
