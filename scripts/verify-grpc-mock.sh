#!/usr/bin/env bash
# Isolated end-to-end verification for gRPC mock (R44).
#
# Starts a temporary H2 backend on a random loopback port with mock.grpc.enabled=true and a
# random gRPC port, creates /pkg.Service/Method HTTP rules, refreshes registration, then drives
# real gRPC unary calls over cleartext HTTP/2 (Node's built-in http2 client): text and base64
# response bodies, priority/path/method matching, grpc-status header errors, bad base64, disabled
# and unregistered methods, missing/unknown project, unknown/production env, rule deletion with
# refresh, and GRPC invocation logs. It never contacts or restarts the resident 8081 / 5173
# services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (>=22, free port picker + http2 client).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765 9091"
PASS=0
FAIL=0

log() { printf '[grpc-mock-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[grpc-mock-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[grpc-mock-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
pick_port() {
  local candidate
  while true; do
    candidate="$(free_port)"
    case " $RESIDENT_PORTS ${PORT:-} " in *" $candidate "*) continue ;; esac
    printf '%s' "$candidate"
    return
  done
}
PORT="$(pick_port)"
GRPC_PORT="$(pick_port)"
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-grpc-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="GRPC$(date +%H%M%S)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[grpc-mock-e2e] kept temporary directory: %s\n' "$TMP_DIR"
  else
    rm -rf "$TMP_DIR"
  fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (grpc $GRPC_PORT, db $TMP_DIR/mockdb), project $PROJECT_CODE"
env -u SPRING_PROFILES_ACTIVE \
  MOCK_AUTH_ENABLED=false \
  MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" \
    --server.port="$PORT" \
    --mock.grpc.enabled=true \
    --mock.grpc.port="$GRPC_PORT" \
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
  echo "[grpc-mock-e2e] FAIL: backend did not become ready" >&2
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

GRPC_OUT=""
grpc_call() { # grpc_call <project|-> <env|-> <fullMethod> <payloadText>
  GRPC_OUT="$(node "$ROOT/scripts/grpc-probe.mjs" "$GRPC_PORT" "$1" "$2" "$3" "$4" 2>"$TMP_DIR/probe.err")" || true
}
gfield() { jq -r "$1" <<<"$GRPC_OUT"; }

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"gRPC mock E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[grpc-mock-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

echo "== 建规则：/pkg.Service/Method =="
RULE_JSON="$(jq -nc '{
  name:"grpc-sayhello", path:"/demo.Greeter/SayHello", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"hello-grpc", responseHeaders:{}}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "SayHello 规则创建成功" "$HTTP_STATUS" "201"

RULE_JSON="$(jq -nc '{
  name:"grpc-binary", path:"/demo.Greeter/Binary", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"base64:AAECAw==", responseHeaders:{}}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "Binary base64 规则创建成功" "$HTTP_STATUS" "201"

RULE_JSON="$(jq -nc '{
  name:"grpc-fail", path:"/demo.Greeter/Fail", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"",
  responseHeaders:{"grpc-status":["5"],"grpc-message":["order not found"]}}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "Fail 错误头规则创建成功" "$HTTP_STATUS" "201"

RULE_JSON="$(jq -nc '{
  name:"grpc-pick-low", path:"/demo.Greeter/Pick", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"low", responseHeaders:{}, priority:1}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "Pick 低优先级规则创建成功" "$HTTP_STATUS" "201"
PICK_LOW_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

RULE_JSON="$(jq -nc '{
  name:"grpc-pick-high", path:"/demo.Greeter/Pick", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"high", responseHeaders:{}, priority:10}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "Pick 高优先级规则创建成功" "$HTTP_STATUS" "201"
PICK_HIGH_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

RULE_JSON="$(jq -nc '{
  name:"grpc-getonly", path:"/demo.Greeter/GetOnly", method:"GET", statusCode:200,
  contentType:"application/grpc", responseBody:"nope", responseHeaders:{}}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "GET 方法规则创建成功（不应服务 gRPC）" "$HTTP_STATUS" "201"

RULE_JSON="$(jq -nc '{
  name:"grpc-disabled", path:"/demo.Greeter/Disabled", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"never", responseHeaders:{}, enabled:false}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "停用规则创建成功" "$HTTP_STATUS" "201"

RULE_JSON="$(jq -nc '{
  name:"grpc-badb64", path:"/demo.Greeter/BadB64", method:"POST", statusCode:200,
  contentType:"application/grpc", responseBody:"base64:@@@@", responseHeaders:{}}')"
call POST "/api/projects/$PROJECT_ID/http-rules" "$RULE_JSON"
check_eq "非法 base64 规则创建成功" "$HTTP_STATUS" "201"

echo "== 刷新注册：/api/grpc-mock/status 与 refresh =="
call POST "/api/grpc-mock/refresh" ""
check_eq "刷新端点 200" "$HTTP_STATUS" "200"
check_eq "refresh 响应 enabled=true" "$(jq -r '.enabled' <<<"$RESP_BODY")" "true"
check_eq "refresh 响应 running=true" "$(jq -r '.running' <<<"$RESP_BODY")" "true"
check_eq "refresh 响应端口为配置端口" "$(jq -r '.port' <<<"$RESP_BODY")" "$GRPC_PORT"
check_eq "注册服务数为 1（demo.Greeter）" "$(jq -r '.serviceCount' <<<"$RESP_BODY")" "1"
check_eq "注册方法数为 7" "$(jq -r '.methodCount' <<<"$RESP_BODY")" "7"
call GET "/api/grpc-mock/status" ""
check_eq "status 端点 200" "$HTTP_STATUS" "200"
check_eq "status 列出 SayHello 方法" \
  "$(jq -r '[.services[] | select(.service=="demo.Greeter") | .methods[]] | index("SayHello") != null' <<<"$RESP_BODY")" "true"

