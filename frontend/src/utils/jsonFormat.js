/**
 * Shared JSON formatting for textarea editors.
 *
 * `JSON.parse` + `JSON.stringify` cannot be used here: it converts every number to a double,
 * silently rounding integers above Number.MAX_SAFE_INTEGER (order/payment ids are often 18
 * digits) and re-serializing long decimals. This pretty-printer validates with JSON.parse but
 * rewrites only the whitespace between tokens, so every string and number literal is copied
 * verbatim.
 *
 * Only objects and arrays are rewritten. Scalars (plain text, numbers, quoted strings) and
 * invalid JSON are returned untouched so a stray blur or paste can never damage a non-JSON
 * body. Content containing template variables ({{name}}) is also left untouched: the executor
 * resolves it later and it may not be valid JSON yet.
 */

const TEMPLATE_VARIABLE = /\{\{[^{}]*\}\}/
const PRIMITIVE_END = new Set([' ', '\t', '\n', '\r', ',', ']', '}'])

/** Pretty-print a JSON document that JSON.parse already accepted, preserving all literals. */
function prettyPrint(source, indent) {
  let index = 0
  const pad = (depth) => ' '.repeat(depth * indent)

  const skipWhitespace = () => {
    while (index < source.length && /[ \t\n\r]/.test(source[index])) index += 1
  }

  const readString = () => {
    const start = index
    index += 1
    while (index < source.length) {
      const char = source[index]
      index += 1
      if (char === '\\') index += 1
      else if (char === '"') return source.slice(start, index)
    }
    throw new Error('unterminated string')
  }

  const readPrimitive = () => {
    const start = index
    while (index < source.length && !PRIMITIVE_END.has(source[index])) index += 1
    return source.slice(start, index)
  }

  const readValue = (depth) => {
    skipWhitespace()
    const char = source[index]
    if (char === '{') return readObject(depth)
    if (char === '[') return readArray(depth)
    if (char === '"') return readString()
    if (char === 't') {
      index += 4
      return 'true'
    }
    if (char === 'f') {
      index += 5
      return 'false'
    }
    if (char === 'n') {
      index += 4
      return 'null'
    }
    return readPrimitive()
  }

  const readObject = (depth) => {
    index += 1 // '{'
    skipWhitespace()
    if (source[index] === '}') {
      index += 1
      return '{}'
    }
    let out = '{\n'
    while (index < source.length) {
      skipWhitespace()
      const key = readString()
      skipWhitespace()
      index += 1 // ':'
      skipWhitespace()
      out += `${pad(depth + 1)}${key}: ${readValue(depth + 1)}`
      skipWhitespace()
      if (source[index] === ',') {
        index += 1
        out += ',\n'
        continue
      }
      if (source[index] === '}') {
        index += 1
        return `${out}\n${pad(depth)}}`
      }
      throw new Error('invalid object')
    }
    throw new Error('unterminated object')
  }

  const readArray = (depth) => {
    index += 1 // '['
    skipWhitespace()
    if (source[index] === ']') {
      index += 1
      return '[]'
    }
    let out = '[\n'
    while (index < source.length) {
      out += `${pad(depth + 1)}${readValue(depth + 1)}`
      skipWhitespace()
      if (source[index] === ',') {
        index += 1
        out += ',\n'
        continue
      }
      if (source[index] === ']') {
        index += 1
        return `${out}\n${pad(depth)}]`
      }
      throw new Error('invalid array')
    }
    throw new Error('unterminated array')
  }

  const formatted = readValue(0)
  skipWhitespace()
  if (index !== source.length) throw new Error('trailing content')
  return formatted
}

export function formatJsonText(text, indent = 2) {
  if (typeof text !== 'string' || !text.trim()) {
    return { changed: false, text: typeof text === 'string' ? text : '', reason: 'empty' }
  }
  if (TEMPLATE_VARIABLE.test(text)) {
    return { changed: false, text, reason: 'template' }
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
  let formatted
  try {
    formatted = prettyPrint(text, indent)
  } catch (error) {
    return { changed: false, text, reason: 'invalid' }
  }
  return { changed: formatted !== text, text: formatted, reason: 'valid' }
}
