/**
 * mock.config.json 校验与导入对齐（纯函数）。
 *
 * 校验口径对齐 mock-frontend-sdk/src/config.js 的 normalizeConfig + validateConfig：
 *   - 错误（error）＝ SDK 会抛错、或会静默产生与意图相反的行为（如 enabled:"false" 被当成 true）；
 *   - 提醒（warn）＝ SDK 接受但值得改（令牌泄露风险、刷新关闭、守卫关闭、字段被截断）；
 *   - 说明（info）＝ 无害的规范化结果（补前导斜杠、去重、enabled=false 的本地不拦截）。
 * 与 SDK 的差别只有一点：SDK 遇到第一个错误就抛，这里一次列出全部问题，便于向导逐条修。
 * 对齐口径：拿平台 /api/mock-client/config 的当前答案，比作用域、平台开关与路径覆盖。
 */

export const CONFIG_ALLOWED_FIELDS = Object.freeze([
  'enabled',
  'projectCode',
  'envCode',
  'caseName',
  'case',
  'cases',
  'paths',
  'excludePaths',
  'exclude',
  'platformBase',
  'refreshIntervalMs',
  'fallbackOn404',
  'fallbackOnMiss',
  'devGuards',
  'allowedHosts',
  'allowedOrigins',
  'forwardSensitiveHeaders',
  'configToken',
  'waitForPlatform',
  'readyTimeoutMs'
])

const CASE_NAME_MAX_LENGTH = 64
const CASE_NAME_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]*$/
const READY_TIMEOUT_MAX = 10000
const MAX_CONFIG_BYTES = 512 * 1024

function cleanText(value) {
  return typeof value === 'string' ? value.trim() : ''
}

function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value)
}

function normalizePathEntry(entry) {
  if (typeof entry !== 'string') return ''
  const trimmed = entry.trim()
  if (!trimmed) return ''
  return trimmed.startsWith('/') ? trimmed : `/${trimmed}`
}

/** 与 SDK isCatchAllPath 同义：首段是 * / ** / {var} 会连开发服务器自身一起拦截。 */
export function isRootCatchAll(entry) {
  const normalized = normalizePathEntry(entry)
  if (!normalized) return false
  const segments = normalized.split('/').filter(Boolean)
  if (!segments.length) return true
  const first = segments[0]
  return first === '*' || first === '**' || /^\{[^{}]*\}$/.test(first)
}

/** 与 SDK normalizePathList 同义：补前导斜杠、去空、去重。 */
export function normalizePathList(list) {
  if (!Array.isArray(list)) return []
  const seen = new Set()
  const result = []
  for (const entry of list) {
    const normalized = normalizePathEntry(entry)
    if (normalized && !seen.has(normalized)) {
      seen.add(normalized)
      result.push(normalized)
    }
  }
  return result
}

/** 与 SDK normalizeCaseName 同义（不抛错，返回错误文案或空串）。 */
export function caseNameProblem(value, label = 'caseName') {
  if (value === undefined || value === null || value === '') return ''
  const text = String(value).trim()
  if (!text) return ''
  if (/[\r\n\0]/.test(String(value))) {
    return `${label}: 不能包含换行或控制字符（它会作为 HTTP 请求头发给平台）`
  }
  if (text.length > CASE_NAME_MAX_LENGTH) {
    return `${label}: 最长 ${CASE_NAME_MAX_LENGTH} 个字符，当前 ${text.length} 个`
  }
  if (!CASE_NAME_PATTERN.test(text)) {
    return `${label}: "${text}" 不是合法的 Case 名，只能用 ASCII 字母、数字和 . _ : -（字母或数字开头）`
  }
  return ''
}

function caseKeyNormalized(key) {
  const text = String(key === undefined || key === null ? '' : key).trim().replace(/\s+/g, ' ')
  if (!text) return ''
  const parts = text.split(' ')
  if (parts.length > 1 && /^[A-Za-z]+$/.test(parts[0])) {
    const rest = parts.slice(1).join(' ')
    return `${parts[0].toUpperCase()} ${normalizePathEntry(rest)}`
  }
  return normalizePathEntry(text)
}

