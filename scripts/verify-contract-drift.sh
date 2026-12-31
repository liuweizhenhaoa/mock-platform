#!/usr/bin/env bash
# Isolated API gate for 契约漂移主动提示 (R35):
#   POST /api/projects/{id}/http-rules/contract/sync (multipart) saves a snapshot,
#   GET  /api/projects/{id}/http-rules/contract/status?environment=dev compares the snapshot
#   against current rules (missing / drift / extra / ok), without re-uploading the spec.
# Requirements: backend jar, java, curl, jq, node (free port). Optional: KEEP_TEMP=1.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0
FAIL=0

log() { printf '[contract-drift] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
check_eq() {
  local desc="$1" actual="$2" expected="$3"
  if [[ "$actual" == "$expected" ]]; then ok "$desc"; else bad "$desc (expected '$expected', got '$actual')"; fi
}
check_contains() {
  local desc="$1" text="$2" needle="$3"
  if [[ "$text" == *"$needle"* ]]; then ok "$desc"; else bad "$desc (missing '$needle' in ${text:0:200})"; fi
}

for tool in java curl jq node; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[contract-drift] FAIL: missing required tool: $tool" >&2; exit 1; }
done
[[ -f "$JAR" ]] || { echo "[contract-drift] FAIL: missing $JAR; run: mvn -DskipTests package" >&2; exit 1; }

free_port() {
  node -e '
    const net = require("net")
    const s = net.createServer()
    s.listen(0, "127.0.0.1", () => { const p = s.address().port; s.close(() => process.stdout.write(String(p))) })
  '
}
PORT=""
while true; do
  candidate="$(free_port)"
  case " $RESIDENT_PORTS " in *" $candidate "*) continue ;; esac
  PORT="$candidate"; break
done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-contract-drift-e2e.XXXXXX")"
BACKEND_PID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM
  if [[ -n "$BACKEND_PID" ]]; then kill "$BACKEND_PID" >/dev/null 2>&1 || true; wait "$BACKEND_PID" >/dev/null 2>&1 || true; fi
  if [[ "${KEEP_TEMP:-0}" == "1" ]]; then printf '[contract-drift] kept temporary directory: %s\n' "$TMP_DIR"; else rm -rf "$TMP_DIR"; fi
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE (db $TMP_DIR/mockdb)"
env -u SPRING_PROFILES_ACTIVE MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" --server.port="$PORT" --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" \
  >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!

ready=0
for _ in $(seq 1 240); do
  if curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"'; then ready=1; break; fi
  if ! kill -0 "$BACKEND_PID" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
if [[ "$ready" != "1" ]]; then tail -40 "$TMP_DIR/backend.log" >&2; echo "[contract-drift] FAIL: backend not ready" >&2; exit 1; fi

