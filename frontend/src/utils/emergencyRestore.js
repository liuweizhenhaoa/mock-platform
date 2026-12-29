// Helpers for lifting a *legacy* emergency stop: stops recorded before the platform stored the
// exact rule membership only describe a count, so restore works off an inferred candidate list
// that the operator confirms rule by rule. These pure helpers keep that grouping testable.

// The restore endpoint takes the confirmed batch split by resource type, mirroring how a tracked
// stop records httpRuleIds / methodRuleIds.
export function splitRestoreIds(rows) {
  const httpRuleIds = [];
  const methodRuleIds = [];
  for (const row of rows || []) {
    if (row.type === 'METHOD') {
      methodRuleIds.push(row.ruleId);
    } else {
      httpRuleIds.push(row.ruleId);
    }
  }
  return { httpRuleIds, methodRuleIds };
}

// Dialog rows default to everything checked: the candidate list is already narrowed to rules that
// are still disabled and were last touched no later than the stop, so leaving them selected is the
// safe default and the operator only needs to uncheck the ones they recognize as their own stops.
export function restoreDialogRows(candidates) {
  return (candidates || []).map((row) => ({ ...row, checked: true }));
}

export function candidateKey(row) {
  return `${row.type}#${row.ruleId}`;
}

// The panel preview carries at most 50 rows per category; "load the rest" fetches the full paged
// list. Merging keeps the operator's existing checks untouched, dedupes rows the preview already
// showed, and default-checks only the newly revealed candidates (same safe-default rule).
export function mergeRestoreRows(existing, incoming) {
  const merged = [...(existing || [])];
  const seen = new Set(merged.map(candidateKey));
  for (const row of incoming || []) {
    const key = candidateKey(row);
    if (seen.has(key)) continue;
    seen.add(key);
    merged.push({ ...row, checked: true });
  }
  return merged;
}

// "已列 X / 共 Y" wording plus whether more pages remain, so the dialog footer stays honest about
// the preview cap instead of pretending 50 rows are everything.
export function candidateProgress(rows, total) {
  const listed = (rows || []).length;
  const all = Number.isFinite(Number(total)) && Number(total) > 0 ? Number(total) : listed;
  return { listed, total: all, remaining: Math.max(0, all - listed), complete: listed >= all };
}
