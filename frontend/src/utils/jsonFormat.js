/**
 * Shared JSON formatting for textarea editors. Only objects and arrays are rewritten: scalars
 * (plain text, numbers, quoted strings) and invalid JSON are returned untouched so a stray
 * blur or paste can never damage a non-JSON body.
 */

export function formatJsonText(text, indent = 2) {
  if (typeof text !== 'string' || !text.trim()) {
    return { changed: false, text: typeof text === 'string' ? text : '', reason: 'empty' }
  }
  let value
  try {
    value = JSON.parse(text)
  } catch (error) {
    return { changed: false, text, reason: 'invalid' }
  }
  if (value === null || typeof value !== 'object') {
    return { changed: false, text, reason: 'scalar' }
  }
  const formatted = JSON.stringify(value, null, indent)
  return { changed: formatted !== text, text: formatted, reason: 'valid' }
}
