#!/usr/bin/env bash
# Isolated end-to-end verification for 规则责任人 + 过期提醒 (R31).
#
# Starts a temporary H2 backend on a random loopback port, seeds rules with different expiry
# windows (expired / +3h / +5d / +20d / permanent / disabled), then drives:
#   PUT /api/http-rules/{id}/owner  -> trim, clear, idempotent, 65-char 400, unknown rule 404
#   normal PUT update keeps owner; clone inherits owner (copy stays disabled, not reminded)
#   GET /api/projects/{id}/http-rules/expiry-reminders?environment=dev[&days=N]
#     -> default 7 days lists expired + due-soon rules sorted by expiresAt with state/hoursLeft,
#        owner resolution RULE -> ENVIRONMENT -> PROJECT and byOwner grouping
#     -> days=1 / days=30 window changes, days=0/91 400, missing environment 400, unknown env 404
#   reminders are read-only: no rule mutation and no new invocation logs.
#
# Requirements: backend jar, java, curl, jq, node (free port picker + ISO timestamps).
# Optional knobs: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[rule-owner] %s\n' "$*"; }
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
check_ne() {
  local desc="$1" actual="$2" unexpected="$3"
  if [[ "$actual" != "$unexpected" ]]; then ok "$desc"; else bad "$desc (unexpected '$unexpected')"; fi
}

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[rule-owner] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[rule-owner] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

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
iso_in() { # iso_in <hours-offset> → ISO-8601 UTC timestamp, negative means past
  OFFSET_HOURS="$1" node -e 'console.log(new Date(Date.now() + Number(process.env.OFFSET_HOURS) * 3600000).toISOString())'
}

PORT=""
while true; do
  candidate="$(free_port)"
  case " $RESIDENT_PORTS " in *" $candidate "*) continue ;; esac
  PORT="$candidate"; break
done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-rule-owner-e2e.XXXXXX")"
BACKEND_PID=""
PROJECT_CODE="OWN$(date +%H%M%S | tail -5)$$"

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then
    kill "$BACKEND_PID" >/dev/null 2>&1 || true
    wait "$BACKEND_PID" >/dev/null 2>&1 || true
  fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then
    printf '[rule-owner] kept temporary directory: %s\n' "$TMP_DIR"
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
  echo "[rule-owner] FAIL: backend did not become ready" >&2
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

call POST "/api/projects" "$(jq -nc --arg code "$PROJECT_CODE" '{code:$code,name:"规则责任人 E2E"}')"
if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
  echo "[rule-owner] FAIL: create project HTTP $HTTP_STATUS: $RESP_BODY" >&2
  exit 1
fi
PROJECT_ID="$(jq -r '.id // empty' <<<"$RESP_BODY")"
PROJECT_OWNER="$(jq -r '.owner // empty' <<<"$RESP_BODY")"
[[ -n "$PROJECT_ID" ]] || { echo "[rule-owner] FAIL: project id missing" >&2; exit 1; }
call POST "/api/projects/$PROJECT_ID/environments" '{"code":"dev","name":"dev","production":false}'
[[ "$HTTP_STATUS" == "200" || "$HTTP_STATUS" == "201" ]] || { echo "[rule-owner] FAIL: dev env" >&2; exit 1; }
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
DEV_OWNER="$(jq -r '.owner // empty' <<<"$RESP_BODY")"
check_ne "环境创建人作为环境责任人" "$DEV_OWNER" ""
log "fixture: project=$PROJECT_ID dev=$DEV_ID owner(project=$PROJECT_OWNER env=$DEV_OWNER)"

