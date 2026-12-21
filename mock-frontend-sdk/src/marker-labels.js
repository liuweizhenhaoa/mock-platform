/**
 * The one place that says, in words, how a rule reads the `X-Mock-Case` marker.
 *
 * The operator names arrive from the platform (`MockCaseMarker.markerReadings` puts them in the config
 * payload), and they are the only read that decides whether a marker was claimed by the rule that asked
 * for it. Spelled as English operator literals they are unreadable to the person debugging a page, and
 * spelled differently in two places they silently disagree — so both the panel and the admin console read
 * their words from this table. The console keeps its own module because bundling across the two packages
 * would widen its dev-server file allowance; `frontend/src/utils/endpointCases.test.js` pins the two
 * tables against this one for the whole operator matrix, so a label changed here fails the console build.
 */

/**
 * @type {Record<string, string>} keyed by the lower-cased operator name the platform sends. `in` and
 * `notequals` never read the marker, but the admin console lists them for business conditions and both
 * tables are compared key for key, so the words stay one vocabulary. The two body-match types the console
 * also renders here (`exact`, `json`) say what the legacy body matcher really does: `json` keeps extra
 * fields, so calling it 完全相等 would be a lie.
 */
export const MARKER_OPERATOR_LABEL = {
  contains: '包含',
  equals: '完全相等',
  exact: '完全相等',
  json: '包含这些字段',
  notequals: '不等于',
  regex: '正则匹配',
  exists: '只要头存在',
  notexists: '不带该头',
  in: '属于列表'
};

/**
 * One marker read as the hit path really uses it. Legacy `matchHeaders` values and a `contains`
 * condition accept any marker that holds them, `equals` compares the whole value, `regex` is a
 * pattern, and an existence read only wants the header present.
 *
 * @param {{operator?: string, value?: string}|null} condition
 * @returns {string}
 */
export function markerConditionText(condition) {
  const value = String((condition && condition.value) || '');
  // "*" is how a legacy existence read is stored: any marker at all reaches that rule.
  if (value === '*') return '任意值';
  const operator = String(condition && condition.operator).toLowerCase();
  const label = MARKER_OPERATOR_LABEL[operator] || MARKER_OPERATOR_LABEL.equals;
  // An existence read never compares a value, so printing one would claim it does.
  if (operator === 'exists' || operator === 'notexists') return label;
  return value ? `${label} ${value}` : label;
}

/**
 * How a rule reads the marker, e.g. `任意值` or `包含 del`, so a row can say why it is not a Case.
 *
 * @param {Array<object>|null} conditions
 * @returns {string}
 */
export function markerReadingText(conditions) {
  return (conditions || []).map(markerConditionText).filter(Boolean).join(' + ');
}