/**
 * 与 SDK 配置校验同口径的逐项检查。返回 { ok, parsed, normalized, issues, stats }。
 * ok=true 表示没有 error 级问题；warn / info 不影响导入。
 */
export function validateMockConfigText(text) {
  const issues = []
  const push = (level, code, field, message) => issues.push({ level, code, field, message })
  const rawText = typeof text === 'string' ? text : ''

  if (!rawText.trim()) {
    push('error', 'EMPTY', '', '请先粘贴或选择 mock.config.json 内容')
    return { ok: false, parsed: null, normalized: null, issues, stats: failedStats(issues) }
  }
  if (new TextEncoder().encode(rawText).length > MAX_CONFIG_BYTES) {
    push('warn', 'TOO_LARGE', '', '配置超过 512KB：正常接入配置只有十几行，确认没有粘错文件')
  }

  let parsed
  try {
    parsed = JSON.parse(rawText)
  } catch (error) {
    push('error', 'INVALID_JSON', '', `不是合法 JSON：${error.message}`)
    return { ok: false, parsed: null, normalized: null, issues, stats: failedStats(issues) }
  }
  if (!isPlainObject(parsed)) {
    push('error', 'NOT_OBJECT', '', '根节点必须是 JSON 对象（{ ... }），SDK 只读取对象形式的配置')
    return { ok: false, parsed: null, normalized: null, issues, stats: failedStats(issues) }
  }

  for (const key of Object.keys(parsed)) {
    if (!CONFIG_ALLOWED_FIELDS.includes(key)) {
      push('warn', 'UNKNOWN_FIELD', key, `未知字段 ${key}：SDK 会忽略它，检查是否拼错（如 excludePath → excludePaths）`)
    }
  }

  for (const key of ['enabled', 'devGuards', 'fallbackOn404', 'fallbackOnMiss', 'waitForPlatform', 'forwardSensitiveHeaders']) {
    if (parsed[key] !== undefined && typeof parsed[key] !== 'boolean') {
      const level = key === 'enabled' ? 'error' : 'warn'
      const code = key === 'enabled' ? 'ENABLED_NOT_BOOLEAN' : 'BOOLEAN_NOT_BOOLEAN'
      push(level, code, key, `${key} 应为 true / false，当前是 ${JSON.stringify(parsed[key])}：SDK 会按 ${Boolean(parsed[key])} 处理`)
    }
  }

  const enabled = parsed.enabled === undefined ? false : Boolean(parsed.enabled)
  const projectCode = typeof parsed.projectCode === 'string' ? parsed.projectCode.trim() : ''
  const envCode = typeof parsed.envCode === 'string' ? parsed.envCode.trim() : ''
  for (const [field, rawValue, value] of [['projectCode', parsed.projectCode, projectCode], ['envCode', parsed.envCode, envCode]]) {
    if (rawValue !== undefined && rawValue !== null && typeof rawValue !== 'string') {
      push('warn', 'SCOPE_NOT_STRING', field, `${field} 必须是字符串，当前 ${JSON.stringify(rawValue)} 会被 SDK 当成空值`)
    } else if (rawValue !== undefined && rawValue !== null && rawValue !== value) {
      push('info', 'SCOPE_TRIMMED', field, `${field} 首尾空白会被去掉：${JSON.stringify(rawValue)} → ${JSON.stringify(value)}`)
    }
  }

  // paths
  let normalizedPaths = []
  if (parsed.paths !== undefined && !Array.isArray(parsed.paths)) {
    push('error', 'PATHS_NOT_ARRAY', 'paths', 'paths 必须是字符串数组（如 ["/api/pay/**"]），SDK 会忽略非数组值')
  } else if (Array.isArray(parsed.paths)) {
    const seen = new Set()
    parsed.paths.forEach((entry, index) => {
      if (typeof entry !== 'string') {
        push('warn', 'PATH_NOT_STRING', `paths[${index}]`, `paths[${index}] 不是字符串（${JSON.stringify(entry)}），会被忽略`)
        return
      }
      const trimmed = entry.trim()
      if (!trimmed) {
        push('warn', 'PATH_EMPTY', `paths[${index}]`, `paths[${index}] 为空字符串，会被忽略`)
        return
      }
      if (!trimmed.startsWith('/')) {
        push('info', 'PATH_NORMALIZED', `paths[${index}]`, `${trimmed} 缺少前导斜杠，SDK 会按 /${trimmed} 处理`)
      }
      const canonical = trimmed.startsWith('/') ? trimmed : `/${trimmed}`
      if (seen.has(canonical)) {
        push('info', 'PATH_DUPLICATE', 'paths', `${canonical} 重复出现，SDK 会去重`)
      }
      seen.add(canonical)
    })
    normalizedPaths = normalizePathList(parsed.paths)
  }
  const catchAll = normalizedPaths.filter(isRootCatchAll)
  if (catchAll.length) {
    push(
      'error',
      'CATCH_ALL_PATH',
      'paths',
      `paths 不支持根级通配 ${catchAll.join(', ')}（会连开发服务器自身的 /@vite、/src、/node_modules 与全部业务请求一起拦截）；请写具体前缀，例如 /api/pay/**`
    )
  }

  // excludePaths（别名 exclude）
  const rawExclude = parsed.excludePaths !== undefined ? parsed.excludePaths : parsed.exclude
  let normalizedExclude = []
  if (rawExclude !== undefined && !Array.isArray(rawExclude)) {
    push('warn', 'EXCLUDE_NOT_ARRAY', parsed.excludePaths !== undefined ? 'excludePaths' : 'exclude', 'excludePaths 必须是字符串数组，SDK 会忽略非数组值')
  } else if (Array.isArray(rawExclude)) {
    rawExclude.forEach((entry, index) => {
      if (typeof entry !== 'string' || !entry.trim()) {
        push('warn', 'EXCLUDE_INVALID', `excludePaths[${index}]`, `excludePaths[${index}] 不是有效路径（${JSON.stringify(entry)}），会被忽略`)
        return
      }
      if (!entry.trim().startsWith('/')) {
        push('info', 'EXCLUDE_NORMALIZED', `excludePaths[${index}]`, `${entry.trim()} 缺少前导斜杠，SDK 会按 /${entry.trim()} 处理`)
      }
    })
    normalizedExclude = normalizePathList(rawExclude)
  }

  // refreshIntervalMs
  let refreshIntervalMs = 30000
  if (parsed.refreshIntervalMs !== undefined) {
    const parsedInterval = Number(parsed.refreshIntervalMs)
    refreshIntervalMs = Number.isFinite(parsedInterval) && parsedInterval > 0 ? Math.floor(parsedInterval) : 0
    if (!Number.isFinite(parsedInterval) || parsedInterval <= 0) {
      push('warn', 'REFRESH_INVALID', 'refreshIntervalMs', 'refreshIntervalMs 应为正数（毫秒），SDK 会置为 0：不再定期拉平台答案，路径以本地 paths 为准')
    }
  }

  // readyTimeoutMs
  let readyTimeoutMs = 1500
  if (parsed.readyTimeoutMs !== undefined) {
    const parsedTimeout = Number(parsed.readyTimeoutMs)
    if (!Number.isFinite(parsedTimeout) || parsedTimeout <= 0) {
      readyTimeoutMs = 0
      push('warn', 'READY_TIMEOUT_INVALID', 'readyTimeoutMs', 'readyTimeoutMs 应为正数（毫秒），SDK 会置为 0：不等待平台答案就发业务请求')
    } else {
      readyTimeoutMs = Math.floor(parsedTimeout)
      if (readyTimeoutMs > READY_TIMEOUT_MAX) {
        readyTimeoutMs = READY_TIMEOUT_MAX
        push('warn', 'READY_TIMEOUT_CAPPED', 'readyTimeoutMs', `readyTimeoutMs 最大 ${READY_TIMEOUT_MAX}，当前 ${parsedTimeout} 会被截断为 ${READY_TIMEOUT_MAX}`)
      }
    }
  }

  // 作用域必填
  if (enabled) {
    if (!projectCode || !envCode) {
      push('error', 'MISSING_SCOPE', 'projectCode', 'enabled=true 时必须填写 projectCode 和 envCode（SDK 校验会直接拒绝启动）')
    }
    if (normalizedPaths.length === 0 && refreshIntervalMs <= 0) {
      push('error', 'NO_ROUTES', 'paths', 'enabled=true 时要么填 paths，要么设置 refreshIntervalMs>0 由平台下发路径')
    }
    if (!Array.isArray(parsed.paths) && parsed.paths === undefined && refreshIntervalMs > 0) {
      push('info', 'NO_LOCAL_PATHS', 'paths', '未写 paths：完全依赖启动时从平台拉取，平台不可达时不会有任何拦截')
    }
  } else {
    push('info', 'DISABLED', 'enabled', 'enabled=false：SDK 不拦截任何请求（默认值，本地实验或尚未接入时正常）')
  }

  // caseName / cases
  const rawCaseName = parsed.caseName !== undefined ? parsed.caseName : parsed.case
  const caseNameError = caseNameProblem(rawCaseName)
  if (caseNameError) {
    push('error', 'INVALID_CASE_NAME', 'caseName', caseNameError)
  }
  const normalizedCases = {}
  const rawCases = parsed.cases
  if (rawCases !== undefined && rawCases !== null && !isPlainObject(rawCases)) {
    push('warn', 'CASES_NOT_OBJECT', 'cases', 'cases 应为对象（如 {"POST /api/pay": "declined"}），SDK 会忽略它')
  } else if (isPlainObject(rawCases)) {
    for (const [rawKey, rawValue] of Object.entries(rawCases)) {
      const key = caseKeyNormalized(rawKey)
      if (!key) {
        push('warn', 'CASE_KEY_EMPTY', 'cases', `cases 里的键 "${rawKey}" 会规范化为空，该条被忽略`)
        continue
      }
      if (key !== String(rawKey).trim().replace(/\s+/g, ' ')) {
        push('info', 'CASE_KEY_NORMALIZED', `cases["${rawKey}"]`, `cases 键会规范化为 "${key}"`)
      }
      const nameError = caseNameProblem(rawValue, `cases["${rawKey}"]`)
      if (nameError) {
        push('error', 'INVALID_CASE_NAME', `cases["${rawKey}"]`, nameError)
        continue
      }
      const name = typeof rawValue === 'string' ? rawValue.trim() : ''
      if (name) {
        normalizedCases[key] = name
      } else {
        push('warn', 'CASE_VALUE_EMPTY', `cases["${rawKey}"]`, `cases["${rawKey}"] 的值为空：该接口不钉 Case（会回落到 caseName）`)
      }
    }
  }

  // platformBase
  let platformBase = ''
  if (parsed.platformBase !== undefined && parsed.platformBase !== null) {
    if (typeof parsed.platformBase !== 'string') {
      push('warn', 'PLATFORM_BASE_INVALID', 'platformBase', 'platformBase 应为字符串，如 http://127.0.0.1:8081；留空表示同源')
    } else {
      platformBase = parsed.platformBase.trim().replace(/\/+$/, '')
      if (platformBase && !/^https?:\/\//i.test(platformBase)) {
        push('warn', 'PLATFORM_BASE_INVALID', 'platformBase', `platformBase "${platformBase}" 不是 http(s) 地址，SDK 拉配置会失败`)
      }
    }
  }

  // allowedHosts / allowedOrigins
  if (parsed.allowedHosts !== undefined && !Array.isArray(parsed.allowedHosts)) {
    push('warn', 'ALLOWED_HOSTS_INVALID', 'allowedHosts', 'allowedHosts 应为字符串数组，SDK 会忽略它')
  }
  if (parsed.allowedOrigins !== undefined) {
    if (!Array.isArray(parsed.allowedOrigins)) {
      push('warn', 'ALLOWED_ORIGINS_INVALID', 'allowedOrigins', 'allowedOrigins 应为字符串数组，SDK 会忽略它')
    } else {
      parsed.allowedOrigins.forEach((entry, index) => {
        if (typeof entry !== 'string' || !entry.trim()) {
          push('warn', 'ALLOWED_ORIGINS_INVALID', `allowedOrigins[${index}]`, `allowedOrigins[${index}] 不是有效 origin，会被忽略`)
          return
        }
        try {
          const origin = new URL(entry.trim()).origin
          if (!/^https?:/.test(origin)) {
            push('warn', 'ALLOWED_ORIGINS_INVALID', `allowedOrigins[${index}]`, `allowedOrigins[${index}] 不是 http(s) origin`)
          }
        } catch (error) {
          push('warn', 'ALLOWED_ORIGINS_INVALID', `allowedOrigins[${index}]`, `allowedOrigins[${index}] "${entry}" 不是合法 URL，SDK 会按原样比较，通常匹配不到`)
        }
      })
    }
  }

  // 风险提示
  const configToken = typeof parsed.configToken === 'string' ? parsed.configToken.trim() : ''
  if (configToken) {
    push('warn', 'CONFIG_TOKEN_PRESENT', 'configToken', '包含只读配置令牌 configToken：不要提交到 Git、不要打进 bundle（确认 .gitignore 已忽略 mock.config.json）')
  } else if (parsed.configToken !== undefined && parsed.configToken !== '' && parsed.configToken !== null) {
    push('warn', 'CONFIG_TOKEN_INVALID', 'configToken', 'configToken 应为字符串，SDK 会当成空值（认证模式下拉配置会 401）')
  }
  if (parsed.devGuards === false) {
    push('warn', 'DEV_GUARDS_OFF', 'devGuards', 'devGuards=false：已关闭开发守卫，生产构建与非本机域名也会拦截请求；只在临时排查时用')
  }
  if (parsed.forwardSensitiveHeaders === true) {
    push('warn', 'SENSITIVE_HEADERS_FORWARDED', 'forwardSensitiveHeaders', 'forwardSensitiveHeaders=true：authorization / cookie 等真实凭证会发给 mock 平台')
  }
  if (parsed.fallbackOn404 === false || (parsed.fallbackOn404 === undefined && parsed.fallbackOnMiss === false)) {
    push('info', 'NO_FALLBACK', 'fallbackOn404', 'fallbackOn404=false：未命中（404 / X-Mock-Result: MISS）不会回退真实后端')
  }
  if (parsed.waitForPlatform === false) {
    push('warn', 'NO_WAIT_PLATFORM', 'waitForPlatform', 'waitForPlatform=false：首个业务请求可能早于平台答案到达，先绕过了 mock')
  }

  const normalized = {
    enabled,
    projectCode,
    envCode,
    caseName: caseNameError ? '' : cleanText(rawCaseName),
    cases: normalizedCases,
    paths: normalizedPaths,
    excludePaths: normalizedExclude,
    platformBase,
    refreshIntervalMs,
    fallbackOn404: parsed.fallbackOn404 === undefined && parsed.fallbackOnMiss === undefined
      ? true
      : Boolean(parsed.fallbackOn404 ?? parsed.fallbackOnMiss),
    devGuards: parsed.devGuards === undefined ? true : Boolean(parsed.devGuards),
    allowedHosts: Array.isArray(parsed.allowedHosts) ? parsed.allowedHosts.filter((item) => typeof item === 'string' && item.trim()).map((item) => item.trim()) : [],
    allowedOrigins: Array.isArray(parsed.allowedOrigins) ? parsed.allowedOrigins.filter((item) => typeof item === 'string' && item.trim()).map((item) => item.trim()) : [],
    forwardSensitiveHeaders: parsed.forwardSensitiveHeaders === undefined ? false : Boolean(parsed.forwardSensitiveHeaders),
    configToken,
    waitForPlatform: parsed.waitForPlatform === undefined ? true : Boolean(parsed.waitForPlatform),
    readyTimeoutMs
  }

  const ok = !issues.some((issue) => issue.level === 'error')
  return {
    ok,
    parsed,
    normalized,
    issues,
    stats: {
      errorCount: issues.filter((issue) => issue.level === 'error').length,
      warnCount: issues.filter((issue) => issue.level === 'warn').length,
      infoCount: issues.filter((issue) => issue.level === 'info').length,
      pathCount: normalizedPaths.length,
      excludeCount: normalizedExclude.length,
      caseCount: Object.keys(normalizedCases).length,
      enabled,
      hasToken: Boolean(configToken)
    }
  }
}

