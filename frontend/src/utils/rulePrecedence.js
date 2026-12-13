/**
 * Client-side preview of the server's rule selection order. The server remains authoritative
 * (priority desc, then specificity, then id asc); this helper only powers the "who wins" preview
 * in the rule editor and the "this save will shade lower-priority rules" warning.
 */

export function mockPathMatches(pattern, path) {
  if (!pattern || !path) return false
  const normalized = pattern.length > 1 && pattern.endsWith('/') ? pattern.slice(0, -1) : pattern
  if (normalized === path) return true
  return matchSegments(normalized.split('/'), path.split('/'))
}

function matchSegments(pattern, path) {
  if (pattern.length === 0) return path.length === 0
  const head = pattern[0]
  if (head === '**') {
    for (let skip = 0; skip <= path.length; skip += 1) {
      if (matchSegments(pattern.slice(1), path.slice(skip))) return true
    }
    return false
  }
  if (path.length === 0) return false
  const segmentMatches = head === '*'
    || (head.startsWith('{') && head.endsWith('}'))
    || head === path[0]
  return segmentMatches && matchSegments(pattern.slice(1), path.slice(1))
}

export function methodMatches(methodA, methodB) {
  const a = String(methodA || 'GET').toUpperCase()
  const b = String(methodB || 'GET').toUpperCase()
  return a === 'ANY' || b === 'ANY' || a === b
}

/** True when at least one concrete request path could match both patterns. */
export function pathPatternsOverlap(patternA, patternB) {
  if (!patternA || !patternB) return false
  return mockPathMatches(patternA, samplePath(patternB))
    || mockPathMatches(patternB, samplePath(patternA))
}

function samplePath(pattern) {
  const normalized = pattern.length > 1 && pattern.endsWith('/') ? pattern.slice(0, -1) : pattern
  let index = 0
  return normalized
    .split('/')
    .map((segment) => {
      if (segment === '**') return 'x'
      if (segment === '*' || (segment.startsWith('{') && segment.endsWith('}'))) {
        index += 1
        return `sample${index}`
      }
      return segment
    })
    .join('/')
}

export function sameTarget(candidate, rule) {
  return (candidate.targetHost || '') === (rule.targetHost || '')
}

/**
 * Rules the candidate would outrank on the same method/path/target. "Shadow" is conditional:
 * the lower rule still answers requests whose conditions the candidate does not satisfy, so the
 * UI must phrase it as "conditions overlap" rather than "rule is dead".
 */
export function shadowPreview(candidate, rules, options = {}) {
  const environmentId = options.environmentId ?? candidate.environmentId
  const shadows = (rules || []).filter((rule) => {
    if (!rule || rule.id === candidate.id) return false
    if (environmentId != null && rule.environmentId !== environmentId) return false
    if (!rule.enabled) return false
    if (rule.expiresAt && new Date(rule.expiresAt).getTime() <= Date.now()) return false
    if (!methodMatches(candidate.method, rule.method)) return false
    if (!pathPatternsOverlap(candidate.path, rule.path)) return false
    if (!sameTarget(candidate, rule)) return false
    return Number(candidate.priority || 0) > Number(rule.priority || 0)
  })
  return shadows.map((rule) => ({
    id: rule.id,
    name: rule.name,
    priority: rule.priority
  }))
}

/** Priority-first preview of the rules that compete for the same method/path/target. */
export function matchOrderPreview(candidate, rules, options = {}) {
  const environmentId = options.environmentId ?? candidate.environmentId
  const competitors = (rules || []).filter((rule) => {
    if (!rule) return false
    if (environmentId != null && rule.environmentId !== environmentId) return false
    if (!rule.enabled) return false
    if (rule.expiresAt && new Date(rule.expiresAt).getTime() <= Date.now()) return false
    if (!methodMatches(candidate.method, rule.method)) return false
    return pathPatternsOverlap(candidate.path, rule.path) && sameTarget(candidate, rule)
  })
  const candidateRule = {
    id: candidate.id ?? 'candidate',
    name: candidate.name || '当前编辑的规则',
    priority: Number(candidate.priority || 0),
    __candidate: true
  }
  if (!candidate.id) competitors.push(candidateRule)
  const ordered = competitors
    .slice()
    .sort((a, b) => Number(b.priority || 0) - Number(a.priority || 0)
      || Number(a.id === 'candidate' ? Number.MAX_SAFE_INTEGER : a.id)
      - Number(b.id === 'candidate' ? Number.MAX_SAFE_INTEGER : b.id))
  return ordered.map((rule, index) => ({
    id: rule.id,
    name: rule.name,
    priority: rule.priority,
    order: index + 1,
    isCandidate: rule.id === candidate.id || rule.__candidate === true
  }))
}

/**
 * A rule row is a template when it is disabled and either its path/name says so. Templates never
 * participate in matching; the UI groups them apart and offers "create an active rule from it".
 */
export function isTemplateRule(rule, now = Date.now()) {
  if (!rule || rule.enabled) return false
  if (rule.expiresAt && new Date(rule.expiresAt).getTime() <= now) return false
  const path = String(rule.path || '').toLowerCase()
  const name = String(rule.name || '')
  return path.startsWith('/templates')
    || path.includes('/template/')
    || /模板/.test(name)
    || /\btemplate\b/i.test(name)
}
