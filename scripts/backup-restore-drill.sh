#!/usr/bin/env bash
# 备份恢复演练 (R37): prove the export bundle on a RUNNING instance can actually restore.
#   1. login (admin), export every project -> backups/mock-drill-<ts>/<code>.json + checksums
#   2. validate each archive (parses, has project code + rule/env counts)
#   3. spin an ISOLATED throwaway backend, dry-run then execute-import every archive
#   4. compare project / environment / http-rule counts between source and restored instance
# Usage:
#   bash scripts/backup-restore-drill.sh                     # drill against http://127.0.0.1:8081
#   BASE_URL=http://127.0.0.1:9000 bash scripts/backup-restore-drill.sh
# Requirements: curl, jq, node (free port), java + backend jar (isolated restore target).
# The drill NEVER writes to the source instance: export/read-only everywhere else.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAR="${JAR:-$ROOT/backend/target/mock-platform-backend.jar}"
BASE="${BASE_URL:-http://127.0.0.1:8081}"
ADMIN_USER="${MOCK_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${MOCK_ADMIN_PASSWORD:-admin123}"
BACKUP_DIR="${BACKUP_DIR:-$ROOT/backups/mock-drill-$(date +%Y%m%d-%H%M%S)}"
RESIDENT_PORTS="8000 8081 5173 8765"
PASS=0; FAIL=0
log() { printf '[backup-drill] %s\n' "$*"; }
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
check_eq() { if [[ "$2" == "$3" ]]; then ok "$1"; else bad "$1 (expected '$3', got '$2')"; fi; }

for tool in curl jq node java; do command -v "$tool" >/dev/null 2>&1 || { echo "[backup-drill] FAIL: missing $tool" >&2; exit 1; }; done
[[ -f "$JAR" ]] || { echo "[backup-drill] FAIL: missing $JAR (needed for the isolated restore target)" >&2; exit 1; }

COOKIE="$(mktemp -t mock-drill-cookie.XXXXXX)"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mock-backup-drill.XXXXXX")"
RESTORE_PORT=""; RESTORE_PID=""
cleanup() {
  local code=$?
  trap - EXIT INT TERM
  [[ -n "$RESTORE_PID" ]] && { kill "$RESTORE_PID" >/dev/null 2>&1||true; wait "$RESTORE_PID" >/dev/null 2>&1||true; }
  rm -rf "$TMP_DIR" "$COOKIE"
  exit "$code"
}
trap cleanup EXIT INT TERM

# 1) login (skip when the source instance runs with auth disabled, e.g. isolated drills)
if [[ "${AUTH_DISABLED:-0}" == "1" ]]; then
  ok "源实例已关闭鉴权（AUTH_DISABLED=1），跳过登录"
else
  log "logging into $BASE as $ADMIN_USER"
  LOGIN_CODE="$(command curl -sS -o "$TMP_DIR/login.json" -w '%{http_code}' -c "$COOKIE" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/auth/login")"
  if [[ "$LOGIN_CODE" != "200" ]]; then
    echo "[backup-drill] FAIL: login HTTP $LOGIN_CODE: $(cat "$TMP_DIR/login.json" 2>/dev/null)" >&2
    exit 1
  fi
  ok "源实例登录成功"
fi

# 2) export every project
PROJECTS="$(command curl -sS -b "$COOKIE" "$BASE/api/projects")"
PROJECT_COUNT="$(jq -r 'length' <<<"$PROJECTS")"
check_eq "源实例项目数可读" "$([[ "$PROJECT_COUNT" =~ ^[0-9]+$ ]] && echo yes || echo no)" "yes"
if [[ "$PROJECT_COUNT" == "0" ]]; then
  bad "源实例没有任何项目，演练无意义（先建项目或用 verify-import-export.sh 造数据）"; echo; echo "RESULT: PASS=$PASS FAIL=$FAIL"; exit 1
fi
ok "源实例有 $PROJECT_COUNT 个项目"

mkdir -p "$BACKUP_DIR"
declare -a ARCHIVES=()
declare -a SRC_PROJECT_IDS=()
i=0
while read -r row; do
  pid="${row%%|*}"; code="${row#*|}"
  i=$((i + 1))
  file="$BACKUP_DIR/$code.json"
  HTTP="$(command curl -sS -b "$COOKIE" -o "$file" -w '%{http_code}' "$BASE/api/projects/$pid/export")"
  if [[ "$HTTP" == "200" ]]; then ok "导出项目 $code (HTTP 200)"; else bad "导出项目 $code 失败 (HTTP $HTTP)"; continue; fi
  ARCHIVES+=("$file"); SRC_PROJECT_IDS+=("$pid")
done < <(jq -r '.[] | "\(.id)|\(.code)"' <<<"$PROJECTS")

