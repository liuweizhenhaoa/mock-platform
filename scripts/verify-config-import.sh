#!/usr/bin/env bash
# Isolated API gate for the 「mock.config.json 校验与导入向导」 platform-alignment source (R32).
#
# The wizard validates mock.config.json in the browser with the same rules as the SDK, then aligns
# it with GET /api/mock-client/config: paths (literal) + patterns (wildcard), platform on/off,
# production refusal, unknown target and live updates as rules change. This script pins the exact
# contract the alignment reads so a service change cannot silently break the wizard:
#   - literal enabled rules land in paths, wildcard rules land in patterns, sorted ascending;
#   - disabled rules and production environments never hand out paths;
#   - unknown project / unknown env return 200 + enabled=false + the shared message (no enumeration);
#   - adding / editing / disabling / deleting a rule is reflected on the next config read;
#   - empty environment answers enabled=true with empty paths/patterns (wizard "平台暂无路径").
#
# Requirements: backend jar, java, curl, jq, node (free port picker).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[config-import] %s\n' "$*"; }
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

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[config-import] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[config-import] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-config-import-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="CFG$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[config-import] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[config-import] FAIL: backend did not become ready" >&2
  exit 1
fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> <json-body-or-empty>
  local method="$1" path="$2" body="$3"
  local out
  out="$(command curl -sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' \
    ${body:+-d "$body"} -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

get_config() { # get_config <projectCode> [envCode]
  local project="$1" env="${2:-dev}"
  RESP_BODY="$(command curl -sS --get "$BASE/api/mock-client/config" \
    --data-urlencode "projectCode=$project" --data-urlencode "envCode=$env" -w $'\n%{http_code}')" || { RESP_BODY=""; HTTP_STATUS="000"; return; }
  HTTP_STATUS="${RESP_BODY##*$'\n'}"
  RESP_BODY="${RESP_BODY%$'\n'*}"
}

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"配置导入校验 E2E"}')"
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[config-import] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[config-import] FAIL: project id missing" >&2; exit 1; }

make_env() { # make_env <code> <production true|false> → prints id
  call POST "/api/projects/$PROJECT_ID/environments" \
    "$(jq -nc --arg code "$1" --argjson prod "$2" '{code:$code,name:$code,production:$prod}')"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[config-import] FAIL: env $1 HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
  jq -r '.id' <<<"$RESP_BODY"
}
DEV_ID="$(make_env dev false)"
EMPTY_ID="$(make_env empty false)"
PROD_ID="$(make_env prod true)"

