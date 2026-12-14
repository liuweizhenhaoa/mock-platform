/**
 * Shared filter helpers for the rule template list.
 *
 * Keeping the matching rule in one pure function lets both the list filtering
 * and the "would this filter hide the current draft?" guard stay in sync.
 */

export function templateMatchesFilter(template, type, keyword) {
  if (!template || template.resourceType !== type) return false
  const key = String(keyword ?? '').trim().toLowerCase()
  if (!key) return true
  const name = template.name ?? ''
  const payload = template.payload ?? ''
  return `${name} ${payload}`.toLowerCase().includes(key)
}

export function filterChangeHidesEditing({ editing, dirty, nextType, nextKeyword }) {
  if (!dirty || !editing) return false
  return !templateMatchesFilter(editing, nextType, nextKeyword)
}