echo "== gRPC 调用：文本与二进制响应 =="
grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/SayHello" "ping"
check_eq "SayHello gRPC 状态 OK(0)" "$(gfield '.grpcStatus')" "0"
check_eq "SayHello 返回文本响应体" "$(gfield '.payloadText')" "hello-grpc"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Binary" "ping"
check_eq "Binary gRPC 状态 OK(0)" "$(gfield '.grpcStatus')" "0"
check_eq "Binary 返回 base64 解码后的 4 字节" "$(gfield '.payloadBase64')" "AAECAw=="

echo "== 错误状态、优先级与方法过滤 =="
grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Fail" "ping"
check_eq "Fail 返回 grpc-status 5（NOT_FOUND）" "$(gfield '.grpcStatus')" "5"
check_eq "Fail 返回 grpc-message" "$(gfield '.grpcMessage')" "order not found"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Pick" "x"
check_eq "优先级高者胜出（high）" "$(gfield '.payloadText')" "high"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/GetOnly" "x"
check_eq "GET 规则不服务 gRPC（UNIMPLEMENTED 12）" "$(gfield '.grpcStatus')" "12"
check_contains "未命中给出 MOCK_GRPC_NO_RULE" "$(gfield '.grpcMessage')" "MOCK_GRPC_NO_RULE"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Disabled" "x"
check_eq "停用规则返回 UNIMPLEMENTED(12)" "$(gfield '.grpcStatus')" "12"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/BadB64" "x"
check_eq "非法 base64 返回 INTERNAL(13)" "$(gfield '.grpcStatus')" "13"
check_eq "非法 base64 原因码" "$(gfield '.grpcMessage')" "MOCK_GRPC_BAD_BASE64"

grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Nope" "x"
check_eq "未注册方法返回 UNIMPLEMENTED(12)" "$(gfield '.grpcStatus')" "12"

echo "== 守卫：项目 / 环境 / 生产环境 =="
grpc_call "-" "-" "/demo.Greeter/SayHello" "ping"
check_eq "缺 x-mock-project 返回 INVALID_ARGUMENT(3)" "$(gfield '.grpcStatus')" "3"
check_eq "缺项目头原因码" "$(gfield '.grpcMessage')" "MOCK_GRPC_PROJECT_REQUIRED"

grpc_call "NO-SUCH-PROJECT" "-" "/demo.Greeter/SayHello" "ping"
check_eq "未知项目返回 NOT_FOUND(5)" "$(gfield '.grpcStatus')" "5"
check_eq "未知项目原因码" "$(gfield '.grpcMessage')" "MOCK_PROJECT_NOT_FOUND"

grpc_call "$PROJECT_CODE" "no-such-env" "/demo.Greeter/SayHello" "ping"
check_eq "未知环境返回 NOT_FOUND(5)" "$(gfield '.grpcStatus')" "5"
check_eq "未知环境原因码" "$(gfield '.grpcMessage')" "MOCK_ENV_NOT_FOUND"

call POST "/api/projects/$PROJECT_ID/environments" "$(jq -nc '{
  code:"prodgrpc", name:"生产gRPC", production:true}')"
check_eq "生产环境创建成功" "$HTTP_STATUS" "201"
grpc_call "$PROJECT_CODE" "prodgrpc" "/demo.Greeter/SayHello" "ping"
check_eq "生产环境返回 PERMISSION_DENIED(7)" "$(gfield '.grpcStatus')" "7"
check_eq "生产环境原因码" "$(gfield '.grpcMessage')" "PRODUCTION_ENVIRONMENT"

echo "== 规则删除后刷新重建注册 =="
call DELETE "/api/http-rules/$PICK_LOW_ID" ""
call DELETE "/api/http-rules/$PICK_HIGH_ID" ""
call POST "/api/grpc-mock/refresh" ""
check_eq "删除 Pick 两条规则后方法数为 6" "$(jq -r '.methodCount' <<<"$RESP_BODY")" "6"
grpc_call "$PROJECT_CODE" "-" "/demo.Greeter/Pick" "x"
check_eq "已删除规则的方法返回 UNIMPLEMENTED(12)" "$(gfield '.grpcStatus')" "12"

echo "== 调用日志：GRPC 命中与未命中 =="
call GET "/api/projects/$PROJECT_ID/logs?type=GRPC&matched=true&size=100" ""
check_eq "命中日志查询成功" "$HTTP_STATUS" "200"
check_eq "命中日志含 grpc-sayhello 规则" \
  "$(jq -r '[.content[] | select(.ruleName=="grpc-sayhello")] | length > 0' <<<"$RESP_BODY")" "true"
check_eq "命中日志目标为 GRPC /demo.Greeter/SayHello" \
  "$(jq -r '[.content[] | select(.target=="GRPC /demo.Greeter/SayHello")] | length > 0' <<<"$RESP_BODY")" "true"
check_contains "命中日志摘要含回复字节数" "$RESP_BODY" "gRPC 回复 10 字节"

call GET "/api/projects/$PROJECT_ID/logs?type=GRPC&matched=false&size=100" ""
check_eq "未命中日志查询成功" "$HTTP_STATUS" "200"
check_eq "未命中日志原因 NO_RULE 且路径为 GetOnly" \
  "$(jq -r '[.content[] | select(.missReason=="NO_RULE" and .requestPath=="/demo.Greeter/GetOnly")] | length > 0' <<<"$RESP_BODY")" "true"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  if [[ -s "$TMP_DIR/probe.err" ]]; then
    echo "--- probe stderr ---"
    tail -20 "$TMP_DIR/probe.err"
  fi
  exit 1
fi