HTTP_STATUS=""
RESP_BODY=""
call() { # call <METHOD> <path> [body]
  local method="$1" path="$2" body="${3:-}"
  local out
  out="$(command curl -sS -X "$method" "$BASE$path" -H 'Content-Type: application/json' \
    ${body:+-d "$body"} -w $'\n%{http_code}')" || { HTTP_STATUS="000"; RESP_BODY=""; return; }
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

call POST "/api/projects" "$(jq -nc '{code:"DRIFTE2E",name:"契约漂移 E2E"}')"
PROJECT_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" "$(jq -nc '{code:"dev",name:"dev",production:false}')"
DEV_ID="$(jq -r '.id' <<<"$RESP_BODY")"
call POST "/api/projects/$PROJECT_ID/environments" "$(jq -nc '{code:"ops",name:"ops",production:false}')"
OPS_ID="$(jq -r '.id' <<<"$RESP_BODY")"

cat > "$TMP_DIR/openapi.json" <<'SPEC'
{"openapi":"3.0.3","info":{"title":"pets","version":"1.0"},"paths":{
  "/api/pets":{"get":{"responses":{"200":{"content":{"application/json":{"example":{"code":0,"data":[{"id":"p-1","name":"猫"}]}}}}}}},
  "/api/orders":{"post":{"responses":{"200":{"content":{"application/json":{"example":{"code":0,"data":{"orderId":"ORD-1"}}}}}}}}}
}
SPEC

status_of() { # status_of <envCode>
  local out
  out="$(command curl -sS "$BASE/api/projects/$PROJECT_ID/http-rules/contract/status?environment=$1" -w $'\n%{http_code}')"
  HTTP_STATUS="${out##*$'\n'}"
  RESP_BODY="${out%$'\n'*}"
}

echo "== 无快照环境 =="
status_of ops
check_eq "无快照环境返回 200" "$HTTP_STATUS" "200"
check_eq "hasSnapshot=false" "$(jq -r '.hasSnapshot' <<<"$RESP_BODY")" "false"
check_contains "提示先完成契约同步" "$(jq -r '.message' <<<"$RESP_BODY")" "契约快照"

echo "== 契约同步保存快照 =="
SYNC_HTTP="$(command curl -sS -o "$TMP_DIR/sync.json" -w '%{http_code}' \
  -X POST "$BASE/api/projects/$PROJECT_ID/http-rules/contract/sync" \
  -F "file=@$TMP_DIR/openapi.json;type=application/json" \
  -F "environmentId=$DEV_ID" -F "createMissing=true" -F "updateChanged=false" -F "disableExtra=false")"
check_eq "契约同步返回 200" "$SYNC_HTTP" "200"
check_eq "同步补齐 2 条规则" "$(jq -r '.summary.created' <"$TMP_DIR/sync.json")" "2"

echo "== 快照状态：全部一致 =="
status_of dev
check_eq "status 返回 200" "$HTTP_STATUS" "200"
check_eq "hasSnapshot=true" "$(jq -r '.hasSnapshot' <<<"$RESP_BODY")" "true"
check_eq "快照来源文档名" "$(jq -r '.snapshot.sourceName' <<<"$RESP_BODY")" "openapi.json"
check_eq "快照操作数 2" "$(jq -r '.snapshot.operationCount' <<<"$RESP_BODY")" "2"
check_eq "快照 checksum 非空" "$([[ -n "$(jq -r '.snapshot.checksum' <<<"$RESP_BODY")" ]] && echo yes || echo no)" "yes"
check_eq "契约操作数 2" "$(jq -r '.summary.contractOperations' <<<"$RESP_BODY")" "2"
check_eq "一致 2" "$(jq -r '.summary.ok' <<<"$RESP_BODY")" "2"
check_eq "缺失 0" "$(jq -r '.summary.missing' <<<"$RESP_BODY")" "0"
check_eq "不一致 0" "$(jq -r '.summary.drift' <<<"$RESP_BODY")" "0"
check_eq "文档外 0" "$(jq -r '.summary.extra' <<<"$RESP_BODY")" "0"
check_eq "clean=true" "$(jq -r '.summary.clean' <<<"$RESP_BODY")" "true"
check_eq "checkedAt 非空" "$([[ -n "$(jq -r '.checkedAt' <<<"$RESP_BODY")" ]] && echo yes || echo no)" "yes"

echo "== 制造漂移：改响应 / 删规则 / 加文档外 =="
PETS_ID="$(call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""; jq -r '.[] | select(.path == "/api/pets") | .id' <<<"$RESP_BODY")"
ORDERS_ID="$(call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""; jq -r '.[] | select(.path == "/api/orders") | .id' <<<"$RESP_BODY")"
call PUT "/api/http-rules/$PETS_ID" "$(jq -nc --argjson env "$DEV_ID" '{name:"宠物列表",path:"/api/pets",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"code\":0,\"data\":[{\"id\":\"p-9\",\"name\":\"狗\"}]}",priority:10,environmentId:$env,permanent:true}')"
check_eq "修改 /api/pets 响应成功" "$HTTP_STATUS" "200"
call DELETE "/api/http-rules/$ORDERS_ID" ""
check_eq "删除 /api/orders 规则成功" "$HTTP_STATUS" "200"
call POST "/api/projects/$PROJECT_ID/http-rules" "$(jq -nc --argjson env "$DEV_ID" '{name:"文档外规则",path:"/api/extra",method:"GET",statusCode:200,contentType:"application/json",responseBody:"{\"ok\":true}",priority:5,environmentId:$env,permanent:true}')"
check_eq "新增文档外规则成功" "$HTTP_STATUS" "201"

echo "== 快照状态：三类漂移 =="
status_of dev
check_eq "缺失 1" "$(jq -r '.summary.missing' <<<"$RESP_BODY")" "1"
check_eq "不一致 1" "$(jq -r '.summary.drift' <<<"$RESP_BODY")" "1"
check_eq "文档外 1" "$(jq -r '.summary.extra' <<<"$RESP_BODY")" "1"
check_eq "一致 0" "$(jq -r '.summary.ok' <<<"$RESP_BODY")" "0"
check_eq "clean=false" "$(jq -r '.summary.clean' <<<"$RESP_BODY")" "false"
check_eq "缺失行指向 /api/orders" "$(jq -r '.missing[0].path' <<<"$RESP_BODY")" "/api/orders"
check_eq "不一致行指向 /api/pets" "$(jq -r '.drift[0].path' <<<"$RESP_BODY")" "/api/pets"
check_eq "不一致行带规则 id" "$(jq -r '.drift[0].ruleId' <<<"$RESP_BODY")" "$PETS_ID"
check_eq "文档外行指向 /api/extra" "$(jq -r '.extra[0].path' <<<"$RESP_BODY")" "/api/extra"
check_contains "不一致行带原因说明" "$(jq -r '.drift[0].reason' <<<"$RESP_BODY")" "已存在相同身份规则"

echo "== 参数边界与只读 =="
status_of ""
check_eq "缺 environment 返回 400" "$HTTP_STATUS" "400"
status_of nope
check_eq "未知环境返回 404" "$HTTP_STATUS" "404"
call GET "/api/projects/$PROJECT_ID/http-rules?environment=dev" ""
check_eq "检查后规则仍是 2 条（只读）" "$(jq -r 'length' <<<"$RESP_BODY")" "2"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