function failedStats(issues) {
  return {
    errorCount: issues.filter((issue) => issue.level === 'error').length,
    warnCount: issues.filter((issue) => issue.level === 'warn').length,
    infoCount: issues.filter((issue) => issue.level === 'info').length,
    pathCount: 0,
    excludeCount: 0,
    caseCount: 0,
    enabled: false,
    hasToken: false
  }
}

function mergePlatformPaths(answer) {
  const accepted = []
  const rejected = []
  const seen = new Set()
  for (const raw of [...(answer?.paths || []), ...(answer?.patterns || [])]) {
    const path = normalizePathEntry(raw)
    if (!path) continue
    if (isRootCatchAll(path)) {
      rejected.push(path)
    } else if (!seen.has(path)) {
      seen.add(path)
      accepted.push(path)
    }
  }
  return { accepted, rejected }
}

/** 配置里的路径条目（可含通配）是否覆盖某个平台路径。用于判断「平台有、配置没拦截」。 */
export function configPathCovers(entry, path) {
  const pattern = normalizePathEntry(entry)
  const target = normalizePathEntry(path)
  if (!pattern || !target) return false
  if (pattern === target) return true
  const patternSegments = pattern.split('/').filter(Boolean)
  const targetSegments = target.split('/').filter(Boolean)
  let pi = 0
  let ti = 0
  while (pi < patternSegments.length) {
    const segment = patternSegments[pi]
    if (segment === '**') {
      return true
    }
    if (ti >= targetSegments.length) return false
    if (segment === '*') {
      pi += 1
      ti += 1
      continue
    }
    if (/^\{[^{}]+\}$/.test(segment)) {
      pi += 1
      ti += 1
      continue
    }
    if (segment !== targetSegments[ti]) return false
    pi += 1
    ti += 1
  }
  return ti === targetSegments.length
}

