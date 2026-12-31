import { describe, expect, it } from 'vitest'
import {
  configPathCovers,
  diffMockConfig,
  formatNormalizedConfig,
  importSummary,
  isRootCatchAll,
  validateMockConfigText
} from './mockConfigImport'

const GOOD = {
  enabled: true,
  projectCode: 'shop',
  envCode: 'dev',
  paths: ['/api/pay/**', '/api/user'],
  refreshIntervalMs: 30000
}

function codes(result, level) {
  return result.issues.filter((issue) => !level || issue.level === level).map((issue) => issue.code)
}

describe('validateMockConfigText', () => {
  it('accepts a good config and produces normalized preview', () => {
    const result = validateMockConfigText(JSON.stringify(GOOD))
    expect(result.ok).toBe(true)
    expect(codes(result, 'error')).toEqual([])
    expect(result.normalized.paths).toEqual(['/api/pay/**', '/api/user'])
    expect(result.normalized.refreshIntervalMs).toBe(30000)
    expect(result.normalized.readyTimeoutMs).toBe(1500)
    expect(result.stats.pathCount).toBe(2)
    expect(result.stats.enabled).toBe(true)
    expect(formatNormalizedConfig(result.normalized)).toContain('"projectCode": "shop"')
  })

  it('reports empty, invalid JSON and non-object roots', () => {
    expect(validateMockConfigText('   ').issues[0]).toMatchObject({ level: 'error', code: 'EMPTY' })
    const bad = validateMockConfigText('{"enabled": true,')
    expect(bad.ok).toBe(false)
    expect(codes(bad)).toEqual(['INVALID_JSON'])
    expect(bad.stats.errorCount).toBe(1)
    const arr = validateMockConfigText('[1,2]')
    expect(codes(arr)).toEqual(['NOT_OBJECT'])
    expect(arr.parsed).toBeNull()
  })

  it('mirrors SDK errors: missing scope, catch-all path, no routes, bad case name', () => {
    const missing = validateMockConfigText(JSON.stringify({ enabled: true, paths: ['/api/**'] }))
    expect(missing.ok).toBe(false)
    expect(codes(missing, 'error')).toContain('MISSING_SCOPE')

    const catchAll = validateMockConfigText(JSON.stringify({ ...GOOD, paths: ['/**', '/api/pay', '{tenant}/api'] }))
    expect(catchAll.ok).toBe(false)
    expect(codes(catchAll, 'error')).toContain('CATCH_ALL_PATH')
    expect(catchAll.issues.find((i) => i.code === 'CATCH_ALL_PATH').message).toContain('/**')

    const noRoutes = validateMockConfigText(JSON.stringify({ enabled: true, projectCode: 'p', envCode: 'e', refreshIntervalMs: 0 }))
    expect(codes(noRoutes, 'error')).toContain('NO_ROUTES')

    const badCase = validateMockConfigText(JSON.stringify({ ...GOOD, caseName: '超时' }))
    expect(codes(badCase, 'error')).toContain('INVALID_CASE_NAME')
    const longCase = validateMockConfigText(JSON.stringify({ ...GOOD, caseName: 'a'.repeat(65) }))
    expect(codes(longCase, 'error')).toContain('INVALID_CASE_NAME')
  })

  it('treats enabled as a non-boolean as an error because SDK would coerce it to true', () => {
    const result = validateMockConfigText(JSON.stringify({ ...GOOD, enabled: 'false' }))
    expect(result.ok).toBe(false)
    expect(codes(result, 'error')).toContain('ENABLED_NOT_BOOLEAN')
    // Boolean("false") 为 true，所以其余必填照旧检查
    const missing = validateMockConfigText(JSON.stringify({ enabled: 'false' }))
    expect(codes(missing, 'error')).toEqual(expect.arrayContaining(['ENABLED_NOT_BOOLEAN', 'MISSING_SCOPE']))
  })

  it('flags warnings: unknown fields, token, guards off, cap, invalid lists', () => {
    const result = validateMockConfigText(JSON.stringify({
      ...GOOD,
      excludePath: ['/api/skip'],
      configToken: 'secret-token',
      devGuards: false,
      forwardSensitiveHeaders: true,
      waitForPlatform: false,
      readyTimeoutMs: 99999,
      refreshIntervalMs: 'abc',
      fallbackOn404: false,
      paths: ['api/pay', 'api/pay', '', 12],
      excludePaths: [3, ' /api/skip ']
    }))
    expect(result.ok).toBe(true)
    const warnCodes = codes(result, 'warn')
    expect(warnCodes).toEqual(expect.arrayContaining([
      'UNKNOWN_FIELD', 'CONFIG_TOKEN_PRESENT', 'DEV_GUARDS_OFF', 'SENSITIVE_HEADERS_FORWARDED',
      'NO_WAIT_PLATFORM', 'READY_TIMEOUT_CAPPED', 'REFRESH_INVALID', 'PATH_NOT_STRING', 'PATH_EMPTY', 'EXCLUDE_INVALID'
    ]))
    expect(codes(result, 'info')).toEqual(expect.arrayContaining(['PATH_NORMALIZED', 'PATH_DUPLICATE', 'NO_FALLBACK']))
    expect(result.normalized.paths).toEqual(['/api/pay'])
    expect(result.normalized.readyTimeoutMs).toBe(10000)
    expect(result.normalized.refreshIntervalMs).toBe(0)
    expect(result.normalized.excludePaths).toEqual(['/api/skip'])
    expect(result.normalized.cases).toEqual({})
  })

  it('reports path list type errors and case map normalization', () => {
    const result = validateMockConfigText(JSON.stringify({
      ...GOOD,
      paths: '/api/**',
      refreshIntervalMs: 0,
      cases: { 'post   /api/pay': 'declined', 'GET /api/x': 'bad name!', ' ': 'ok' }
    }))
    expect(result.ok).toBe(false)
    expect(codes(result, 'error')).toEqual(expect.arrayContaining(['PATHS_NOT_ARRAY', 'NO_ROUTES', 'INVALID_CASE_NAME']))
    const okCase = validateMockConfigText(JSON.stringify({ ...GOOD, cases: { 'post   /api/pay': 'declined' } }))
    expect(okCase.ok).toBe(true)
    expect(okCase.normalized.cases).toEqual({ 'POST /api/pay': 'declined' })
    expect(codes(okCase, 'info')).toContain('CASE_KEY_NORMALIZED')
  })

  it('handles disabled config with manual and invalid values', () => {
    const disabled = validateMockConfigText(JSON.stringify({ enabled: false }))
    expect(disabled.ok).toBe(true)
    expect(codes(disabled, 'info')).toContain('DISABLED')
    const invalidMisc = validateMockConfigText(JSON.stringify({
      enabled: false,
      projectCode: 12,
      platformBase: 'not-a-url',
      allowedHosts: 'x',
      allowedOrigins: ['not a url', 'ftp://x.test'],
      configToken: 123,
      caseName: 'bad name'
    }))
    expect(codes(invalidMisc, 'error').sort()).toEqual(['INVALID_CASE_NAME'])
    const warns = codes(invalidMisc, 'warn')
    expect(warns).toEqual(expect.arrayContaining([
      'SCOPE_NOT_STRING', 'PLATFORM_BASE_INVALID', 'ALLOWED_HOSTS_INVALID',
      'ALLOWED_ORIGINS_INVALID', 'CONFIG_TOKEN_INVALID'
    ]))
  })
})