create_rule() { # create_rule <name> <path> <enabled true|false> <expiresAt ISO or empty=permanent> → prints id
  local name="$1" path="$2" enabled="$3" expires="$4"
  local payload
  if [[ -z "$expires" ]]; then
    payload="$(jq -nc --argjson env "$DEV_ID" --arg name "$name" --arg path "$path" \
      --argjson enabled "$enabled" '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
      responseBody:"{\"ok\":true}",priority:0,enabled:$enabled,environmentId:$env,permanent:true}')"
  else
    payload="$(jq -nc --argjson env "$DEV_ID" --arg name "$name" --arg path "$path" \
      --argjson enabled "$enabled" --arg expires "$expires" '{name:$name,path:$path,method:"GET",statusCode:200,
      contentType:"application/json",responseBody:"{\"ok\":true}",priority:0,enabled:$enabled,
      environmentId:$env,expiresAt:$expires,permanent:false}')"
  fi
  call POST "/api/projects/$PROJECT_ID/http-rules" "$payload"
  if [[ "$HTTP_STATUS" != "200" && "$HTTP_STATUS" != "201" ]]; then
    echo "[rule-owner] FAIL: create rule HTTP $HTTP_STATUS: $RESP_BODY" >&2
    exit 1
  fi
  jq -r '.id' <<<"$RESP_BODY"
}
update_rule_payload() { # update_rule_payload <name> <path> <enabled> <expiresAt ISO or empty=keep permanent>
  local name="$1" path="$2" enabled="$3" expires="$4"
  if [[ -z "$expires" ]]; then
    jq -nc --argjson env "$DEV_ID" --arg name "$name" --arg path "$path" --argjson enabled "$enabled" \
      '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
       responseBody:"{\"ok\":true}",priority:0,enabled:$enabled,environmentId:$env,permanent:true}'
  else
    jq -nc --argjson env "$DEV_ID" --arg name "$name" --arg path "$path" --argjson enabled "$enabled" \
      --arg expires "$expires" '{name:$name,path:$path,method:"GET",statusCode:200,contentType:"application/json",
       responseBody:"{\"ok\":true}",priority:0,enabled:$enabled,environmentId:$env,expiresAt:$expires,permanent:false}'
  fi
}

EXPIRED_ID="$(create_rule "已过期规则" "/expired" true "$(iso_in -2)")"
SOON_ID="$(create_rule "三小时后过期" "/soon" true "$(iso_in 3)")"
MID_ID="$(create_rule "五天后过期" "/mid" true "$(iso_in 120)")"
FAR_ID="$(create_rule "二十天后过期" "/far" true "$(iso_in 480)")"
PERMANENT_ID="$(create_rule "永久规则" "/permanent" true "")"
DISABLED_ID="$(create_rule "停用的将过期规则" "/disabled" false "$(iso_in 1)")"
log "rules: expired=$EXPIRED_ID soon=$SOON_ID mid=$MID_ID far=$FAR_ID permanent=$PERMANENT_ID disabled=$DISABLED_ID"

echo "== 设置责任人：裁剪空白 / 幂等 / 清除 / 超长 400 / 未知规则 404 =="
call PUT "/api/http-rules/$SOON_ID/owner" '{"owner":"  alice  "}'
check_eq "设置责任人返回 200" "$HTTP_STATUS" "200"
check_eq "责任人裁剪首尾空白" "$(jq -r '.owner' <<<"$RESP_BODY")" "alice"
check_eq "规则 id 回显" "$(jq -r '.id' <<<"$RESP_BODY")" "$SOON_ID"
call PUT "/api/http-rules/$SOON_ID/owner" '{"owner":"alice"}'
check_eq "重复设置同一责任人仍 200" "$HTTP_STATUS" "200"
check_eq "重复设置值不变" "$(jq -r '.owner' <<<"$RESP_BODY")" "alice"
call PUT "/api/http-rules/$FAR_ID/owner" '{"owner":"bob"}'
check_eq "第二条规则责任人 bob" "$(jq -r '.owner' <<<"$RESP_BODY")" "bob"
call PUT "/api/http-rules/$MID_ID/owner" '{"owner":"  "}'
check_eq "空白责任人清除返回 200" "$HTTP_STATUS" "200"
check_eq "空白责任人归一化为 null（字段缺省）" "$(jq -r 'if .owner == null then "null" else .owner end' <<<"$RESP_BODY")" "null"
call PUT "/api/http-rules/$MID_ID/owner" '{"owner":"carol"}'
check_eq "清除后可重新设置责任人" "$(jq -r '.owner' <<<"$RESP_BODY")" "carol"
call PUT "/api/http-rules/$MID_ID/owner" '{"owner":""}'
check_eq "空串清除责任人" "$(jq -r 'if .owner == null then "null" else .owner end' <<<"$RESP_BODY")" "null"
LONG_OWNER="$(printf 'x%.0s' $(seq 1 65))"
call PUT "/api/http-rules/$SOON_ID/owner" "$(jq -nc --arg owner "$LONG_OWNER" '{owner:$owner}')"
check_eq "65 字符责任人返回 400" "$HTTP_STATUS" "400"
call PUT "/api/http-rules/999999/owner" '{"owner":"alice"}'
check_eq "未知规则设置责任人 404" "$HTTP_STATUS" "404"

