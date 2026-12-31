import fs from 'node:fs'

// 「mock.config.json 校验与导入向导」CDP assertions. Driven by scripts/ui_frontend_config_import_smoke.sh,
// which starts an isolated backend (fixture project with dev/dev2/empty and one enabled rule
// /api/onboard/dev-only in dev), serves the console with vite preview and launches headless Chrome.
//
// Required environment:
//   UI_APP        preview origin
//   UI_CDP        Chrome DevTools endpoint
//   UI_PROJECT    seeded project code
// Optional:
//   UI_SHOT_DIR   screenshot directory
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const projectCode = process.env.UI_PROJECT
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-frontend-config-import-shots'

if (!app || !cdp || !projectCode) {
  throw new Error('UI_APP, UI_CDP and UI_PROJECT are required')
}
fs.mkdirSync(shotDir, { recursive: true })

const results = {}
const failures = []
const targets = await (await fetch(`${cdp}/json/list`)).json()
const page = targets.find((target) => target.type === 'page')
if (!page) throw new Error('no CDP page target')

const ws = new WebSocket(page.webSocketDebuggerUrl)
let nextId = 1
const pending = new Map()
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data)
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject } = pending.get(msg.id)
    pending.delete(msg.id)
    msg.error ? reject(new Error(JSON.stringify(msg.error))) : resolve(msg.result)
  }
}
await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject })

function send(method, params = {}) {
  const id = nextId++
  ws.send(JSON.stringify({ id, method, params }))
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pending.delete(id)
      reject(new Error(`CDP timeout: ${method}`))
    }, 30000)
    pending.set(id, {
      resolve: (value) => { clearTimeout(timer); resolve(value) },
      reject: (error) => { clearTimeout(timer); reject(error) }
    })
  })
}

async function evaluate(expression) {
  const { result, exceptionDetails } = await send('Runtime.evaluate', {
    expression,
    awaitPromise: true,
    returnByValue: true
  })
  if (exceptionDetails) {
    throw new Error(exceptionDetails.exception?.description || exceptionDetails.text)
  }
  return result.value
}

async function waitFor(expression, timeoutMs = 20000, label = expression) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try {
      if (await evaluate(expression)) return
    } catch (error) {
      // Page may still be navigating.
    }
    await new Promise((resolve) => setTimeout(resolve, 200))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await new Promise((resolve) => setTimeout(resolve, 500))
}

async function shot(name) {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

function check(label, condition, detail) {
  if (condition) {
    results[label] = typeof detail === 'undefined' ? true : detail
  } else {
    failures.push(`${label}${detail === undefined ? '' : `: ${JSON.stringify(detail)}`}`)
  }
}

const scope = (env) => `/p/${projectCode}/e/${env}/frontend-onboard`
const BADGE = `document.querySelector('[data-testid="config-import-summary-badge"]')?.innerText.trim() || ''`
const SUMMARY = `document.querySelector('[data-testid="config-import-summary-text"]')?.innerText || ''`
const TEXTAREA = `(() => {
  const host = document.querySelector('[data-testid="config-import-text"]')
  if (!host) return null
  return host.matches('textarea') ? host : host.querySelector('textarea')
})()`
const issueRows = () => evaluate(`[...document.querySelectorAll('[data-testid="config-import-issue"]')].map((node) => ({
  level: node.getAttribute('data-level'),
  code: node.querySelector('.issue-code')?.innerText.trim() || '',
  text: node.innerText
}))`)
const diffRows = () => evaluate(`[...document.querySelectorAll('[data-testid="config-import-diff-row"]')].map((node) => ({
  level: node.getAttribute('data-level'),
  key: node.getAttribute('data-key'),
  text: node.innerText
}))`)
const listTexts = (testid) => evaluate(
  `[...document.querySelectorAll('[data-testid="${testid}"]')].map((node) => node.innerText.trim())`)

async function setImportText(text) {
  await evaluate(`(() => {
    const area = ${TEXTAREA}
    const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set
    setter.call(area, ${JSON.stringify(text)})
    area.dispatchEvent(new Event('input', { bubbles: true }))
    return area.value
  })()`)
  await new Promise((resolve) => setTimeout(resolve, 120))
}

async function clickValidate() {
  await evaluate(`document.querySelector('[data-testid="config-import-validate"]').click()`)
  await new Promise((resolve) => setTimeout(resolve, 250))
}

await send('Page.enable')
await send('Runtime.enable')
await send('Network.enable')
await send('Network.clearBrowserCookies')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1320, height: 1150, deviceScaleFactor: 1, mobile: false
})
try {
  await send('Browser.grantPermissions', {
    origin: app,
    permissions: ['clipboardReadWrite', 'clipboardSanitizedWrite']
  })
  results.clipboardPermission = 'granted'
} catch (error) {
  results.clipboardPermission = `not granted (${error.message})`
}