make_rule() { # make_rule <name> <envId> <path> <enabled true|false> → prints id
  call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc \
    --arg name "$1" --argjson env "$2" --arg path "$3" --argjson on "$4" \
    '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
      responseBody:"{\"source\":\"mock\"}",environmentId:$env,permanent:true,enabled:$on}')"
  [[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[config-import] FAIL: rule $3 HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
  jq -r '.id' <<<"$RESP_BODY"
}

PAY_ID="$(make_rule "支付订单" "$DEV_ID" "/api/pay/orders" true)"
WILD_ID="$(make_rule "通配支付" "$DEV_ID" "/api/wild/**" true)"
OFF_ID="$(make_rule "停用规则" "$DEV_ID" "/api/off" false)"
OFF_WILD_ID="$(make_rule "停用通配" "$DEV_ID" "/api/off/**" false)"
PROD_ID_RULE="$(make_rule "生产遗留" "$PROD_ID" "/api/prod-only" true)"

echo "== 生效规则聚合：字面量进 paths、通配进 patterns =="
get_config "$PROJECT_CODE" dev
check_eq "dev 返回 200" "$HTTP_STATUS" "200"
check_eq "dev 平台开启 enabled=true" "$(jq -r '.enabled' <<<"$RESP_BODY")" "true"
check_eq "dev paths 只含生效的字面量规则" "$(jq -r '.paths | join(",")' <<<"$RESP_BODY")" "/api/pay/orders"
check_eq "dev patterns 只含生效的通配规则" "$(jq -r '.patterns | join(",")' <<<"$RESP_BODY")" "/api/wild/**"
check_eq "停用字面量规则不下发" "$(jq -r '[.paths[] | select(. == "/api/off")] | length' <<<"$RESP_BODY")" "0"
check_eq "停用通配规则不下发" "$(jq -r '[.patterns[] | select(. == "/api/off/**")] | length' <<<"$RESP_BODY")" "0"
check_eq "回显请求的 projectCode" "$(jq -r '.projectCode' <<<"$RESP_BODY")" "$PROJECT_CODE"
check_eq "回显请求的 envCode" "$(jq -r '.envCode' <<<"$RESP_BODY")" "dev"
check_eq "开启时 message 不出现" "$(jq -r '.message // ""' <<<"$RESP_BODY")" ""
check_eq "interfaces 列出两个生效接口" "$(jq -r '.interfaces | length' <<<"$RESP_BODY")" "2"
check_eq "interfaces 按路径可查到支付接口" "$(jq -r '[.interfaces[] | select(.path == "/api/pay/orders")] | length' <<<"$RESP_BODY")" "1"

echo "== 空环境：平台开启但没有路径（向导「平台暂无路径」） =="
get_config "$PROJECT_CODE" empty
check_eq "empty 返回 200" "$HTTP_STATUS" "200"
check_eq "空环境 enabled=true" "$(jq -r '.enabled' <<<"$RESP_BODY")" "true"
check_eq "空环境 paths 为空数组" "$(jq -r '.paths | length' <<<"$RESP_BODY")" "0"
check_eq "空环境 patterns 为空数组" "$(jq -r '.patterns | length' <<<"$RESP_BODY")" "0"
check_eq "空环境 interfaces 为空数组" "$(jq -r '.interfaces | length' <<<"$RESP_BODY")" "0"

echo "== 生产环境：永不下发路径 =="
get_config "$PROJECT_CODE" prod
check_eq "prod 返回 200" "$HTTP_STATUS" "200"
check_eq "生产环境 enabled=false" "$(jq -r '.enabled' <<<"$RESP_BODY")" "false"
check_contains "生产环境给出原因" "$(jq -r '.message' <<<"$RESP_BODY")" "生产环境"
check_eq "生产环境 paths 为空" "$(jq -r '(.paths // []) | length' <<<"$RESP_BODY")" "0"
check_eq "生产环境 patterns 为空" "$(jq -r '(.patterns // []) | length' <<<"$RESP_BODY")" "0"
check_eq "生产环境不泄露遗留规则" "$(jq -r 'tostring | contains("/api/prod-only") | tostring' <<<"$RESP_BODY")" "false"

echo "== 未知目标：统一回答，不枚举 =="
get_config "NO-SUCH-$PROJECT_CODE" dev
check_eq "未知项目仍返回 200" "$HTTP_STATUS" "200"
check_eq "未知项目 enabled=false" "$(jq -r '.enabled' <<<"$RESP_BODY")" "false"
UNKNOWN_PROJECT_MSG="$(jq -r '.message' <<<"$RESP_BODY")"
check_contains "未知项目给出统一说明" "$UNKNOWN_PROJECT_MSG" "不存在"
get_config "$PROJECT_CODE" nope
check_eq "未知环境仍返回 200" "$HTTP_STATUS" "200"
check_eq "未知环境 enabled=false" "$(jq -r '.enabled' <<<"$RESP_BODY")" "false"
check_eq "未知环境与未知项目同一套文案" "$(jq -r '.message' <<<"$RESP_BODY")" "$UNKNOWN_PROJECT_MSG"
check_eq "未知环境不泄露任何路径" "$(jq -r '(.paths // []) | length' <<<"$RESP_BODY")" "0"

echo "== 规则生命周期实时反映到平台答案 =="
USER_ID="$(make_rule "用户列表" "$DEV_ID" "/api/user/list" true)"
get_config "$PROJECT_CODE" dev
check_eq "新增字面量规则按升序并入 paths" "$(jq -r '.paths | join(",")' <<<"$RESP_BODY")" "/api/pay/orders,/api/user/list"

# 编辑：把路径改成 /api/user/v2 并保持启用
call PUT "/api/http-rules/$USER_ID" "$(jq -nc \
  --argjson env "$DEV_ID" '{name:"用户列表 v2",path:"/api/user/v2",method:"GET",statusCode:200,
    contentType:"application/json",responseBody:"{\"source\":\"mock\"}",environmentId:$env,permanent:true,enabled:true}')"
[[ "$HTTP_STATUS" == "200" ]] || { echo "[config-import] FAIL: update rule HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
get_config "$PROJECT_CODE" dev
check_eq "编辑路径后旧路径消失、新路径出现" "$(jq -r '.paths | join(",")' <<<"$RESP_BODY")" "/api/pay/orders,/api/user/v2"
check_eq "旧路径不再出现在平台答案" "$(jq -r 'tostring | contains("/api/user/list") | tostring' <<<"$RESP_BODY")" "false"

# 停用通配规则 → patterns 清空；再启用 → 恢复
call PUT "/api/http-rules/$WILD_ID" "$(jq -nc \
  --argjson env "$DEV_ID" '{name:"通配支付",path:"/api/wild/**",method:"GET",statusCode:200,
    contentType:"application/json",responseBody:"{\"source\":\"mock\"}",environmentId:$env,permanent:true,enabled:false}')"
[[ "$HTTP_STATUS" == "200" ]] || { echo "[config-import] FAIL: disable wildcard HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
get_config "$PROJECT_CODE" dev
check_eq "停用通配后 patterns 清空" "$(jq -r '.patterns | length' <<<"$RESP_BODY")" "0"
check_eq "停用通配不影响字面量 paths" "$(jq -r '.paths | length' <<<"$RESP_BODY")" "2"
call PUT "/api/http-rules/$WILD_ID" "$(jq -nc \
  --argjson env "$DEV_ID" '{name:"通配支付",path:"/api/wild/**",method:"GET",statusCode:200,
    contentType:"application/json",responseBody:"{\"source\":\"mock\"}",environmentId:$env,permanent:true,enabled:true}')"
[[ "$HTTP_STATUS" == "200" ]] || { echo "[config-import] FAIL: re-enable wildcard HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
get_config "$PROJECT_CODE" dev
check_eq "重新启用通配后 patterns 恢复" "$(jq -r '.patterns | join(",")' <<<"$RESP_BODY")" "/api/wild/**"

# 删除规则 → 平台答案不再包含；删除后 404 且不影响其他路径
call DELETE "/api/http-rules/$USER_ID" ""
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "204" ]] || { echo "[config-import] FAIL: delete rule HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
get_config "$PROJECT_CODE" dev
check_eq "删除规则后 paths 只剩支付接口" "$(jq -r '.paths | join(",")' <<<"$RESP_BODY")" "/api/pay/orders"
check_eq "删除规则后 patterns 仍保留通配" "$(jq -r '.patterns | join(",")' <<<"$RESP_BODY")" "/api/wild/**"

# 删除全部通配规则 → patterns 空数组而非缺字段，向导按空数组判断
call DELETE "/api/http-rules/$WILD_ID" ""
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "204" ]] || { echo "[config-import] FAIL: delete wildcard HTTP $HTTP_STATUS: $RESP_BODY" >&2; exit 1; }
get_config "$PROJECT_CODE" dev
check_eq "无通配规则时 patterns 是空数组" "$(jq -r '.patterns | type + ":" + (length | tostring)' <<<"$RESP_BODY")" "array:0"
check_eq "剩余路径仍被平台下发" "$(jq -r '.paths | join(",")' <<<"$RESP_BODY")" "/api/pay/orders"
check_eq "停用规则始终不在答案里" "$(jq -r 'tostring | contains("/api/off") | tostring' <<<"$RESP_BODY")" "false"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
