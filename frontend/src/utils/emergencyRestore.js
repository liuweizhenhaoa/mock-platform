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