// 1) Card renders on the onboarding page in its initial "待校验" state.
await goto(scope('dev'))
await waitFor(`document.querySelector('[data-testid="config-import-card"]') !== null`, 20000, 'import card renders')
await waitFor(`(() => {
  const pre = document.querySelector('[data-testid="onboard-config-json"]')
  if (!pre) return false
  try { return JSON.parse(pre.innerText).envCode === 'dev' } catch (error) { return false }
})()`, 20000, 'platform answer for dev')
check('import card starts in 待校验 state',
  (await evaluate(BADGE)) === '待校验' && (await evaluate(SUMMARY)).includes('校验并对齐'),
  { badge: await evaluate(BADGE), summary: await evaluate(SUMMARY) })
check('no issue list or diff before checking',
  await evaluate(`document.querySelector('[data-testid="config-import-issues"]') === null
    && document.querySelector('[data-testid="config-import-diff"]') === null`))

// 2) Sample button fills this page's generated config and passes with aligned diff.
await evaluate(`document.querySelector('[data-testid="config-import-sample"]').click()`)
await waitFor(`${BADGE} === '校验通过'`, 8000, 'sample passes validation')
const sampleText = await evaluate(`${TEXTAREA}.value`)
const sampleConfig = JSON.parse(sampleText)
check('sample text is the page generated mock.config.json',
  sampleConfig.projectCode === projectCode && sampleConfig.envCode === 'dev'
  && sampleConfig.paths.includes('/api/onboard/dev-only'), sampleConfig)
const sampleRows = await diffRows()
check('sample diff reports scope match and covered paths',
  sampleRows.some((row) => row.key === 'SCOPE_MATCH' && row.level === 'ok')
  && sampleRows.some((row) => row.key === 'PATHS_COVERED' && row.level === 'ok'), sampleRows)
check('sample normalized preview exposes SDK-effective values',
  await evaluate(`document.querySelector('[data-testid="config-import-normalized"]').innerText`).then((text) => {
    const preview = JSON.parse(text)
    return preview.projectCode === projectCode && preview.envCode === 'dev'
      && preview.readyTimeoutMs === 1500 && preview.refreshIntervalMs === 30000
  }))
check('sample has no issues block', await evaluate(`document.querySelector('[data-testid="config-import-issues"]') === null`))
await shot('01-import-sample-ok')

// 3) Broken JSON fails with a single blocking error.
await setImportText('{"enabled": true,')
await clickValidate()
check('broken JSON shows a blocking error badge',
  (await evaluate(BADGE)) === '不是合法配置' && (await evaluate(SUMMARY)).includes('1 个错误'),
  { badge: await evaluate(BADGE), summary: await evaluate(SUMMARY) })
const brokenIssues = await issueRows()
check('broken JSON issue is INVALID_JSON at error level',
  brokenIssues.length === 1 && brokenIssues[0].code === 'INVALID_JSON' && brokenIssues[0].level === 'error',
  brokenIssues)
