/**
 * Minimal, dependency-free parser for one pasted curl command.
 *
 * It intentionally supports only the common request-defining flags. Anything that could make the
 * prefill wrong (multiple commands/URLs, shell variables, uploads) raises a readable error instead
 * of silently filling partial data.
 */

const SHORT_VALUE_FLAGS = new Set(['X', 'H', 'd', 'b', 'A', 'u', 'F', 'T', 'o', 'm', 'e'])
const SHORT_BOOLEAN_FLAGS = new Set([
  's', 'S', 'i', 'k', 'L', 'v', 'f', 'N', 'g', 'G', 'I', '0', '1', '2', '3', '4', '6', '#'
])
const LONG_BOOLEAN_FLAGS = new Set([
  '--silent', '--show-error', '--include', '--insecure', '--location', '--verbose',
  '--compressed', '--fail', '--no-buffer', '--globoff', '--http1.1', '--http2',
  '--http2-prior-knowledge', '--no-progress-meter', '--progress-bar', '--location-trusted',
  '--raw', '--head', '--get'
])
const LONG_VALUE_FLAGS = new Set([
  '--request', '--header', '--data', '--data-raw', '--data-ascii', '--data-binary', '--cookie',
  '--user-agent', '--url', '--max-time', '--connect-timeout', '--retry', '--retry-delay',
  '--retry-max-time', '--proxy', '--proxy-user', '--cacert', '--capath', '--cert', '--key',
  '--resolve', '--interface', '--dns-servers', '--limit-rate', '--output', '--write-out',
  '--trace', '--trace-ascii', '--stderr', '--connect-to', '--keepalive-time'
])
const UNSUPPORTED_VALUE_FLAGS = new Set([
  '--form', '--form-string', '--upload-file', '--user', '--data-urlencode', '--json'
])
const UNSUPPORTED_SHORT = { F: '文件/表单上传', T: '文件上传', u: 'HTTP 鉴权' }

function fail(message) {
  throw new Error(message)
}

function shellTokens(source) {
  const tokens = []
  let current = ''
  let quote = ''
  let hasToken = false

  for (let index = 0; index < source.length; index += 1) {
    const char = source[index]
    if (quote === "'") {
      if (char === "'") quote = ''
      else current += char
      continue
    }
    if (quote === '"') {
      if (char === '"') {
        quote = ''
      } else if (char === '\\') {
        const next = source[index + 1]
        if (next === undefined) fail('curl 命令以反斜杠结尾，无法解析')
        // Inside double quotes curl/shell only consumes the backslash for a few characters.
        if (['"', '\\', '$', '`', '\n'].includes(next)) {
          current += next
          index += 1
        } else {
          current += char
        }
      } else {
        current += char
      }
      continue
    }
    if (char === "'" || char === '"') {
      quote = char
      hasToken = true
      continue
    }
    if (char === '\\') {
      const next = source[index + 1]
      if (next === undefined) fail('curl 命令以反斜杠结尾，无法解析')
      current += next
      index += 1
      hasToken = true
      continue
    }
    if (/\s/.test(char)) {
      if (hasToken || current) {
        tokens.push(current)
        current = ''
        hasToken = false
      }
      continue
    }
    current += char
    hasToken = true
  }
  if (quote) fail('curl 命令中的引号没有闭合')
  if (hasToken || current) tokens.push(current)
  return tokens
}

function cleanSource(raw) {
  let source = String(raw || '')
  // Shell line continuation, plus the Windows ^ continuation.
  source = source.replace(/\\\r?\n\s*/g, ' ').replace(/\^\r?\n\s*/g, ' ')
  source = source.replace(/^\s*(?:\$|>|PS>)\s*/i, '')
  return source.trim()
}

function splitUrl(rawUrl) {
  const value = String(rawUrl || '').trim()
  if (!value) fail('没有找到 URL，请在 curl 命令里补上地址')
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(value) && !/^https?:\/\//i.test(value)) {
    fail('只支持 http:// 或 https:// 地址')
  }
  let url
  if (/^https?:\/\//i.test(value)) {
    try {
      url = new URL(value)
    } catch (error) {
      fail(`URL 无法解析：${value}`)
    }
  } else if (value.startsWith('/')) {
    const hashIndex = value.indexOf('#')
    const clean = hashIndex >= 0 ? value.slice(0, hashIndex) : value
    const queryIndex = clean.indexOf('?')
    return {
      path: queryIndex >= 0 ? clean.slice(0, queryIndex) || '/' : clean || '/',
      query: new URLSearchParams(queryIndex >= 0 ? clean.slice(queryIndex + 1) : '')
    }
  } else {
    fail('URL 必须是 http(s) 绝对地址，或以 / 开头的路径')
  }
  return { path: url.pathname || '/', query: new URLSearchParams(url.searchParams) }
}

function parseHeader(raw) {
  const index = raw.indexOf(':')
  if (index <= 0) fail(`无法解析请求头「${raw}」，应为 Name: value`)
  return [raw.slice(0, index).trim(), raw.slice(index + 1).trim()]
}