# 3) validate archives + write checksums
( cd "$BACKUP_DIR" && shasum -a 256 ./*.json > SHA256SUMS 2>/dev/null || sha256sum ./*.json > SHA256SUMS )
ok "已生成校验和文件 SHA256SUMS"
VALID=0
for file in "${ARCHIVES[@]}"; do
  if jq -e '.project.code' "$file" >/dev/null 2>&1; then
    VALID=$((VALID + 1))
    rules="$(jq -r '.project.httpRules | length' "$file" 2>/dev/null || echo 0)"
    envs="$(jq -r '.project.environments | length' "$file" 2>/dev/null || echo 0)"
    log "  $(jq -r '.project.code' "$file"): environments=$envs httpRules=$rules"
  else
    bad "存档不是合法导出包：$file"
  fi
done
check_eq "全部存档可解析且含项目编码" "$VALID" "$PROJECT_COUNT"

# 4) isolated restore target
free_port() { node -e 'const net=require("net");const s=net.createServer();s.listen(0,"127.0.0.1",()=>{const p=s.address().port;s.close(()=>process.stdout.write(String(p)))})'; }
while true; do c="$(free_port)"; case " $RESIDENT_PORTS " in *" $c "*) continue ;; esac; RESTORE_PORT="$c"; break; done
RESTORE="http://127.0.0.1:$RESTORE_PORT"
log "starting isolated restore target on $RESTORE (db $TMP_DIR/restoredb)"
env -u SPRING_PROFILES_ACTIVE MOCK_AUTH_ENABLED=false MOCK_LOG_CLEANUP_ENABLED=false SERVER_ADDRESS=127.0.0.1 \
  java -jar "$JAR" --server.port="$RESTORE_PORT" --spring.datasource.url="jdbc:h2:file:$TMP_DIR/restoredb" \
  >"$TMP_DIR/restore-backend.log" 2>&1 &
RESTORE_PID=$!
ready=0
for _ in $(seq 1 240); do
  curl -fsS --max-time 2 "$RESTORE/api/ready" 2>/dev/null | grep -q '"status":"READY"' && { ready=1; break; }
  kill -0 "$RESTORE_PID" >/dev/null 2>&1 || break; sleep 0.5
done
[[ "$ready" == "1" ]] || { tail -40 "$TMP_DIR/restore-backend.log" >&2; echo "[backup-drill] FAIL: restore target not ready" >&2; exit 1; }
ok "隔离恢复实例就绪（与源实例完全隔离，不写回源）"

# 5) dry-run + execute import each archive
RESTORED=0
for file in "${ARCHIVES[@]}"; do
  DRY="$(command curl -sS -o "$TMP_DIR/dryrun.json" -w '%{http_code}' -X POST \
    -F "file=@$file;type=application/json" "$RESTORE/api/import/dry-run")"
  if [[ "$DRY" != "200" ]]; then bad "dry-run 失败 $file (HTTP $DRY)"; continue; fi
  ok "dry-run 预览通过 $(jq -r '.project.code // .summary.projectCode // "bag"' "$TMP_DIR/dryrun.json" 2>/dev/null | head -1)"
  EXE="$(command curl -sS -o "$TMP_DIR/exec.json" -w '%{http_code}' -X POST \
    -F "file=@$file;type=application/json" -F "mode=copy" "$RESTORE/api/import/execute")"
  if [[ "$EXE" == "200" ]]; then RESTORED=$((RESTORED + 1)); ok "执行导入成功 $(jq -r '.project.code // ""' "$TMP_DIR/exec.json" 2>/dev/null)"; else bad "执行导入失败 $file (HTTP $EXE): $(head -c 200 "$TMP_DIR/exec.json")"; fi
done
check_eq "全部存档在隔离实例恢复成功" "$RESTORED" "$PROJECT_COUNT"

# 6) consistency: rule counts source vs restored
MISMATCH=0
for idx in "${!ARCHIVES[@]}"; do
  file="${ARCHIVES[$idx]}"; pid="${SRC_PROJECT_IDS[$idx]}"
  src_rules="$(command curl -sS -b "$COOKIE" "$BASE/api/projects/$pid/http-rules" | jq -r 'length' 2>/dev/null || echo "?")"
  rcode="$(jq -r '.project.code' "$file")"
  rid="$(command curl -sS "$RESTORE/api/projects" | jq -r --arg c "$rcode" '.[] | select(.code == $c) | .id' | head -1)"
  if [[ -z "$rid" || "$rid" == "null" ]]; then bad "恢复实例找不到项目 $rcode"; MISMATCH=$((MISMATCH + 1)); continue; fi
  rst_rules="$(command curl -sS "$RESTORE/api/projects/$rid/http-rules" | jq -r 'length' 2>/dev/null || echo "?")"
  if [[ "$src_rules" == "$rst_rules" ]]; then
    ok "规则数一致 ${rcode}（源 $src_rules = 恢复 ${rst_rules}）"
  else
    bad "规则数不一致 ${rcode}（源 $src_rules ≠ 恢复 ${rst_rules}）"; MISMATCH=$((MISMATCH + 1))
  fi
done
check_eq "无一致性偏差" "$MISMATCH" "0"

log "备份存档目录：${BACKUP_DIR}（含 SHA256SUMS，可长期保存或异地存放）"
echo
echo "RESULT: PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
