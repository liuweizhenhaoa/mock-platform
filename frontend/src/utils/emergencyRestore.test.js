import { test } from 'vitest';
import assert from 'node:assert/strict';
import { candidateProgress, mergeRestoreRows, restoreDialogRows, splitRestoreIds } from './emergencyRestore.js';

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

test('loading the rest dedupes the preview and keeps manual checks intact', () => {
  const existing = restoreDialogRows([
    { type: 'HTTP', ruleId: 1, name: 'a' },
    { type: 'HTTP', ruleId: 2, name: 'b' }
  ]);
  existing[1].checked = false; // 操作者取消勾选了自己停用的那条
  const merged = mergeRestoreRows(existing, [
    { type: 'HTTP', ruleId: 2, name: 'b (repeat)' }, // 预览已含，重复出现也不覆盖
    { type: 'HTTP', ruleId: 3, name: 'c' },
    { type: 'METHOD', ruleId: 7, name: 'svc#run' }
  ]);
  assert.deepEqual(merged.map((row) => `${row.type}#${row.ruleId}`), ['HTTP#1', 'HTTP#2', 'HTTP#3', 'METHOD#7']);
  assert.equal(merged[1].name, 'b');
  assert.equal(merged[1].checked, false, '已展示行的勾选状态必须保持');
  assert.equal(merged[2].checked, true, '新补齐的候选默认勾选');
  assert.deepEqual(mergeRestoreRows(null, null), []);
});

test('progress wording tracks the preview cap and reports completion after full load', () => {
  const rows = [{ type: 'HTTP', ruleId: 1 }, { type: 'METHOD', ruleId: 2 }];
  const partial = candidateProgress(rows, 56);
  assert.deepEqual(
    { listed: partial.listed, total: partial.total, remaining: partial.remaining, complete: partial.complete },
    { listed: 2, total: 56, remaining: 54, complete: false }
  );
  const full = candidateProgress(rows, 2);
  assert.equal(full.complete, true);
  assert.equal(full.remaining, 0);
  // 旧版服务端没有 candidatesTotal 时按已列数量兜底，不误报「还有更多」。
  const legacy = candidateProgress(rows, undefined);
  assert.equal(legacy.complete, true);
  assert.deepEqual(candidateProgress(undefined, undefined).listed, 0);
});