function looksLikeVariable(value) {
  return /\$[A-Za-z_]/.test(value) || /`/.test(value) || /\$\(/.test(value)
}

/**
 * @returns {{method: string, path: string, query: Array<[string,string]>, headers:
 *   Array<[string,string]>, body: string, notes: string[]}}
 */
export function parseCurl(raw) {
  const source = cleanSource(raw)
  if (!source) fail('请先粘贴一条 curl 命令')
  if (looksLikeVariable(source)) {
    fail('不支持 shell 变量或命令替换（如 $TOKEN、`...`），请先替换成实际值')
  }
  const tokens = shellTokens(source)
  if (!tokens.length) fail('请先粘贴一条 curl 命令')
  if (!/^curl(?:\.exe)?$/i.test(tokens[0])) {
    fail('命令需要以 curl 开头')
  }

  const urls = []
  const headers = []
  const data = []
  const notes = []
  let method = ''
  let useGet = false

  const consumeValue = (name, attached, index) => {
    if (attached) return [attached, index]
    if (index + 1 >= tokens.length) fail(`curl 选项 ${name} 缺少参数`)
    return [tokens[index + 1], index + 1]
  }

  for (let index = 1; index < tokens.length; index += 1) {
    const token = tokens[index]
    if (token === 'curl' || /^curl(?:\.exe)$/i.test(token)) {
      fail('一次只能解析一条 curl 命令，请分开粘贴')
    }
    if (token === '--') {
      for (let rest = index + 1; rest < tokens.length; rest += 1) urls.push(tokens[rest])
      break
    }
    if (token.startsWith('--')) {
      const eq = token.indexOf('=')
      const name = eq >= 0 ? token.slice(0, eq) : token
      let value = eq >= 0 ? token.slice(eq + 1) : ''
      if (UNSUPPORTED_VALUE_FLAGS.has(name)) {
        fail(`暂不支持 ${name}（文件上传/鉴权/表单），请简化 curl 后重试`)
      }
      if (LONG_BOOLEAN_FLAGS.has(name)) {
        if (eq >= 0) fail(`curl 选项 ${name} 不接受参数`)
        if (name === '--get') useGet = true
        if (name === '--head') method = 'HEAD'
        continue
      }
      if (!LONG_VALUE_FLAGS.has(name)) {
        fail(`暂不支持 curl 选项 ${name}`)
      }
      if (eq < 0) {
        const consumed = consumeValue(name, '', index)
        value = consumed[0]
        index = consumed[1]
      }
      if (name === '--url') urls.push(value)
      else if (name === '--request') method = value.toUpperCase()
      else if (name === '--header') headers.push(parseHeader(value))
      else if (name === '--cookie') headers.push(['Cookie', value])
      else if (name === '--user-agent') headers.push(['User-Agent', value])
      else if (['--data', '--data-raw', '--data-ascii', '--data-binary'].includes(name)) {
        if (value.startsWith('@')) fail('不支持从文件读取请求体（@file）')
        data.push(value)
      }
      continue
    }
    if (token.startsWith('-') && token !== '-') {
      let short = token.slice(1)
      if (short.startsWith('-')) fail(`无法解析选项 ${token}`)
      let consumedNext = false
      while (short.length) {
        const flag = short[0]
        short = short.slice(1)
        if (SHORT_BOOLEAN_FLAGS.has(flag)) {
          if (flag === 'I') method = 'HEAD'
          if (flag === 'G') useGet = true
          if (flag === 'g') notes.push('已忽略 -g（不做通配符转义）')
          continue
        }
        if (UNSUPPORTED_SHORT[flag]) {
          fail(`暂不支持 -${flag}（${UNSUPPORTED_SHORT[flag]}），请简化 curl 后重试`)
        }
        if (!SHORT_VALUE_FLAGS.has(flag)) fail(`暂不支持 curl 选项 -${flag}`)
        const consumed = consumeValue(`-${flag}`, short, index)
        const value = consumed[0]
        index = consumed[1]
        consumedNext = true
        if (flag === 'X') method = value.toUpperCase()
        else if (flag === 'H') headers.push(parseHeader(value))
        else if (flag === 'b') headers.push(['Cookie', value])
        else if (flag === 'A') headers.push(['User-Agent', value])
        else if (flag === 'd') {
          if (value.startsWith('@')) fail('不支持从文件读取请求体（@file）')
          data.push(value)
        } else {
          notes.push(`已忽略 -${flag} ${value}`)
        }
        break
      }
      if (consumedNext) continue
      continue
    }
    urls.push(token)
  }

  if (urls.length === 0) fail('没有找到 URL，请在 curl 命令里补上地址')
  if (urls.length > 1) fail('一次只能解析一个 URL，请去掉多余地址或分开粘贴')

  const { path, query } = splitUrl(urls[0])
  const queryRows = [...query.entries()]
  const body = data.join('&')
  let finalBody = body
  if (body && useGet) {
    for (const [name, value] of new URLSearchParams(body).entries()) queryRows.push([name, value])
    finalBody = ''
  }

  const finalMethod = method || (finalBody ? 'POST' : 'GET')
  return {
    method: finalMethod,
    path,
    query: queryRows,
    headers,
    body: finalBody,
    notes
  }
}