check('broken JSON hides normalized preview', await evaluate(
  `document.querySelector('[data-testid="config-import-normalized"]') === null`))

// 4) Multi-error config lists every SDK-level problem in one pass.
await setImportText(JSON.stringify({
  enabled: true,
  projectCode,
  paths: ['/**'],
  caseName: '超时',
  configToken: 'secret-token',
  unknownField: 1
}))
await clickValidate()
check('multi-error config is rejected', (await evaluate(BADGE)) === '校验未通过',
  await evaluate(BADGE))
const errorIssues = await issueRows()
const errorCodes = errorIssues.map((row) => row.code)
check('errors list catch-all, missing env and bad case name together',
  errorCodes.includes('CATCH_ALL_PATH') && errorCodes.includes('MISSING_SCOPE')
  && errorCodes.includes('INVALID_CASE_NAME'), errorCodes)
check('warnings list unknown field and token risk',
  errorCodes.includes('UNKNOWN_FIELD') && errorCodes.includes('CONFIG_TOKEN_PRESENT'), errorCodes)
check('summary counts errors, warnings and notes',
  /个错误 · \d+ 条提醒 · \d+ 条说明/.test(await evaluate(SUMMARY)), await evaluate(SUMMARY))
check('catch-all message names the concrete prefix example',
  errorIssues.find((row) => row.code === 'CATCH_ALL_PATH').text.includes('/api/pay/**'),
  errorIssues.find((row) => row.code === 'CATCH_ALL_PATH')?.text)
await shot('02-import-errors')

// 5) Scope mismatch + uncovered platform path without refresh + extra local path -> blocked.
await setImportText(JSON.stringify({
  enabled: true,
  projectCode: 'OTHER-CODE',
  envCode: 'dev',
  paths: ['/api/onboard/other/**'],
  refreshIntervalMs: 0
}))
await clickValidate()
check('mismatched config with uncovered path is blocked by platform diff',
  (await evaluate(BADGE)) === '与平台不一致', await evaluate(BADGE))
const mismatchRows = await diffRows()
const mismatchKeys = mismatchRows.map((row) => row.key)
check('diff reports project mismatch, missing path without refresh and extra path',
  mismatchKeys.includes('SCOPE_PROJECT_MISMATCH')
  && mismatchKeys.includes('PATHS_MISSING_NO_REFRESH')
  && mismatchKeys.includes('PATHS_EXTRA'), mismatchKeys)
check('missing platform path is listed explicitly',
  (await listTexts('config-import-missing-path')).includes('/api/onboard/dev-only'),
  await listTexts('config-import-missing-path'))
check('extra config path is listed explicitly',
  (await listTexts('config-import-extra-path')).includes('/api/onboard/other/**'),
  await listTexts('config-import-extra-path'))
check('missing-without-refresh row is error level',
  mismatchRows.find((row) => row.key === 'PATHS_MISSING_NO_REFRESH')?.level === 'error', mismatchRows)
await shot('03-import-blocked')

// 6) Wildcard cover + refresh enabled turns the diff into aligned with an informational extra path.
await setImportText(JSON.stringify({
  enabled: true,
  projectCode,
  envCode: 'dev',
  paths: ['/api/onboard/**', '/api/extra'],
  refreshIntervalMs: 30000
}))
await clickValidate()
check('wildcard-covered config passes with aligned badge',
  (await evaluate(BADGE)) === '校验通过', { badge: await evaluate(BADGE), summary: await evaluate(SUMMARY) })
const coveredRows = await diffRows()
check('diff reports scope match and full path coverage',
  coveredRows.some((row) => row.key === 'SCOPE_MATCH') && coveredRows.some((row) => row.key === 'PATHS_COVERED'),
  coveredRows)
check('no missing paths when wildcard covers the platform path',
  await evaluate(`document.querySelector('[data-testid="config-import-missing"]') === null`))
check('extra local path stays informational',
  (await listTexts('config-import-extra-path')).includes('/api/extra')
  && coveredRows.find((row) => row.key === 'PATHS_EXTRA')?.level === 'info', coveredRows)

