#!/usr/bin/env bash
# Captures the P2 audit screenshots against a throwaway H2 database and an
# isolated Vite preview port. Never touches the long-running 8081/5173 instances.
set -euo pipefail

ROOT="/Users/evans/code/ai/mock-platform"
JAR="$ROOT/backend/target/mock-platform-backend.jar"
PREVIEW="$ROOT/frontend/node_modules/.bin/vite"
OUT="$ROOT/frontend/evidence/style-refactor/p2"
TMP="$(mktemp -d /tmp/mp-p2.XXXXXX)"
BACKEND_PID=""
PREVIEW_PID=""
CHROME_PID=""

free_port() {
  node -e 'const n=require("net");const s=n.createServer();s.listen(0,"127.0.0.1",()=>{const p=s.address().port;s.close(()=>process.stdout.write(String(p)))})'
}
RESERVED="8000 8081 5173 8765"
pick() {
  local used="$1" p
  while true; do
    p="$(free_port)"
    case " $RESERVED $used " in *" $p "*) continue;; esac
    printf '%s' "$p"
    return
  done
}

BP="$(pick "")"
PP="$(pick "$BP")"
CP="$(pick "$BP $PP")"
BASE="http://127.0.0.1:$BP"
APP="http://127.0.0.1:$PP"

cleanup() {
  local code=$?
  [[ -n "$CHROME_PID" ]] && kill "$CHROME_PID" 2>/dev/null || true
  [[ -n "$PREVIEW_PID" ]] && kill "$PREVIEW_PID" 2>/dev/null || true
  [[ -n "$BACKEND_PID" ]] && kill "$BACKEND_PID" 2>/dev/null || true
  rm -rf "$TMP"
  exit "$code"
}
trap cleanup EXIT INT TERM

wait_url() {
  local url="$1" i=0
  while (( i < 240 )); do
    curl -fsS --max-time 2 "$url" >/dev/null 2>&1 && return 0
    i=$((i+1))
    sleep 0.5
  done
  return 1
}

json_field() {
  node -e 'let b="";process.stdin.on("data",c=>b+=c);process.stdin.on("end",()=>{const v=JSON.parse(b);const path=process.argv[1].split(".");let cur=v;for(const k of path){cur=cur?.[Array.isArray(cur)?Number(k):k]}process.stdout.write(cur==null?"":String(cur))})' "$1"
}

env -u SPRING_PROFILES_ACTIVE \
  MOCK_INSTANCE_ID=ui-p2-shots MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false \
  SERVER_ADDRESS=127.0.0.1 BACKEND_PORT="$BP" \
  java -jar "$JAR" --server.port="$BP" \
  --spring.datasource.url="jdbc:h2:file:$TMP/mockdb" \
  >"$TMP/backend.log" 2>&1 &
BACKEND_PID=$!
wait_url "$BASE/api/ready" || { tail -60 "$TMP/backend.log"; exit 1; }

PID="$(curl -fsS "$BASE/api/projects" | node -e '
let b="";process.stdin.on("data",c=>b+=c);process.stdin.on("end",()=>{
 const ps=JSON.parse(b); const demo=ps.find(p=>p.code==="DEMO"); process.stdout.write(String(demo?demo.id:""));})')"
ENV_JSON="$(curl -fsS "$BASE/api/projects/$PID/environments")"
ENV_CODE="$(printf '%s' "$ENV_JSON" | node -e '
let b="";process.stdin.on("data",c=>b+=c);process.stdin.on("end",()=>{
 const es=JSON.parse(b); const e=es.find(x=>x.isDefault)||es[0]; process.stdout.write(e.code);})')"
ENV_ID="$(printf '%s' "$ENV_JSON" | node -e '
let b="";process.stdin.on("data",c=>b+=c);process.stdin.on("end",()=>{
 const es=JSON.parse(b); const e=es.find(x=>x.isDefault)||es[0]; process.stdout.write(String(e.id));})')"
echo "DEMO project=$PID env=$ENV_CODE ($ENV_ID)"

# Seed cache entries so the page shows real rows instead of a bare empty state.
curl -fsS -X PUT "$BASE/api/projects/$PID/cache?environment=$ENV_CODE" \
  -H 'Content-Type: application/json' \
  -d '{"key":"user:1001:profile","value":"{\"id\":1001,\"name\":\"Alice\",\"tier\":\"gold\"}","ttlSeconds":0}' >/dev/null
curl -fsS -X PUT "$BASE/api/projects/$PID/cache?environment=$ENV_CODE" \
  -H 'Content-Type: application/json' \
  -d '{"key":"order:9001:status","value":"{\"orderId\":9001,\"status\":\"PAID\"}","ttlSeconds":3600}' >/dev/null
curl -fsS -X PUT "$BASE/api/projects/$PID/cache?environment=$ENV_CODE" \
  -H 'Content-Type: application/json' \
  -d '{"key":"feature:checkout:v2","value":"enabled","ttlSeconds":86400}' >/dev/null

