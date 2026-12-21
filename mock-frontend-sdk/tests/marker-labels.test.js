import test from 'node:test';
import assert from 'node:assert/strict';
import { MARKER_OPERATOR_LABEL, markerConditionText, markerReadingText } from '../src/marker-labels.js';

test('the marker vocabulary is one table, keyed by the lower-cased operator the platform sends', () => {
  assert.deepEqual(Object.keys(MARKER_OPERATOR_LABEL).sort(),
    ['contains', 'equals', 'exact', 'in', 'json', 'notequals', 'notexists', 'exists', 'regex'].sort());
  // Every key is already lower case, because lookups lower the incoming operator.
  Object.keys(MARKER_OPERATOR_LABEL).forEach((key) => assert.equal(key, key.toLowerCase()));
});

test('each read sounds like the matcher that produced it', () => {
  assert.equal(markerConditionText({ operator: 'contains', value: 'del' }), '包含 del');
  assert.equal(markerConditionText({ operator: 'CONTAINS', value: 'del' }), '包含 del');
  assert.equal(markerConditionText({ operator: 'equals', value: 'declined' }), '完全相等 declined');
  assert.equal(markerConditionText({ operator: 'regex', value: '^dec' }), '正则匹配 ^dec');
  assert.equal(markerConditionText({ operator: 'exists' }), '只要头存在');
  assert.equal(markerConditionText({ operator: 'notExists', value: 'x' }), '不带该头');
  assert.equal(markerConditionText({ operator: 'equals', value: '*' }), '任意值');
  assert.equal(markerConditionText({ operator: 'in', value: '10.0.0.0/8' }), '属于列表 10.0.0.0/8');
  // An unknown operator still reads as something, and an empty value never renders a trailing space.
  assert.equal(markerConditionText({ operator: 'gt', value: '3' }), '完全相等 3');
  assert.equal(markerConditionText({ operator: 'gt', value: '' }), '完全相等');
  assert.equal(markerConditionText(null), '完全相等');
});

test('the legacy body reads the console shares this table with say what the matcher does', () => {
  assert.equal(markerConditionText({ operator: 'EXACT', value: '{"a":1}' }), '完全相等 {"a":1}');
  assert.equal(markerConditionText({ operator: 'CONTAINS', value: 'paid' }), '包含 paid');
  // A JSON body read tolerates fields the rule never mentioned, so calling it 完全相等 overstates it.
  assert.equal(markerConditionText({ operator: 'JSON', value: '{"a":1}' }), '包含这些字段 {"a":1}');
});

test('a rule with several marker reads joins them the way the runtime ANDs them', () => {
  assert.equal(markerReadingText([
    { operator: 'exists' },
    { operator: 'contains', value: 'del' }
  ]), '只要头存在 + 包含 del');
  assert.equal(markerReadingText([]), '');
  assert.equal(markerReadingText(null), '');
});