// 7) File picker path: a File selected through the input feeds the same validator.
const fileConfig = JSON.stringify({
  enabled: true,
  projectCode,
  envCode: 'dev',
  paths: ['/api/onboard/dev-only', '/api/onboard/dev-only'],
  excludePaths: ['api/health']
}, null, 2)
const fileApplied = await evaluate(`(() => {
  const input = document.querySelector('[data-testid="config-import-file"]')
  if (!input) return false
  const transfer = new DataTransfer()
  transfer.items.add(new File([${JSON.stringify(fileConfig)}], 'mock.config.json', { type: 'application/json' }))
  input.files = transfer.files
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return true
})()`)
check('file input exists and accepts a selected file', fileApplied)
await waitFor(`(() => {
  const area = ${TEXTAREA}
  return area && area.value.includes(${JSON.stringify(projectCode)}) && ${BADGE} === '校验通过'
})()`, 8000, 'file content validated')
const fileIssues = await issueRows()
const fileCodes = fileIssues.map((row) => row.code)
check('file config normalizes duplicate path and missing leading slash',
  fileCodes.includes('PATH_DUPLICATE') && fileCodes.includes('EXCLUDE_NORMALIZED')
  && fileIssues.every((row) => row.level === 'info'), fileIssues)
const fileNormalized = JSON.parse(await evaluate(
  `document.querySelector('[data-testid="config-import-normalized"]').innerText`))
check('normalized paths dedupe and exclude path gets leading slash',
  fileNormalized.paths.join() === '/api/onboard/dev-only'
  && fileNormalized.excludePaths.join() === '/api/health', fileNormalized)
await shot('04-import-file-normalized')

// 8) Copy the normalized preview and clear the wizard.
await evaluate(`(() => {
  document.querySelectorAll('.el-message').forEach((node) => node.remove())
  const target = document.querySelector('[data-testid="config-import-copy"] button, button[data-testid="config-import-copy"]')
  if (target) target.click()
  return true
})()`)
await new Promise((resolve) => setTimeout(resolve, 600))
const copyToast = await evaluate(
  `[...document.querySelectorAll('.el-message')].map((node) => node.innerText).join(' | ')`)
const copiedClipboard = await evaluate(`navigator.clipboard.readText()`).catch((error) => `unreadable: ${error.message}`)
check('normalized copy gives feedback (success or manual fallback hint)',
  copyToast.includes('已复制') || copyToast.includes('复制失败'), { copyToast, copiedClipboard })
results.copyFeedback = { copyToast }
await evaluate(`(() => {
  const target = document.querySelector('[data-testid="config-import-clear"] button, button[data-testid="config-import-clear"]')
  if (target) target.click()
  return Boolean(target)
})()`)
await new Promise((resolve) => setTimeout(resolve, 200))
check('clear resets text and result',
  (await evaluate(`${TEXTAREA}.value`)) === ''
  && (await evaluate(BADGE)) === '待校验'
  && await evaluate(`document.querySelector('[data-testid="config-import-diff"]') === null`))

// 9) Disabled config is accepted but flagged as not intercepting, and notes platform paths.
await setImportText(JSON.stringify({ enabled: false, paths: [] }))
await clickValidate()
check('disabled config validates with informational notice',
  (await evaluate(BADGE)) === '校验通过'
  && (await issueRows()).some((row) => row.code === 'DISABLED' && row.level === 'info'),
  await evaluate(SUMMARY))
check('disabled config diff explains local interception is off',
  (await diffRows()).some((row) => row.key === 'CONFIG_DISABLED'), await diffRows())
await shot('05-import-disabled')

console.error(`${failures.length ? 'FAIL' : 'PASS'} ${JSON.stringify({ ...results, failures })}`)
console.log(JSON.stringify({ ...results, failures }, null, 2))
ws.close()
if (failures.length) process.exit(1)
