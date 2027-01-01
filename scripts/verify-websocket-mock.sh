#!/usr/bin/env bash
# Isolated end-to-end verification for WebSocket mock (R43).
#
# Starts a temporary H2 backend on a random loopback port, creates rules for WebSocket mock
# (ANY /chat template, GET /room/** wildcard, JSON template with path/method), then drives real
# WebSocket sessions with Node's built-in client: unmatched path echoes, matched rule renders
# {{request.body}}/{{request.path}}/{{request.method}}, wildcard covers sub-paths, POST-only
# rules are not served on WS, unknown project/env and production env close on open with reason
# codes, oversized messages close with 1009, and invocation logs record matched/miss rows.
# Never contacts the resident 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (>=22, free port picker + WebSocket client).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[ws-mock-e2e] %s\n' "$*"; }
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

for tool in node java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[ws-mock-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[ws-mock-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
WS_BASE="ws://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-ws-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="WS$(date +%H%M%S)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[ws-mock-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[ws-mock-e2e] FAIL: backend did not become ready" >&2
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

WS_OUT=""
probe() { # probe <env> <path> [messages...]
  local env="$1" path="$2"; shift 2
  WS_OUT="$(node "$ROOT/scripts/ws-probe.mjs" "$WS_BASE/mock-ws/$PROJECT_CODE/$env?path=$path" "$@" 2>"$TMP_DIR/probe.err")" || true
}
probe_url() { # probe_url <full-ws-url> [messages...]
  local url="$1"; shift
  WS_OUT="$(node "$ROOT/scripts/ws-probe.mjs" "$url" "$@" 2>"$TMP_DIR/probe.err")" || true
}
ws_field() { jq -r "$1" <<<"$WS_OUT"; }

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"WebSocket mock E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[ws-mock-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

echo "== 建规则：WebSocket 模板规则 =="
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"ws-chat", path:"/chat", method:"ANY", statusCode:200, contentType:"text/plain",
  responseBody:"reply:{\"echo\":{{request.body}}}"}')"
check_eq "ANY /chat 模板规则创建成功" "$HTTP_STATUS" "201"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"ws-wild", path:"/room/**", method:"GET", statusCode:200, contentType:"text/plain",
  responseBody:"room-{{request.body}}"}')"
check_eq "GET /room/** 通配规则创建成功" "$HTTP_STATUS" "201"

# bash 3.2 会对双引号内命令替换结果做花括号展开（JSON 里的逗号会被切碎）：先赋变量再传参。
JSON_RULE_BODY="$(jq -nc '{
  name:"ws-json", path:"/json", method:"ANY", statusCode:200, contentType:"application/json",
  responseBody:"{\"method\":\"{{request.method}}\",\"path\":\"{{request.path}}\",\"body\":\"{{request.body}}\"}"}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$JSON_RULE_BODY"
check_eq "ANY /json 上下文模板规则创建成功" "$HTTP_STATUS" "201"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"ws-post-only", path:"/post-only", method:"POST", statusCode:200, contentType:"text/plain",
  responseBody:"post-rule-should-not-hit"}')"
check_eq "POST-only 规则创建成功（用于验证 WS 不消费）" "$HTTP_STATUS" "201"

echo "== 未命中规则：原样回显 =="
probe default "/other" "ping"
check_eq "未命中路径连接成功" "$(ws_field '.opened')" "true"
check_eq "未命中规则原样回显" "$(ws_field '.replies[0]')" "ping"

echo "== 命中模板规则 =="
probe default "/chat" "hello" "again"
check_eq "连接成功" "$(ws_field '.opened')" "true"
check_eq "首条消息按模板渲染 {{request.body}}" "$(ws_field '.replies[0]')" 'reply:{"echo":hello}'
check_eq "同一会话第二条消息独立渲染" "$(ws_field '.replies[1]')" 'reply:{"echo":again}'

probe default "/json" "abc"
check_eq "JSON 模板 {{request.method}} = WS" "$(ws_field '.replies[0]')" '{"method":"WS","path":"/json","body":"abc"}'

echo "== 通配路径与方法过滤 =="
probe default "/room/1" "hi"
check_eq "通配 /room/** 覆盖子路径" "$(ws_field '.replies[0]')" "room-hi"

probe default "/post-only" "x"
check_eq "POST 规则不在 WS 生效（回显）" "$(ws_field '.replies[0]')" "x"

echo "== 打开守卫：未知项目 / 环境 / 生产环境 =="
probe_url "$WS_BASE/mock-ws/no-such-project/default?path=/chat"
check_eq "未知项目被服务端关闭（1003）" "$(ws_field '.closed.code')" "1003"
check_eq "未知项目关闭原因" "$(ws_field '.closed.reason')" "MOCK_PROJECT_NOT_FOUND"

probe_url "$WS_BASE/mock-ws/$PROJECT_CODE/no-such-env?path=/chat"
check_eq "未知环境关闭原因" "$(ws_field '.closed.reason')" "MOCK_ENV_NOT_FOUND"

call POST "/api/projects/$PROJECT_ID/environments" "$(jq -nc '{
  code:"prodws", name:"生产WS", production:true}')"
check_eq "生产环境创建成功" "$HTTP_STATUS" "201"
probe prodws "/chat"
check_eq "生产环境关闭原因" "$(ws_field '.closed.reason')" "PRODUCTION_ENVIRONMENT"

echo "== 超限消息：64KB 上限断开 =="
probe default "/other" "__BIG__"
check_eq "超限消息被断开（1009）" "$(ws_field '.closed.code')" "1009"
check_eq "超限关闭原因是大小限制" "$(ws_field '.closed.reason')" "MOCK_MESSAGE_TOO_LARGE"
check_eq "超限消息无回复" "$(ws_field '.replies | length')" "0"

echo "== 调用日志：命中与未命中都落库 =="
call GET "/api/projects/$PROJECT_ID/logs?type=WS&matched=true&size=50" ""
check_eq "命中日志查询成功" "$HTTP_STATUS" "200"
check_eq "命中日志含 ws-chat 规则" \
  "$(jq -r '[.content[] | select(.ruleName=="ws-chat")] | length > 0' <<<"$RESP_BODY")" "true"
check_eq "命中日志目标为 WS /chat" \
  "$(jq -r '[.content[] | select(.target=="WS /chat")] | length > 0' <<<"$RESP_BODY")" "true"

call GET "/api/projects/$PROJECT_ID/logs?type=WS&matched=false&size=50" ""
check_eq "未命中日志查询成功" "$HTTP_STATUS" "200"
check_eq "未命中日志原因 NO_RULE" \
  "$(jq -r '[.content[] | select(.missReason=="NO_RULE" and .requestPath=="/other")] | length > 0' <<<"$RESP_BODY")" "true"
check_eq "未命中日志无规则 id" \
  "$(jq -r '[.content[] | select(.missReason=="NO_RULE")] | all(.ruleId == null)' <<<"$RESP_BODY")" "true"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  if [[ -s "$TMP_DIR/probe.err" ]]; then
    echo "--- probe stderr ---"
    tail -20 "$TMP_DIR/probe.err"
  fi
  exit 1
fi