/**
 * 校验结果与平台当前答案对齐。
 * 返回 { status: 'aligned' | 'attention' | 'blocked' | 'unchecked', rows: [{key, level, title, detail}], missingPaths, extraPaths, platformPathCount, configPathCount }
 */
export function diffMockConfig({ config, platformAnswer, projectCode = '', envCode = '' } = {}) {
  const rows = []
  const push = (level, key, title, detail) => rows.push({ key, level, title, detail })
  const normalized = config || {}
  const configEnabled = normalized.enabled === true
  const configPaths = Array.isArray(normalized.paths) ? normalized.paths : []
  const refreshMs = Number(normalized.refreshIntervalMs) || 0
  const pageProject = cleanText(projectCode)
  const pageEnv = cleanText(envCode)
  const cfgProject = cleanText(normalized.projectCode)
  const cfgEnv = cleanText(normalized.envCode)

  if (configEnabled) {
    if (pageProject && cfgProject && cfgProject !== pageProject) {
      push('warn', 'SCOPE_PROJECT_MISMATCH', '项目不一致', `配置指向项目 ${cfgProject}，本页当前是 ${pageProject}：导入本项目的配置请改 projectCode`)
    }
    if (pageEnv && cfgEnv && cfgEnv !== pageEnv) {
      push('warn', 'SCOPE_ENV_MISMATCH', '环境不一致', `配置指向环境 ${cfgEnv}，本页当前是 ${pageEnv}：换环境只改 envCode，dev server 不用重启`)
    }
    if (pageProject && cfgProject && cfgProject === pageProject && pageEnv && cfgEnv === pageEnv) {
      push('ok', 'SCOPE_MATCH', '作用域一致', `projectCode=${cfgProject}，envCode=${cfgEnv}，与本页选中作用域相同`)
    }
  } else {
    push('info', 'CONFIG_DISABLED', '本地未开启', '配置 enabled=false：SDK 不拦截任何请求，平台路径对齐仅作参考')
  }

  let missingPaths = []
  let extraPaths = []
  let platformPathCount = 0

  if (!platformAnswer) {
    push('info', 'PLATFORM_UNKNOWN', '平台答案未读取', '平台 /api/mock-client/config 还没返回，暂时无法对齐路径')
  } else if (platformAnswer.enabled === false) {
    push(
      'warn',
      'PLATFORM_DISABLED',
      '平台未开启 mock',
      `平台对该作用域返回 enabled=false${platformAnswer.message ? `（${platformAnswer.message}）` : ''}：即使本地 enabled=true，也拿不到路径与规则`
    )
  } else {
    const merged = mergePlatformPaths(platformAnswer)
    platformPathCount = merged.accepted.length
    if (merged.rejected.length) {
      push('warn', 'PLATFORM_CATCH_ALL', '平台答案含根级通配', `平台下发了根级通配 ${merged.rejected.join(', ')}，已拒绝写入配置`)
    }
    if (platformPathCount > 0 && configEnabled) {
      missingPaths = merged.accepted.filter((path) => !configPaths.some((entry) => configPathCovers(entry, path)))
      if (missingPaths.length === 0) {
        push('ok', 'PATHS_COVERED', '平台路径已全部覆盖', `平台当前下发 ${platformPathCount} 条路径，配置里的 paths 全部覆盖`)
      } else if (refreshMs > 0) {
        push(
          'warn',
          'PATHS_MISSING',
          '有平台路径不在本地白名单',
          `${missingPaths.length} 条平台路径未被配置的 paths 覆盖（${missingPaths.join('、')}）：启动时若平台答案未到，这些请求会直通真实后端；已有 refreshIntervalMs=${refreshMs}，答案到达后按平台刷新`
        )
      } else {
        push(
          'error',
          'PATHS_MISSING_NO_REFRESH',
          '平台路径缺失且刷新已关闭',
          `${missingPaths.join('、')} 未写进 paths，且 refreshIntervalMs=${refreshMs} 不会向平台刷新：这些接口永远不会被 mock 拦截`
        )
      }
    }
    if (configEnabled) {
      const platformAll = merged.accepted
      extraPaths = configPaths.filter((entry) => !platformAll.some((path) => configPathCovers(entry, path) || configPathCovers(path, entry)))
      if (extraPaths.length) {
        push(
          'info',
          'PATHS_EXTRA',
          '本地多出的白名单',
          `${extraPaths.join('、')} 在平台当前没有对应路径：请求会先被拦截，平台返回 MISS 后按 fallbackOn404 回退真实后端`
        )
      }
    }
    if (platformPathCount === 0 && configEnabled) {
      push('info', 'PLATFORM_NO_PATHS', '平台暂无路径', '该环境还没有「已启用且未过期」的 HTTP 规则，平台答案里 paths 为空；本地 paths 仍作兜底')
    }
  }

  const errorCount = rows.filter((row) => row.level === 'error').length
  const attentionCount = rows.filter((row) => row.level === 'warn').length
  const status = errorCount > 0 ? 'blocked' : attentionCount > 0 ? 'attention' : 'aligned'
  return {
    status,
    rows,
    missingPaths,
    extraPaths,
    platformPathCount,
    configPathCount: configPaths.length
  }
}

