import { test } from 'vitest';
import assert from 'node:assert/strict';
import {
  canRunMigrate,
  migrateConfirmText,
  migrateTargetError,
  migrateTargetNotice,
  previewSections
} from './envMigrate.js';

test('the wizard blocks empty, malformed, self and production targets before any request', () => {
  assert.equal(migrateTargetError('', 'dev'), '填写目标环境编码后点击「预览迁移清单」');
  assert.equal(migrateTargetError('bad code!', 'dev'), '编码只能包含字母、数字、下划线和中划线');
  assert.equal(migrateTargetError('DEV', 'dev'), '目标编码不能与当前环境相同');
  assert.equal(migrateTargetError('prod', 'dev'), '生产环境不接受规则迁移，请换一个编码');
  assert.equal(migrateTargetError('staging_1', 'dev'), '');
});

test('an existing target code reads as a conflict notice, not a blocker', () => {
  assert.equal(migrateTargetNotice('stage', ['dev', 'stage']),
    '该编码已存在：预览会列出与目标环境现有规则的遮蔽冲突');
  assert.equal(migrateTargetNotice('newenv', ['dev', 'stage']), '');
});

test('the preview payload is split into moves, kept-behind rows and shadow conflicts', () => {
  const sections = previewSections({
    migratedHttp: 2,
    migratedMethod: 1,
    excluded: { annotationMethodRules: 7, mqRules: 1, cacheEntries: 0 },
    conflicts: [{ type: 'HTTP', name: 'occupant', target: 'GET /mig/hello', note: '注意遮蔽' }]
  });
  assert.deepEqual(sections.move.map((row) => row.kind), ['HTTP', 'METHOD']);
  assert.match(sections.move[0].text, /手工 HTTP 规则 2 条/);
  // Zero-count sections never appear: the dialog must not claim cache values stay when none exist.
  assert.deepEqual(sections.keep.map((row) => row.kind), ['ANNOTATION', 'MQ']);
  assert.match(sections.keep[0].text, /注解规则 7 条留在原环境/);
  assert.deepEqual(sections.conflicts, [
    { kind: 'HTTP', text: 'occupant（GET /mig/hello）', note: '注意遮蔽' }
  ]);
  assert.deepEqual(previewSections(null), { move: [], keep: [], conflicts: [] });
});

test('执行迁移 only unlocks on a fresh matching preview with rules to move', () => {
  const preview = { targetCode: 'mignew', targetExists: false, migratedTotal: 2 };
  const base = { targetCode: 'mignew', sourceCode: 'dev', preview, submitting: false };
  assert.deepEqual(canRunMigrate({ ...base, previewed: { sourceCode: 'dev', targetCode: 'mignew' } }),
    { ok: true, reason: '' });
  // Editing the target after previewing forces a fresh preview (stale lists must not execute).
  assert.deepEqual(canRunMigrate({ ...base, targetCode: 'other',
    previewed: { sourceCode: 'dev', targetCode: 'mignew' } }).reason,
    '目标编码已改动，请重新预览后再执行');
  assert.deepEqual(canRunMigrate({ ...base, preview: null,
    previewed: { sourceCode: 'dev', targetCode: 'mignew' } }).reason, '先预览迁移清单');
  assert.deepEqual(canRunMigrate({ ...base, previewed: null }).reason, '先预览迁移清单');
  assert.deepEqual(canRunMigrate({ ...base, preview: { ...preview, migratedTotal: 0 },
    previewed: { sourceCode: 'dev', targetCode: 'mignew' } }).reason,
    '当前环境没有可迁移的手工规则');
  assert.deepEqual(canRunMigrate({ ...base, targetCode: 'prod',
    previewed: { sourceCode: 'dev', targetCode: 'prod' },
    preview: { targetCode: 'prod', migratedTotal: 2 } }).reason,
    '生产环境不接受规则迁移，请换一个编码');
  assert.deepEqual(canRunMigrate({ ...base, submitting: true,
    previewed: { sourceCode: 'dev', targetCode: 'mignew' } }).reason, '正在提交，请稍候');
});

test('the confirmation sentence names the move, the new environment and everything left behind', () => {
  const text = migrateConfirmText(
    { name: '开发', code: 'dev' },
    { targetCode: 'mignew', targetExists: false, migratedTotal: 2,
      excluded: { annotationMethodRules: 3, mqRules: 0, cacheEntries: 1 }, conflicts: [] }
  );
  assert.match(text, /把环境「开发 \(dev\)」的 2 条手工规则迁往「mignew（将新建）」/);
  assert.match(text, /注解规则 3 条留在原环境/);
  assert.match(text, /缓存值 1 项留在原环境/);
  // Reassurance without noise: nothing is deleted and the move can be reversed the same way.
  assert.match(text, /规则本身不删除、不改配置/);
  assert.doesNotMatch(text, /MQ 规则 0 条/);
  const into = migrateConfirmText({ name: '开发', code: 'dev' },
    { targetCode: 'stage', targetExists: true, migratedTotal: 1, excluded: {}, conflicts: [] });
  assert.doesNotMatch(into, /将新建/);
});