echo "== 更新保留责任人 / 克隆继承责任人 =="
call PUT "/api/http-rules/$SOON_ID" "$(update_rule_payload "三小时后过期（改名）" "/soon" true "$(iso_in 3)")"
check_eq "普通更新返回 200" "$HTTP_STATUS" "200"
check_eq "普通更新保留责任人 alice" "$(jq -r '.owner' <<<"$RESP_BODY")" "alice"
check_eq "普通更新改名为新名称" "$(jq -r '.name' <<<"$RESP_BODY")" "三小时后过期（改名）"
call POST "/api/http-rules/$SOON_ID/clone" '{}'
check_eq "克隆返回 201" "$HTTP_STATUS" "201"
check_eq "克隆继承责任人 alice" "$(jq -r '.owner' <<<"$RESP_BODY")" "alice"
check_eq "克隆默认停用" "$(jq -r '.enabled' <<<"$RESP_BODY")" "false"
call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""
check_eq "规则列表带出责任人（alice 两条：原规则 + 克隆）" "$(jq -r '[.[] | select(.owner == "alice")] | length' <<<"$RESP_BODY")" "2"

echo "== 过期提醒（默认 7 天）：已过期 + 3 小时 + 5 天，按到期时间升序 =="
LOGS_BEFORE="$(curl -sS "$BASE/api/projects/$PROJECT_ID/logs?size=1" | jq -r '.totalElements // .page.totalElements // 0')"
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=dev" ""
check_eq "过期提醒返回 200" "$HTTP_STATUS" "200"
check_eq "默认窗口 7 天" "$(jq -r '.windowDays' <<<"$RESP_BODY")" "7"
check_eq "默认窗口共 3 条" "$(jq -r '.summary.total' <<<"$RESP_BODY")" "3"
check_eq "其中已过期 1 条" "$(jq -r '.summary.expired' <<<"$RESP_BODY")" "1"
check_eq "其中即将到期 2 条" "$(jq -r '.summary.upcoming' <<<"$RESP_BODY")" "2"
check_eq "无未指定责任人" "$(jq -r '.summary.withoutOwner' <<<"$RESP_BODY")" "0"
check_eq "items 共 3 条" "$(jq -r '.items | length' <<<"$RESP_BODY")" "3"
check_eq "最紧急的是已过期规则" "$(jq -r '.items[0].ruleId' <<<"$RESP_BODY")" "$EXPIRED_ID"
check_eq "已过期规则 state=EXPIRED" "$(jq -r '.items[0].state' <<<"$RESP_BODY")" "EXPIRED"
check_eq "已过期规则 hoursLeft 为负" "$(jq -r '.items[0].hoursLeft < 0' <<<"$RESP_BODY")" "true"
check_eq "无显式责任人回退到环境责任人" "$(jq -r '.items[0].owner' <<<"$RESP_BODY")" "$DEV_OWNER"
check_eq "回退来源 ownerSource=ENVIRONMENT" "$(jq -r '.items[0].ownerSource' <<<"$RESP_BODY")" "ENVIRONMENT"
check_eq "第二条是 3 小时后过期的规则" "$(jq -r '.items[1].ruleId' <<<"$RESP_BODY")" "$SOON_ID"
check_eq "第二条取更新后的名称" "$(jq -r '.items[1].ruleName' <<<"$RESP_BODY")" "三小时后过期（改名）"
check_eq "第二条 state=UPCOMING" "$(jq -r '.items[1].state' <<<"$RESP_BODY")" "UPCOMING"
check_eq "第二条责任人 alice" "$(jq -r '.items[1].owner' <<<"$RESP_BODY")" "alice"
check_eq "第二条来源 ownerSource=RULE" "$(jq -r '.items[1].ownerSource' <<<"$RESP_BODY")" "RULE"
check_eq "第二条路径回显" "$(jq -r '.items[1].path' <<<"$RESP_BODY")" "/soon"
check_eq "第二条 hoursLeft 在 2-3 小时之间" "$(jq -r '.items[1].hoursLeft >= 2 and .items[1].hoursLeft <= 3' <<<"$RESP_BODY")" "true"
check_eq "第三条是 5 天后过期（清空责任人后回退环境）" "$(jq -r '.items[2].ruleId' <<<"$RESP_BODY")" "$MID_ID"
check_eq "第三条回退环境责任人" "$(jq -r '.items[2].ownerSource' <<<"$RESP_BODY")" "ENVIRONMENT"
check_eq "永久规则不在提醒里" "$(jq -r '[.items[] | select(.ruleId == '"$PERMANENT_ID"')] | length' <<<"$RESP_BODY")" "0"
check_eq "停用规则不在提醒里" "$(jq -r '[.items[] | select(.ruleId == '"$DISABLED_ID"')] | length' <<<"$RESP_BODY")" "0"
check_eq "停用克隆体不在提醒里" "$(jq -r '[.items[] | select(.path == "/soon" and .enabled == false)] | length' <<<"$RESP_BODY")" "0"
check_eq "按责任人分组：环境责任人组 2 条排前" "$(jq -r '.byOwner[0].owner + ":" + (.byOwner[0].total | tostring)' <<<"$RESP_BODY")" "$DEV_OWNER:2"
check_eq "环境责任人组来源 ENVIRONMENT" "$(jq -r '.byOwner[0].ownerSource' <<<"$RESP_BODY")" "ENVIRONMENT"
check_eq "alice 组 1 条" "$(jq -r '.byOwner[1].owner + ":" + (.byOwner[1].total | tostring)' <<<"$RESP_BODY")" "alice:1"
check_eq "alice 组规则 id" "$(jq -r '.byOwner[1].ruleIds[0]' <<<"$RESP_BODY")" "$SOON_ID"

