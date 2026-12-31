import { test } from 'vitest'
import assert from 'node:assert/strict'
// The whole point of this page is that its snippets are what the SDK actually accepts, so the
// assertions run the real SDK validator instead of a copy of its rules. This import is
// test-only: the shipped console bundle never reaches into the sibling package.
import { DEFAULT_CONFIG, findCatchAllPaths, validateConfig } from '../../../mock-frontend-sdk/src/config.js'
import {
  CONFIG_FIELDS,
  ONBOARD_ROUTES,
  SDK_FRAMEWORKS,
  buildMockConfig,
  classifySdkVersion,
  frameworkTemplate,
  scaffoldCommand,
  entrySnippet,
  fieldRows,
  formatMockConfig,
  installCommand,
  isRootCatchAll,
  mergeRulePaths,
  onboardingChecklist,
  selfCheckCommand,
  statusSnippet,
  viteSnippet
} from './frontendOnboard.js'

const answer = {
  enabled: true,
  projectCode: 'trade',
  envCode: 'dev',
  paths: ['/api/pay/query', '/api/orders'],
  patterns: ['/api/refund/**']
}

test('the generated config passes the SDK validator untouched', () => {
  const { config } = buildMockConfig({ projectCode: 'trade', envCode: 'dev', answer })
  const normalized = validateConfig(JSON.parse(formatMockConfig(config)))
  assert.equal(normalized.enabled, true)
  assert.equal(normalized.projectCode, 'trade')
  assert.equal(normalized.envCode, 'dev')
  assert.deepEqual(normalized.paths, ['/api/pay/query', '/api/orders', '/api/refund/**'])
  // 安全默认值：同源、MISS 回退、dev 守卫、不转发敏感头。
  assert.equal(normalized.platformBase, '')
  assert.equal(normalized.fallbackOn404, true)
  assert.equal(normalized.devGuards, true)
  assert.equal(normalized.forwardSensitiveHeaders, false)
  assert.equal(normalized.waitForPlatform, true)
})

test('an empty or failed platform answer still produces a valid config', () => {
  // No rules yet must not produce a config the SDK rejects: refreshIntervalMs>0 means the
  // whitelist comes from the platform, so paths may legally stay empty.
  const { config } = buildMockConfig({ projectCode: 'DEMO', envCode: 'dev', answer: null })
  assert.deepEqual(config.paths, [])
  assert.deepEqual(validateConfig(config).paths, [])
  assert.doesNotThrow(() => validateConfig(JSON.parse(formatMockConfig(config))))
})

test('root catch-all paths are never pasted into a config', () => {
  const hostile = { paths: ['/', '/*', '/api/pay'], patterns: ['**', '{tenant}/x'] }
  const { config, rejectedCatchAll } = buildMockConfig({
    projectCode: 'DEMO',
    envCode: 'dev',
    answer: hostile
  })
  assert.deepEqual(config.paths, ['/api/pay'])
  assert.deepEqual(rejectedCatchAll.sort(), ['/**', '/{tenant}/x', '/*', '/'].sort())
  assert.deepEqual(findCatchAllPaths(config.paths), [])
  assert.doesNotThrow(() => validateConfig(config))
})

test('the root-level guard agrees with the SDK implementation', () => {
  const cases = [
    ['/api/pay/**', false],
    ['/api/{id}', false],
    ['/', true],
    ['/**', true],
    ['*', true],
    ['{id}/x', true],
    ['', false]
  ]
  for (const [entry, expected] of cases) {
    assert.equal(isRootCatchAll(entry), expected, entry)
  }
})

test('mergeRulePaths dedupes, normalises and keeps platform order', () => {
  const merged = mergeRulePaths({ paths: ['/api/a', 'api/a', '  '], patterns: ['/api/b', '/api/a'] })
  assert.deepEqual(merged.accepted, ['/api/a', '/api/b'])
  assert.deepEqual(merged.rejected, [])
})

