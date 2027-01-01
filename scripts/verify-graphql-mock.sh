#!/usr/bin/env bash
# Isolated end-to-end verification for GraphQL mock (R41).
#
# Starts a temporary H2 backend on a random loopback port, creates /graphql rules with the new
# GRAPHQL_OPERATION match condition, then drives real /mock traffic: POST body operationName
# precedence, named/anonymous query-text parsing, GET query params, notExists on non-GraphQL
# payloads, CONDITIONS_MISMATCH diagnostics with the parsed operation name, and save-time
# validation (unknown source rejected, field-less GraphQL condition accepted). It never contacts
# or restarts the resident 8081 / 5173 services and always removes its temp directory.
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[graphql-e2e] %s\n' "$*"; }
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
  command -v "$tool" >/dev/null 2>&1 || { echo "[graphql-e2e] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[graphql-e2e] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-graphql-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="GQL$(date +%H%M%S)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[graphql-e2e] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[graphql-e2e] FAIL: backend did not become ready" >&2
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

mock_call() { # mock_call <METHOD> <path> [body]
  local method="$1" path="$2" body="${3:-}"
  local -a args=(-sS -w $'\n%{http_code}' -H "X-Mock-Env: default")
  if [[ -n "$body" ]]; then
    args+=(-H 'Content-Type: application/json' -d "$body")
  fi
  local out
  out="$(command curl "${args[@]}" -X "$method" "$BASE/mock/$PROJECT_CODE$path")" || true
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"GraphQL mock E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[graphql-e2e] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"

echo "== 建规则：GraphQL 操作条件（含保存校验） =="
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-create", path:"/graphql", method:"POST", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"CreateOrder\"}",
  matchConditions:[{source:"GRAPHQL_OPERATION", field:null, operator:"equals", value:"CreateOrder"}]}')"
check_eq "无字段的 GraphQL equals 规则创建成功" "$HTTP_STATUS" "201"
CREATE_ID="$(jq -r '.id' <<<"$RESP_BODY")"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-orders", path:"/graphql", method:"POST", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"Orders\"}",
  matchConditions:[{source:"GRAPHQL_OPERATION", operator:"equals", value:"Orders"}]}')"
check_eq "命名查询规则创建成功" "$HTTP_STATUS" "201"
ORDERS_ID="$(jq -r '.id' <<<"$RESP_BODY")"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-anon", path:"/graphql", method:"POST", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"anonymous\"}",
  matchConditions:[{source:"GRAPHQL_OPERATION", operator:"equals", value:""}]}')"
check_eq "匿名操作（空名）规则创建成功" "$HTTP_STATUS" "201"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-notgraphql", path:"/graphql", method:"POST", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"not-graphql\"}",
  matchConditions:[{source:"GRAPHQL_OPERATION", operator:"notExists"}]}')"
check_eq "notExists 非 GraphQL 规则创建成功" "$HTTP_STATUS" "201"
NOTGQL_ID="$(jq -r '.id' <<<"$RESP_BODY")"

call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-bad", path:"/graphql", method:"POST", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"x\"}",
  matchConditions:[{source:"GQL", operator:"equals", value:"X"}]}')"
check_eq "未知来源 GQL 保存被拒" "$HTTP_STATUS" "400"

echo "== POST /mock：操作名选规则 =="
mock_call POST "/graphql" '{"operationName":"CreateOrder","query":"query Orders { orders { id } }"}'
check_eq "operationName 字段优先命中 CreateOrder 规则" "$HTTP_STATUS" "200"
check_eq "命中规则 id" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "CreateOrder"

mock_call POST "/graphql" '{"query":"mutation CreateOrder($input: OrderInput) { create }"}'
check_eq "无 operationName 时解析 query 文本" "$HTTP_STATUS" "200"
check_eq "mutation CreateOrder 命中" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "CreateOrder"

mock_call POST "/graphql" '{"query":"query Orders { orders { id } }"}'
check_eq "query Orders 命中" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "Orders"

mock_call POST "/graphql" '{"query":"{ orders { id } }"}'
check_eq "匿名操作命中空名规则" "$HTTP_STATUS" "200"
check_eq "匿名返回 anonymous" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "anonymous"

echo "== 非 GraphQL 请求：notExists 命中 =="
mock_call POST "/graphql" '{"amount":1}'
check_eq "非 GraphQL JSON 命中 notExists" "$HTTP_STATUS" "200"
check_eq "返回 not-graphql" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "not-graphql"

mock_call POST "/graphql" 'plain text'
check_eq "非 JSON 体判为非 GraphQL" "$HTTP_STATUS" "200"
check_eq "仍返回 not-graphql" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "not-graphql"

echo "== GET /mock：查询参数解析 =="
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc '{
  name:"gql-get", path:"/graphql", method:"GET", statusCode:200,
  contentType:"application/json", responseBody:"{\"op\":\"get-orders\"}",
  matchConditions:[{source:"GRAPHQL_OPERATION", operator:"equals", value:"Orders"}]}')"
check_eq "GET GraphQL 规则创建成功" "$HTTP_STATUS" "201"
mock_call GET "/graphql?operationName=Orders"
check_eq "GET operationName 参数命中" "$HTTP_STATUS" "200"
check_eq "GET 返回 orders 规则响应" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "get-orders"

mock_call GET "/graphql?query=query%20Orders%20%7B%20orders%20%7D"
check_eq "GET query 文本参数解析命名操作" "$HTTP_STATUS" "200"
check_eq "GET query 文本命中" "$(jq -r '.op // empty' <<<"$RESP_BODY")" "get-orders"

echo "== 未命中诊断 =="
mock_call POST "/graphql" '{"query":"mutation CancelOrder { cancel }"}'
check_eq "不满足操作条件返回 404" "$HTTP_STATUS" "404"
check_eq "未命中原因 CONDITIONS_MISMATCH" "$(jq -r '.missReason // empty' <<<"$RESP_BODY")" "CONDITIONS_MISMATCH"
check_contains "诊断给出解析出的操作名" "$RESP_BODY" "CancelOrder"
check_contains "最接近候选是 gql-create 规则" "$RESP_BODY" "gql-create"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