echo "== 窗口天数：1 天 / 30 天 =="
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=dev&days=1" ""
check_eq "1 天窗口回显 windowDays=1" "$(jq -r '.windowDays' <<<"$RESP_BODY")" "1"
check_eq "1 天窗口共 2 条（不含 5 天后）" "$(jq -r '.summary.total' <<<"$RESP_BODY")" "2"
check_eq "1 天窗口不含 5 天后规则" "$(jq -r '[.items[] | select(.ruleId == '"$MID_ID"')] | length' <<<"$RESP_BODY")" "0"
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=dev&days=30" ""
check_eq "30 天窗口共 4 条" "$(jq -r '.summary.total' <<<"$RESP_BODY")" "4"
check_eq "30 天窗口纳入 20 天后规则" "$(jq -r '.items[3].ruleId' <<<"$RESP_BODY")" "$FAR_ID"
check_eq "20 天后规则责任人 bob" "$(jq -r '.items[3].owner' <<<"$RESP_BODY")" "bob"
check_eq "bob 分组来源 RULE" "$(jq -r '.byOwner[] | select(.owner == "bob") | .ownerSource' <<<"$RESP_BODY")" "RULE"

echo "== 参数与只读校验 =="
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=dev&days=0" ""
check_eq "days=0 返回 400" "$HTTP_STATUS" "400"
check_contains "days=0 提示范围" "$(jq -r '.message' <<<"$RESP_BODY")" "1 到 90"
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=dev&days=91" ""
check_eq "days=91 返回 400" "$HTTP_STATUS" "400"
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders" ""
check_eq "缺少 environment 返回 400" "$HTTP_STATUS" "400"
call GET "/api/projects/$PROJECT_ID/http-rules/expiry-reminders?environment=nope" ""
check_eq "未知环境返回 404" "$HTTP_STATUS" "404"
call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""
check_eq "提醒查询后责任人保持不变（alice 仍在）" "$(jq -r '[.[] | select(.owner == "alice")] | length' <<<"$RESP_BODY")" "2"
LOGS_AFTER="$(curl -sS "$BASE/api/projects/$PROJECT_ID/logs?size=1" | jq -r '.totalElements // .page.totalElements // 0')"
check_eq "过期提醒查询只读：调用日志总数不变" "$LOGS_AFTER" "$LOGS_BEFORE"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then
  exit 1
fi