test('configToken only appears when the operator typed one', () => {
  const plain = buildMockConfig({ projectCode: 'DEMO', envCode: 'dev', answer }).config
  assert.equal('configToken' in plain, false)
  assert.equal(plain.configToken, undefined)
  const withToken = buildMockConfig({
    projectCode: 'DEMO',
    envCode: 'dev',
    answer,
    configToken: '  read-only-token '
  }).config
  assert.equal(withToken.configToken, 'read-only-token')
  assert.equal(validateConfig(withToken).configToken, 'read-only-token')
})

test('every documented field exists in the SDK with the same default', () => {
  const sdkKeys = Object.keys(DEFAULT_CONFIG)
  // Order in the table follows the generated JSON, not the SDK object, so compare as sets.
  assert.deepEqual(CONFIG_FIELDS.map((field) => field.name).slice().sort(), sdkKeys.slice().sort())
  for (const field of CONFIG_FIELDS) {
    const sdkDefault = DEFAULT_CONFIG[field.name]
    const documented = field.default === "''" ? '' : field.default
    if (Array.isArray(sdkDefault)) {
      assert.equal(documented, '[]', field.name)
    } else if (sdkDefault && typeof sdkDefault === 'object') {
      // Object maps (e.g. `cases`) are documented as the empty map the generator leaves them at.
      assert.equal(documented, '{}', field.name)
      assert.deepEqual(sdkDefault, {}, field.name)
    } else {
      assert.equal(documented, sdkDefault, field.name)
    }
  }
})

test('the field table shows what this page generated, not just the SDK default', () => {
  const { config } = buildMockConfig({
    projectCode: 'trade',
    envCode: 'dev',
    answer,
    configToken: 'tk'
  })
  const rows = fieldRows({ config, platformOrigin: 'http://127.0.0.1:8081' })
  const byName = Object.fromEntries(rows.map((row) => [row.name, row]))
  assert.equal(byName.projectCode.generated, '"trade"')
  assert.equal(byName.paths.generated, '3 条')
  assert.equal(byName.configToken.generated, '已填写（该文件别提交）')
  assert.match(byName.platformBase.note, /127\.0\.0\.1:8081/)
  assert.equal(rows.length, CONFIG_FIELDS.length)
  // Case switching is a local-only choice: the page generates an empty one and says who owns it.
  assert.equal(config.caseName, '')
  assert.equal(byName.caseName.generated, '""（想固定本地 Case 改这一行）')
  assert.match(byName.caseName.note, /第几个响应/)
  assert.equal(byName.cases.generated, '未生成（按接口覆盖时手加）')
})

test('the self-check snippet teaches the in-browser Case switch', () => {
  const snippet = statusSnippet()
  assert.match(snippet, /window\.__mock\.case\(\)/)
  assert.match(snippet, /window\.__mock\.case\('POST \/api\/pay', 'declined'\)/)
  assert.match(snippet, /window\.__mock\.clear\(\)/)
})

test('the SDK route keeps the plugin out of business paths', () => {
  const snippet = viteSnippet({ route: 'sdk', realBackend: 'http://127.0.0.1:9000' })
  assert.match(snippet, /mockPlatformPlugin\(\{ proxyRulePaths: false \}\)/)
  assert.match(snippet, /from 'mock-frontend-sdk\/vite'/)
  assert.match(snippet, /target: 'http:\/\/127\.0\.0\.1:9000'/)
  // A comment reminding the integrator that vite.config.js must be ESM-loadable.
  assert.match(snippet, /vite\.config\.mjs/)
})

test('the plugin route drops proxyRulePaths so the plugin proxies the rules itself', () => {
  const snippet = viteSnippet({ route: 'plugin' })
  assert.match(snippet, /mockPlatformPlugin\(\)/)
  assert.equal(snippet.includes('proxyRulePaths'), false)
  assert.match(snippet, /业务代码一行都不用改/)
})