# Seed MQ rules and messages on the demo topic.
TOPIC_ID="$(curl -fsS "$BASE/api/projects/$PID/mq/topics" | node -e '
let b="";process.stdin.on("data",c=>b+=c);process.stdin.on("end",()=>{
 const ts=JSON.parse(b); const t=ts.find(x=>x.name==="demo-topic")||ts[0]; process.stdout.write(String(t?t.id:""));})')"
if [[ -n "$TOPIC_ID" ]]; then
  curl -fsS -X POST "$BASE/api/mq/topics/$TOPIC_ID/rules" \
    -H 'Content-Type: application/json' \
    -d "{\"name\":\"下单事件自动回复\",\"matchType\":\"CONTAINS\",\"matchValue\":\"orderId\",\"replyBody\":\"{\\\"ack\\\":true,\\\"orderId\\\":\\\"1001\\\"}\",\"delayMs\":0,\"enabled\":true,\"permanent\":true,\"environmentId\":$ENV_ID}" >/dev/null
  curl -fsS -X POST "$BASE/api/mq/topics/$TOPIC_ID/rules" \
    -H 'Content-Type: application/json' \
    -d "{\"name\":\"退款事件延迟回复\",\"matchType\":\"REGEX\",\"matchValue\":\"refund.*\",\"replyBody\":\"{\\\"accepted\\\":true}\",\"delayMs\":1200,\"enabled\":false,\"permanent\":true,\"environmentId\":$ENV_ID}" >/dev/null
  curl -fsS -X POST "$BASE/api/mq/topics/$TOPIC_ID/publish?environment=$ENV_CODE" \
    -H 'Content-Type: application/json' \
    -d '{"content":"{\"orderId\":\"1001\",\"amount\":199.00}","headers":{"source":"checkout"}}' >/dev/null
  curl -fsS -X POST "$BASE/api/mq/topics/$TOPIC_ID/publish?environment=$ENV_CODE" \
    -H 'Content-Type: application/json' \
    -d '{"content":"{\"orderId\":\"1002\",\"amount\":58.00}","headers":{"source":"cart"}}' >/dev/null
  curl -fsS -X POST "$BASE/api/mq/topics/$TOPIC_ID/publish?environment=$ENV_CODE" \
    -H 'Content-Type: application/json' \
    -d '{"content":"{\"event\":\"refund.requested\",\"orderId\":\"1001\"}","headers":{"source":"aftersales"}}' >/dev/null
  echo "seeded MQ topic=$TOPIC_ID rules=2 messages=3"
fi

# Seed rule templates across both tabs.
curl -fsS -X POST "$BASE/api/projects/$PID/rule-templates" \
  -H 'Content-Type: application/json' \
  -d '{"name":"用户详情 GET","resourceType":"HTTP","payload":"{\"method\":\"GET\",\"path\":\"/api/users/{id}\",\"statusCode\":200,\"responseHeaders\":{\"Content-Type\":\"application/json\"},\"responseBody\":\"{\\\"id\\\":1}\"}"}' >/dev/null
curl -fsS -X POST "$BASE/api/projects/$PID/rule-templates" \
  -H 'Content-Type: application/json' \
  -d '{"name":"创建订单 POST","resourceType":"HTTP","payload":"{\"method\":\"POST\",\"path\":\"/api/orders\",\"statusCode\":201,\"responseHeaders\":{\"Content-Type\":\"application/json\"},\"responseBody\":\"{\\\"orderId\\\":9001}\"}"}' >/dev/null
curl -fsS -X POST "$BASE/api/projects/$PID/rule-templates" \
  -H 'Content-Type: application/json' \
  -d '{"name":"UserService#getUser 方法","resourceType":"METHOD","payload":"{\"className\":\"com.example.demo.UserService\",\"methodName\":\"getUser\",\"argMatchType\":\"CONTAINS\",\"argMatchValue\":\"1\",\"returnJson\":\"{\\\"id\\\":1}\"}"}' >/dev/null
echo "seeded templates=3"

# Seed matched and unmatched invocation logs through the real mock endpoint.
for path in "/api/users/1" "/api/search?keyword=mock" "/api/users/2" "/api/orders/9" "/api/search?keyword=other"; do
  curl -sS -o /dev/null "$BASE/mock/DEMO$path" || true
done

( cd "$ROOT/frontend" && exec env BACKEND_PORT="$BP" "$PREVIEW" preview --host 127.0.0.1 --port "$PP" --strictPort ) >"$TMP/preview.log" 2>&1 &
PREVIEW_PID=$!
wait_url "$APP/" || { cat "$TMP/preview.log"; exit 1; }

CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
"$CHROME" --headless=new --disable-gpu --no-first-run --no-default-browser-check \
  --remote-debugging-port="$CP" --user-data-dir="$TMP/chrome" about:blank \
  >"$TMP/chrome.log" 2>&1 &
CHROME_PID=$!
wait_url "http://127.0.0.1:$CP/json/version" || { cat "$TMP/chrome.log"; exit 1; }

UI_APP="$APP" UI_CDP="http://127.0.0.1:$CP" UI_PROJECT=DEMO UI_ENV="$ENV_CODE" \
  UI_OUT="$OUT" node "$OUT/capture.mjs"

ls -lh "$OUT"/*.png
