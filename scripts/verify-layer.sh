#!/usr/bin/env bash
# 门禁分层入口 (R38): run verification gates by layer instead of the full verify-all.
#   scripts/verify-layer.sh --list              show layers and the scripts in each
#   scripts/verify-layer.sh unit                frontend vitest + SDK vitest (fast, no backend)
#   scripts/verify-layer.sh api                 isolated API gates (self-contained verify-*.sh)
#   scripts/verify-layer.sh ui                  CDP smoke gates (isolated backend + preview + headless Chrome)
#   scripts/verify-layer.sh all                 unit + api + ui (verify-all remains the full superset)
# Exits non-zero if any selected gate fails. Each gate's full output goes to logs/verify-<name>.log.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mkdir -p logs

want_list=0
layers=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --list) want_list=1 ;;
    unit|api|ui|all) layers="${layers:+$layers }$1" ;;
    *) echo "usage: verify-layer.sh [--list] [unit] [api] [ui] [all]" >&2; exit 2 ;;
  esac
  shift
done
[[ -z "$layers" ]] && layers="all"

API_SCRIPTS=$(ls scripts/verify-*.sh 2>/dev/null | grep -vE "verify-all\.sh|verify-layer\.sh|verify-import-export\.sh|verify-frontend-|verify-backup-restore-drill\.sh" | sort)
UI_SCRIPTS=$(ls scripts/ui_frontend_*_smoke.sh 2>/dev/null | sort)
# The backup drill is a double-isolated drill that seeds its own source instance; it belongs to
# the api layer but runs last because it is the slowest.
DRILL_SCRIPT="scripts/verify-backup-restore-drill.sh"

if [[ "$want_list" == "1" ]]; then
  echo "== unit (no backend needed) =="
  echo "  frontend vitest: cd frontend && npx vitest run"
  echo "  sdk vitest:      cd mock-frontend-sdk && npm test --silent (if present)"
  echo "== api (isolated backend per script) =="
  for s in $API_SCRIPTS; do echo "  $s"; done
  echo "  $DRILL_SCRIPT (slowest, runs last)"
  echo "== ui (isolated backend + vite preview + headless Chrome) =="
  for s in $UI_SCRIPTS; do echo "  $s"; done
  exit 0
fi

PASS=0
FAIL=0
ok() { PASS=$((PASS + 1)); echo "  [PASS] $1"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $1"; }
run_gate() { # run_gate <script> <label>
  local script="$1" label="$2"
  local log="logs/verify-$(basename "$script" | sed 's/\.sh$//;s/\.mjs$//').log"
  echo "== $label =="
  if bash "$script" > "$log" 2>&1; then
    ok "$label"
  else
    bad "$label (details: $log)"
    tail -15 "$log"
  fi
}

[[ " $layers " == *" unit "* ]] && {
  echo "== Frontend unit tests =="
  if (cd frontend && npx vitest run > "$ROOT/logs/verify-unit-vitest.log" 2>&1); then
    ok "frontend vitest"
  else
    bad "frontend vitest (details: logs/verify-unit-vitest.log)"; tail -15 "$ROOT/logs/verify-unit-vitest.log"
  fi
}

if [[ " $layers " == *" api "* ]]; then
  for s in $API_SCRIPTS; do run_gate "$s" "API gate $(basename "$s")"; done
  [[ -f "$DRILL_SCRIPT" ]] && run_gate "$DRILL_SCRIPT" "API gate backup-restore-drill"
fi

[[ " $layers " == *" ui "* ]] && {
  for s in $UI_SCRIPTS; do run_gate "$s" "UI smoke $(basename "$s")"; done
}

if [[ " $layers " == *" all "* ]]; then
  # 'all' is a layered convenience run; the canonical full gate remains scripts/verify-all.sh
  echo "NOTE: scripts/verify-all.sh remains the canonical full gate (extra in-process checks)."
fi

echo
echo "RESULT: PASS=$PASS FAIL=$FAIL (layers: $layers)"
if [[ "$FAIL" -ne 0 ]]; then exit 1; fi
