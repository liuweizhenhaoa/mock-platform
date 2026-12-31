#!/usr/bin/env bash
# Isolated wrapper for the backup/restore drill (R37):
# starts a throwaway SOURCE instance (auth disabled), seeds it with two sample projects,
# then runs scripts/backup-restore-drill.sh against it. The drill itself starts a second
# isolated restore target, so nothing ever touches resident 8081.
# Requirements: backend jar, java, curl, jq, node (free port).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0; FAIL=0
log() { printf '[backup-drill-gate] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }

for tool in java curl jq node; do command -v "$tool" >/dev/null 2>&1 || { echo "[backup-drill-gate] FAIL: missing $tool" >&2; exit 1; }; done
[[ -f "$JAR" ]] || { echo "[backup-drill-gate] FAIL: missing $JAR" >&2; exit 1; }

free_port() { node -e 'const net=require("net");const s=net.createServer();s.listen(0,"127.0.0.1",()=>{const p=s.address().port;s.close(()=>process.stdout.write(String(p)))})'; }
PORT=""; while true; do c="$(free_port)"; case " $RESIDENT_PORTS " in *" $c "*) continue ;; esac; PORT="$c"; break; done
SRC="http://127.0.0.1:$PORT"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-backup-drill-gate.XXXXXX")"
SRC_PID=""
cleanup() {
  local code=$?
  trap - EXIT INT TERM
  [[ -n "$SRC_PID" ]] && { kill "$SRC_PID" >/dev/null 2>&1||true; wait "$SRC_PID" >/dev/null 2>&1||true; }
  [[ "${KEEP_TEMP:-0}" == "1" ]] && printf '[backup-drill-gate] kept: %s\n' "$TMP_DIR" || rm -rf "$TMP_DIR"
  exit "$code"
}
trap cleanup EXIT INT TERM

log "starting isolated source on $SRC"
env -u SPRING_PROFILES_ACTIVE MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" --server.port="$PORT" --spring.datasource.url="jdbc:h2:file:$TMP_DIR/sourcedb" \
  >"$TMP_DIR/source-backend.log" 2>&1 &
SRC_PID=$!
ready=0
for _ in $(seq 1 240); do
  curl -fsS --max-time 2 "$SRC/api/ready" 2>/dev/null | grep -q '"status":"READY"' && { ready=1; break; }
  kill -0 "$SRC_PID" >/dev/null 2>&1 || break; sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/source-backend.log" >&2; echo "[backup-drill-gate] FAIL: source not ready" >&2; exit 1; }

# seed two sample projects (each: 9 rules + 1 scenario)
for i in 1 2; do
  HTTP="$(command curl -sS -o "$TMP_DIR/sample-$i.json" -w '%{http_code}' -X POST "$SRC/api/projects/sample")"
  [[ "$HTTP" == "201" || "$HTTP" == "200" ]] || { tail -20 "$TMP_DIR/sample-$i.json" >&2; echo "[backup-drill-gate] FAIL: sample seed $i HTTP $HTTP" >&2; exit 1; }
done
ok "源实例已种入 2 个示例项目"

log "running the drill against the isolated source"
DRILL_OUT="$TMP_DIR/drill.out"
BACKUP_DIR="$TMP_DIR/backups/drill-run" AUTH_DISABLED=1 BASE_URL="$SRC" \
  bash "$ROOT/scripts/backup-restore-drill.sh" > "$DRILL_OUT" 2>&1
DRILL_EXIT=$?
grep -E '^\s+\[(PASS|FAIL)\]|\[backup-drill\]' "$DRILL_OUT" | head -30
if [[ "$DRILL_EXIT" == "0" ]]; then
  ok "演练全流程通过（导出 → 校验 → 隔离恢复 → 一致性核对）"
  grep -q "规则数一致" "$DRILL_OUT" && ok "核对到源与恢复实例规则数一致"
  grep -q "SHA256SUMS" "$DRILL_OUT" && ok "存档目录含 SHA256SUMS 校验和"
else
  bad "演练失败（exit ${DRILL_EXIT}），详细输出：$DRILL_OUT"
  tail -20 "$DRILL_OUT"
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
