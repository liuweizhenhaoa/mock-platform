#!/usr/bin/env bash
# Isolated API gate for 自监控 (R36): GET /api/self-check is unauthenticated, read-only,
# reports per-check status (database / invocationLog / ruleVersions / recycleBin), counts
# last-hour traffic, and a real /mock hit + miss shows up in the counters.
# Requirements: backend jar, java, curl, jq, node (free port).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0; FAIL=0
log() { printf '[self-monitor] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
check_eq() { if [[ "$2" == "$3" ]]; then ok "$1"; else bad "$1 (expected '$3', got '$2')"; fi; }

for tool in java curl jq node; do command -v "$tool" >/dev/null 2>&1 || { echo "[self-monitor] FAIL: missing $tool" >&2; exit 1; }; done
[[ -f "$JAR" ]] || { echo "[self-monitor] FAIL: missing $JAR" >&2; exit 1; }

free_port() { node -e 'const net=require("net");const s=net.createServer();s.listen(0,"127.0.0.1",()=>{const p=s.address().port;s.close(()=>process.stdout.write(String(p)))})'; }
PORT=""; while true; do c="$(free_port)"; case " $RESIDENT_PORTS " in *" $c "*) continue ;; esac; PORT="$c"; break; done
BASE="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-self-monitor-e2e.XXXXXX")"; BACKEND_PID=""
cleanup() { local code=$?; trap - EXIT INT TERM; [[ -n "$BACKEND_PID" ]] && { kill "$BACKEND_PID" >/dev/null 2>&1||true; wait "$BACKEND_PID" >/dev/null 2>&1||true; }; [[ "${KEEP_TEMP:-0}" == "1" ]] && printf '[self-monitor] kept: %s\n' "$TMP_DIR" || rm -rf "$TMP_DIR"; exit "$code"; }
trap cleanup EXIT INT TERM

log "starting isolated backend on $BASE"
env -u SPRING_PROFILES_ACTIVE MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" --server.port="$PORT" --spring.datasource.url="jdbc:h2:file:$TMP_DIR/mockdb" >"$TMP_DIR/backend.log" 2>&1 &
BACKEND_PID=$!
ready=0
for _ in $(seq 1 240); do
  curl -fsS --max-time 2 "$BASE/api/ready" 2>/dev/null | grep -q '"status":"READY"' && { ready=1; break; }
  kill -0 "$BACKEND_PID" >/dev/null 2>&1 || break; sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/backend.log" >&2; echo "[self-monitor] FAIL: backend not ready" >&2; exit 1; }

self_check() { local out; out="$(command curl -sS "$BASE/api/self-check" -w $'\n%{http_code}')"; HTTP_STATUS="${out##*$'\n'}"; RESP_BODY="${out%$'\n'*}"; }

echo "== 基线自检 =="
self_check
check_eq "返回 200（免登录）" "$HTTP_STATUS" "200"
check_eq "整体 UP" "$(jq -r '.status' <<<"$RESP_BODY")" "UP"
check_eq "service 标识" "$(jq -r '.service' <<<"$RESP_BODY")" "mock-platform"
check_eq "checkedAt 非空" "$([[ -n "$(jq -r '.checkedAt' <<<"$RESP_BODY")" ]] && echo yes || echo no)" "yes"
for c in database invocationLog ruleVersions recycleBin; do
  check_eq "检查项 $c 状态 ok" "$(jq -r ".checks.$c.status" <<<"$RESP_BODY")" "ok"
done
check_eq "database 计数可读" "$([[ "$(jq -r '.checks.database.projects' <<<"$RESP_BODY")" =~ ^[0-9]+$ ]] && echo yes || echo no)" "yes"
BASELINE_LASTHOUR="$(jq -r '.checks.invocationLog.lastHour' <<<"$RESP_BODY")"
BASELINE_UNMATCHED="$(jq -r '.checks.invocationLog.lastHourUnmatched' <<<"$RESP_BODY")"

echo "== 制造命中与未命中流量 =="
curl -sS -X POST "$BASE/api/projects" -H 'Content-Type: application/json' -d '{"code":"SCE2E","name":"self check e2e"}' >/dev/null
call_env() { curl -sS -X POST "$BASE/api/projects/$(curl -sS "$BASE/api/projects" | jq -r '.[] | select(.code=="SCE2E") | .id')/environments" -H 'Content-Type: application/json' -d '{"code":"dev","name":"dev","production":false}'; }
ENV_ID="$(call_env | jq -r '.id')"
curl -sS -X POST "$BASE/api/projects/$(curl -sS "$BASE/api/projects" | jq -r '.[] | select(.code=="SCE2E") | .id')/http-rules" \
  -H 'Content-Type: application/json' -d "{\"name\":\"ping\",\"path\":\"/api/ping\",\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"pong\\\":true}\",\"priority\":10,\"environmentId\":$ENV_ID,\"permanent\":true}" >/dev/null
curl -sS "$BASE/mock/SCE2E/api/ping" -H 'X-Mock-Env: dev' >/dev/null
curl -sS "$BASE/mock/SCE2E/api/nothing-here" -H 'X-Mock-Env: dev' >/dev/null

echo "== 复查：最近 1 小时流量计数 =="
self_check
LASTHOUR="$(jq -r '.checks.invocationLog.lastHour' <<<"$RESP_BODY")"
UNMATCHED="$(jq -r '.checks.invocationLog.lastHourUnmatched' <<<"$RESP_BODY")"
check_eq "整体仍 UP" "$(jq -r '.status' <<<"$RESP_BODY")" "UP"
check_eq "lastHour 增加 ≥2" "$([[ $LASTHOUR -ge $((BASELINE_LASTHOUR + 2)) ]] && echo yes || echo no)" "yes"
check_eq "lastHourUnmatched 增加 ≥1" "$([[ $UNMATCHED -ge $((BASELINE_UNMATCHED + 1)) ]] && echo yes || echo no)" "yes"
check_eq "ruleVersions 计数可读" "$([[ "$(jq -r '.checks.ruleVersions.total' <<<"$RESP_BODY")" =~ ^[0-9]+$ ]] && echo yes || echo no)" "yes"

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" -ne 0 ]] && exit 1