test('the entry snippet installs once before the first request and awaits ready', () => {
  const snippet = entrySnippet()
  assert.match(snippet, /import \{ installMockClient \} from 'mock-frontend-sdk';/)
  assert.match(snippet, /virtual:mock-platform\/config/)
  assert.match(snippet, /await handle\.ready/)
})

test('the checklist is five steps and carries the real scope in its commands', () => {
  const sdk = onboardingChecklist({ projectCode: 'trade', envCode: 'dev', route: 'sdk', pathCount: 3 })
  assert.equal(sdk.length, 5)
  assert.deepEqual(sdk.map((step) => step.index), [1, 2, 3, 4, 5])
  assert.match(sdk[0].detail, /trade \/ dev/)
  assert.equal(sdk[3].title, '入口最早处安装 SDK（早于首个业务请求）')
  assert.match(sdk[4].command, /^bin\/mockctl frontend check trade --env dev/)

  const plugin = onboardingChecklist({ projectCode: 'trade', envCode: 'dev', route: 'plugin', pathCount: 0 })
  assert.match(plugin[3].title, /业务代码不用改/)
  // An empty whitelist is the most common "why is nothing mocked" case: say so in step 1.
  assert.match(plugin[0].detail, /当前是空的/)
  assert.equal(ONBOARD_ROUTES.length, 2)
})

test('the checklist offers the token flag when a token is in play', () => {
  assert.equal(
    selfCheckCommand('trade', 'dev', 'tk'),
    'bin/mockctl frontend check trade --env dev --config-token <token>'
  )
  assert.equal(selfCheckCommand('', '', ''), 'bin/mockctl frontend check <projectCode> --env <envCode>')
})

test('install command prefers the in-repo package over a registry lookup', () => {
  assert.equal(installCommand('/repo/mock-frontend-sdk/'), 'npm i -D file:/repo/mock-frontend-sdk')
  assert.equal(installCommand(''), 'npm i -D mock-frontend-sdk')
})

test('scaffold command mirrors the CLI flags for each framework', () => {
  assert.equal(
    scaffoldCommand({ projectCode: 'trade', envCode: 'dev' }),
    'npx mock-frontend-sdk init --project trade --env dev --framework vite --route sdk'
  )
  assert.equal(
    scaffoldCommand({ projectCode: 'trade', envCode: 'dev', framework: 'next', route: 'plugin' }),
    'npx mock-frontend-sdk init --project trade --env dev --framework next'
  )
  assert.equal(
    scaffoldCommand({ projectCode: '', envCode: '', framework: 'webpack', platformBase: 'http://10.0.0.5:8081' }),
    'npx mock-frontend-sdk init --project <projectCode> --env <envCode> --framework webpack --platform http://10.0.0.5:8081'
  )
  assert.equal(frameworkTemplate('next'), 'mock.proxy.mjs + mock.next.config.mjs')
  assert.equal(frameworkTemplate('unknown'), 'mock.vite.config.mjs')
  assert.equal(SDK_FRAMEWORKS.length, 3)
})

test('classifySdkVersion mirrors the SDK rules and never reports unknown as up-to-date', () => {
  const release = { latestVersion: '1.2.0', minimumVersion: '1.1.0' }
  assert.equal(classifySdkVersion('', release).status, 'unchecked')
  assert.equal(classifySdkVersion('1.1.0', release).status, 'outdated')
  assert.equal(classifySdkVersion('1.1.0', release).label, '建议升级')
  assert.match(classifySdkVersion('1.1.0', release).message, /npm i -D mock-frontend-sdk@1\.2\.0/)
  assert.equal(classifySdkVersion('1.0.5', release).status, 'unsupported')
  assert.equal(classifySdkVersion('1.0.5', release).tone, 'danger')
  assert.equal(classifySdkVersion('1.2.0', release).status, 'up-to-date')
  assert.equal(classifySdkVersion('1.3.0', release).status, 'up-to-date')
  assert.equal(classifySdkVersion('1.2.0', null).status, 'unknown')
  assert.equal(classifySdkVersion('abc', release).status, 'unknown')
})