/** 校验结果的徽标与一句话总结。 */
export function importSummary(validation, diff) {
  if (!validation) {
    return { tone: 'neutral', label: '待校验', text: '粘贴或选择 mock.config.json 后点「校验并对齐」' }
  }
  const { errorCount, warnCount, infoCount, pathCount } = validation.stats || {}
  if (!validation.parsed) {
    return { tone: 'danger', label: '不是合法配置', text: `发现 ${errorCount || 1} 个错误，修正后才能导入` }
  }
  if (!validation.ok) {
    return {
      tone: 'danger',
      label: '校验未通过',
      text: `${errorCount} 个错误 · ${warnCount} 条提醒 · ${infoCount} 条说明；错误项对齐 SDK 校验，必须修正`
    }
  }
  const base = `校验通过 · ${pathCount} 条路径 · ${warnCount} 条提醒 · ${infoCount} 条说明`
  if (diff?.status === 'blocked') {
    return { tone: 'danger', label: '与平台不一致', text: `${base}；与平台对齐时有 ${diff.rows.filter((row) => row.level === 'error').length} 个阻塞项` }
  }
  if (diff?.status === 'attention') {
    return { tone: 'warn', label: '可导入，有提醒', text: `${base}；与平台对齐有 ${diff.rows.filter((row) => row.level === 'warn').length} 条提醒` }
  }
  return { tone: 'ok', label: '校验通过', text: `${base}；与平台当前答案一致` }
}

export function formatNormalizedConfig(normalized) {
  return normalized ? `${JSON.stringify(normalized, null, 2)}\n` : ''
}