describe('diffMockConfig', () => {
  const platform = { enabled: true, paths: ['/api/pay/orders', '/api/user'], patterns: ['/api/pay/**'] }

  it('marks aligned configs when scope matches and paths cover platform', () => {
    const validation = validateMockConfigText(JSON.stringify(GOOD))
    const diff = diffMockConfig({ config: validation.normalized, platformAnswer: platform, projectCode: 'shop', envCode: 'dev' })
    expect(diff.status).toBe('aligned')
    expect(diff.missingPaths).toEqual([])
    expect(diff.extraPaths).toEqual([])
    expect(diff.platformPathCount).toBe(3)
    expect(diff.rows[0].key).toBe('SCOPE_MATCH')
    expect(importSummary(validation, diff)).toMatchObject({ tone: 'ok', label: '校验通过' })
  })

  it('reports missing and extra paths with different severity by refreshIntervalMs', () => {
    const config = { ...GOOD, paths: ['/api/pay/**', '/api/legacy'], refreshIntervalMs: 0 }
    const diff = diffMockConfig({ config, platformAnswer: platform, projectCode: 'shop', envCode: 'dev' })
    expect(diff.missingPaths).toEqual(['/api/user'])
    expect(diff.extraPaths).toEqual(['/api/legacy'])
    expect(diff.rows.map((row) => row.key)).toEqual(expect.arrayContaining(['PATHS_MISSING_NO_REFRESH', 'PATHS_EXTRA']))
    expect(diff.status).toBe('blocked')

    const withRefresh = diffMockConfig({ config: { ...config, refreshIntervalMs: 30000 }, platformAnswer: platform, projectCode: 'shop', envCode: 'dev' })
    expect(withRefresh.status).toBe('attention')
    const row = withRefresh.rows.find((item) => item.key === 'PATHS_MISSING')
    expect(row.message || row.detail).toContain('/api/user')
    expect(importSummary(validateMockConfigText(JSON.stringify({ ...GOOD, paths: ['/api/pay/**', '/api/legacy'] })), withRefresh))
      .toMatchObject({ tone: 'warn', label: '可导入，有提醒' })
  })

  it('flags scope mismatch, disabled platform, platform catch-all and unknown platform', () => {
    const mismatch = diffMockConfig({ config: { ...GOOD, envCode: 'prod' }, platformAnswer: platform, projectCode: 'shop', envCode: 'dev' })
    expect(mismatch.status).toBe('attention')
    expect(mismatch.rows.map((row) => row.key)).toContain('SCOPE_ENV_MISMATCH')

    const disabledPlatform = diffMockConfig({
      config: GOOD,
      platformAnswer: { enabled: false, message: '该环境标记为生产环境，平台不会下发 mock 路径' },
      projectCode: 'shop',
      envCode: 'dev'
    })
    expect(disabledPlatform.status).toBe('attention')
    expect(disabledPlatform.rows.find((row) => row.key === 'PLATFORM_DISABLED').detail).toContain('生产环境')

    const catchAll = diffMockConfig({
      config: GOOD,
      platformAnswer: { enabled: true, paths: ['/api/user'], patterns: ['/**'] },
      projectCode: 'shop',
      envCode: 'dev'
    })
    expect(catchAll.rows.map((row) => row.key)).toContain('PLATFORM_CATCH_ALL')

    const unknown = diffMockConfig({ config: GOOD, platformAnswer: null, projectCode: 'shop', envCode: 'dev' })
    expect(unknown.rows.map((row) => row.key)).toContain('PLATFORM_UNKNOWN')
    expect(unknown.status).toBe('aligned')
  })

  it('notes disabled local config and empty platform paths', () => {
    const disabled = diffMockConfig({ config: { enabled: false, paths: [] }, platformAnswer: platform, projectCode: 'shop', envCode: 'dev' })
    expect(disabled.rows.map((row) => row.key)).toContain('CONFIG_DISABLED')
    expect(disabled.missingPaths).toEqual([])
    const emptyPlatform = diffMockConfig({ config: GOOD, platformAnswer: { enabled: true, paths: [], patterns: [] }, projectCode: 'shop', envCode: 'dev' })
    expect(emptyPlatform.rows.map((row) => row.key)).toContain('PLATFORM_NO_PATHS')
    expect(importSummary(null, null)).toMatchObject({ tone: 'neutral', label: '待校验' })
  })
})

describe('configPathCovers', () => {
  it('matches exact, wildcard segments, ** and variables', () => {
    expect(configPathCovers('/api/pay', 'api/pay')).toBe(true)
    expect(configPathCovers('/api/pay/**', '/api/pay/orders/1')).toBe(true)
    expect(configPathCovers('/api/*/orders', '/api/u1/orders')).toBe(true)
    expect(configPathCovers('/api/{tenant}/pay', '/api/acme/pay')).toBe(true)
    expect(configPathCovers('/api/pay/*', '/api/pay/orders/1')).toBe(false)
    expect(configPathCovers('/api/other/**', '/api/pay/orders')).toBe(false)
    expect(configPathCovers('', '/api/pay')).toBe(false)
  })

  it('isRootCatchAll mirrors SDK semantics', () => {
    expect(isRootCatchAll('/**')).toBe(true)
    expect(isRootCatchAll('*')).toBe(true)
    expect(isRootCatchAll('/{x}')).toBe(true)
    expect(isRootCatchAll('/api/**')).toBe(false)
    expect(isRootCatchAll('')).toBe(false)
  })
})
