import { test } from 'vitest';
import assert from 'node:assert/strict';
import { restoreDialogRows, splitRestoreIds } from './emergencyRestore.js';

test('a confirmed legacy batch is grouped by resource type the way the stop records it', () => {
  const split = splitRestoreIds([
    { type: 'HTTP', ruleId: 3 },
    { type: 'METHOD', ruleId: 9 },
    { type: 'HTTP', ruleId: 4 }
  ]);
  assert.deepEqual(split, { httpRuleIds: [3, 4], methodRuleIds: [9] });
  assert.deepEqual(splitRestoreIds([]), { httpRuleIds: [], methodRuleIds: [] });
  assert.deepEqual(splitRestoreIds(null), { httpRuleIds: [], methodRuleIds: [] });
});

test('dialog rows start fully selected without mutating the payload candidates', () => {
  const candidates = [
    { type: 'HTTP', ruleId: 3, name: 'pay', target: 'POST /api/pay', updatedAt: '2026-12-27T20:00:00Z' },
    { type: 'METHOD', ruleId: 9, name: 'svc#run', target: 'svc#run', updatedAt: '2026-12-27T20:00:01Z' }
  ];
  const rows = restoreDialogRows(candidates);
  assert.equal(rows.length, 2);
  assert.ok(rows.every((row) => row.checked === true));
  assert.equal(rows[0].name, 'pay');
  // The payload stays untouched so a refresh keeps showing the server truth.
  assert.equal(candidates[0].checked, undefined);
  assert.deepEqual(restoreDialogRows(undefined), []);
});
