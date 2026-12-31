import fs from 'node:fs'

// 前端接入页 CDP assertions. Driven by scripts/ui_frontend_onboard_smoke.sh, which starts an
// isolated backend, seeds a project with three environments and three HTTP rules, serves the built
// console with `vite preview` and launches headless Chrome. This module only talks to the page.
//
// Required environment:
//   UI_APP        preview origin, e.g. http://127.0.0.1:4173
//   UI_CDP        Chrome DevTools endpoint
//   UI_PROJECT    seeded project code
// Optional:
//   UI_SHOT_DIR   screenshot directory
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const projectCode = process.env.UI_PROJECT
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-frontend-onboard-shots'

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
      // The page may still be navigating; retry until the deadline.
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
const textOf = (selector) => `[...document.querySelectorAll('${selector}')].map((n) => n.innerText)`

// The page reads /api/mock-client/config on mount, so "the route rendered" is not "the answer
// arrived". Wait for the badge plus a config that already carries the requested envCode, otherwise
// the first assertions race the request and see an empty whitelist.
async function waitLoaded(env) {
  await waitFor(`(() => {
    const badge = document.querySelector('[data-testid="onboard-platform-state"]')
    const pre = document.querySelector('[data-testid="onboard-config-json"]')
    if (!badge || !pre) return false
    try { return JSON.parse(pre.innerText).envCode === ${JSON.stringify(env)} } catch (error) { return false }
  })()`, 20000, `platform answer for ${env}`)
}

await send('Page.enable')
await send('Runtime.enable')
await send('Network.enable')
await send('Network.clearBrowserCookies')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1320, height: 1000, deviceScaleFactor: 1, mobile: false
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

// 1) The nav entry sits next to 探针接入 (that is where an integrator looks for "how do I attach").
await goto(scope('dev'))
await waitFor(`document.body.innerText.includes('前端接入')`, 15000, 'page title')
await waitLoaded('dev')
const navItems = await evaluate(`(() => {
  const groups = [...document.querySelectorAll('.nav-group')]
  return groups.map((group) => [...group.querySelectorAll('button')].map((button) => button.innerText.trim()))
})()`)
const flat = navItems.flat()
const agentAt = flat.findIndex((label) => label.startsWith('探针接入'))
check('nav has 探针接入', agentAt >= 0, flat)
check('nav has 前端接入 right next to it', flat[agentAt + 1] === '前端接入', flat.slice(agentAt, agentAt + 2))

// 2) The generated config is the platform's real answer, not a stale hand-written list.
const configText = await evaluate(
  `document.querySelector('[data-testid="onboard-config-json"]').innerText`)
const config = JSON.parse(configText)
results.config = config
check('config projectCode/envCode follow the scope',
  config.projectCode === projectCode && config.envCode === 'dev', config)
check('config paths contain the enabled dev rule only',
  config.paths.includes('/api/onboard/dev-only')
  && !config.paths.includes('/api/onboard/dev-disabled')
  && !config.paths.includes('/api/onboard/dev2-only'), config.paths)
check('config keeps the safe defaults',
  config.enabled === true && config.platformBase === '' && config.fallbackOn404 === true
  && config.devGuards === true && config.refreshIntervalMs > 0 && config.waitForPlatform === true, config)
check('platform badge says enabled=true',
  (await evaluate(`document.querySelector('[data-testid="onboard-platform-state"]')?.innerText || ''`))
    .includes('enabled=true'))

// 2b) One-click scaffold command + framework proxy template + SDK upgrade hint.
await waitFor(`(() => {
  const version = document.querySelector('[data-testid="onboard-sdk-version"]')?.innerText || ''
  const cmd = document.querySelector('[data-testid="onboard-scaffold-cmd"]')?.innerText || ''
  const v = version.trim()
  return cmd.includes('npx mock-frontend-sdk init') && v !== '' && v !== '—' && v.split('.').length === 3
})()`, 15000, 'scaffold card and sdk release loaded')
const scaffoldViteCmd = await evaluate(`document.querySelector('[data-testid="onboard-scaffold-cmd"]').innerText`)
const scaffoldViteTemplate = await evaluate(`document.querySelector('[data-testid="onboard-scaffold-template"]').innerText`)
check('scaffold command carries scope, framework and route',
  scaffoldViteCmd.includes(`--project ${projectCode}`) && scaffoldViteCmd.includes('--env dev')
  && scaffoldViteCmd.includes('--framework vite') && scaffoldViteCmd.includes('--route sdk'),
  scaffoldViteCmd)
check('vite scaffold template is named in the card',
  scaffoldViteTemplate === 'mock.vite.config.mjs', scaffoldViteTemplate)
const sdkVersionText = await evaluate(`document.querySelector('[data-testid="onboard-sdk-version"]').innerText.trim()`)
const sdkMinimumText = await evaluate(`document.querySelector('[data-testid="onboard-sdk-minimum"]').innerText.trim()`)
const sdkUpgradeText = await evaluate(`document.querySelector('[data-testid="onboard-sdk-upgrade"]').innerText.trim()`)
const sdkLatestBadge = await evaluate(`document.querySelector('[data-testid="onboard-sdk-latest"]').innerText`)
check('platform announces the latest SDK version',
  /^\d+\.\d+\.\d+$/.test(sdkVersionText) && /^\d+\.\d+\.\d+$/.test(sdkMinimumText),
  { sdkVersionText, sdkMinimumText })
check('latest SDK badge and upgrade command match the release',
  sdkLatestBadge.includes(`平台最新 ${sdkVersionText}`)
  && sdkUpgradeText === `npm i -D mock-frontend-sdk@${sdkVersionText}`,
  { sdkLatestBadge, sdkUpgradeText })
const sdkFeatureCount = await evaluate(`document.querySelectorAll('[data-testid="onboard-sdk-feature"]').length`)
const sdkFeatureText = await evaluate(`[...document.querySelectorAll('[data-testid="onboard-sdk-feature"]')].map((n) => n.innerText).join('\\n')`)
check('SDK changelog lists the npx scaffold release',
  sdkFeatureCount >= 3 && sdkFeatureText.includes('一键接入脚手架'), { sdkFeatureCount })

const pickFramework = (label) => evaluate(`(() => {
  const button = [...document.querySelectorAll('[data-testid="onboard-framework"] label, [data-testid="onboard-framework"] .el-radio-button')]
    .find((node) => node.innerText.includes(${JSON.stringify(label)}))
  if (!button) return false
  ;(button.querySelector('input') || button).click()
  return true
})()`)
check('framework selector offered all three frameworks',
  (await evaluate(`document.querySelector('[data-testid="onboard-framework"]').innerText`)).includes('Webpack'))
await pickFramework('Next.js')
await new Promise((resolve) => setTimeout(resolve, 300))
const nextCmd = await evaluate(`document.querySelector('[data-testid="onboard-scaffold-cmd"]').innerText`)
const nextTemplate = await evaluate(`document.querySelector('[data-testid="onboard-scaffold-template"]').innerText`)
check('next framework switches command and template',
  nextCmd.includes('--framework next') && !nextCmd.includes('--route')
  && nextTemplate === 'mock.proxy.mjs + mock.next.config.mjs', { nextCmd, nextTemplate })
await pickFramework('Webpack')
await new Promise((resolve) => setTimeout(resolve, 300))
const webpackTemplate = await evaluate(`document.querySelector('[data-testid="onboard-scaffold-template"]').innerText`)
check('webpack framework shows its proxy template',
  webpackTemplate === 'mock.webpack.proxy.cjs', webpackTemplate)
await pickFramework('Vite')
await new Promise((resolve) => setTimeout(resolve, 300))

const localSdkStatus = () => evaluate(`document.querySelector('[data-testid="onboard-sdk-status"]').innerText.trim()`)
const localSdkMessage = () => evaluate(`document.querySelector('[data-testid="onboard-sdk-message"]').innerText`)
const typeLocalSdk = (value) => evaluate(`(() => {
  const host = document.querySelector('[data-testid="onboard-local-sdk"]')
  const input = host.matches('input') ? host : host.querySelector('input')
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
  setter.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return input.value
})()`)
check('empty local version says nothing is compared yet',
  (await localSdkStatus()) === '未填写本地版本', await localSdkMessage())
await typeLocalSdk('1.1.0')
await new Promise((resolve) => setTimeout(resolve, 250))
check('older local version is flagged with an upgrade command',
  (await localSdkStatus()) === '建议升级'
  && (await localSdkMessage()).includes(`npm i -D mock-frontend-sdk@${sdkVersionText}`),
  { status: await localSdkStatus(), message: await localSdkMessage() })
await typeLocalSdk(sdkVersionText)
await new Promise((resolve) => setTimeout(resolve, 250))
check('latest local version reports up to date',
  (await localSdkStatus()) === '已是最新', await localSdkMessage())
await shot('01b-scaffold-sdk')

// 3) Five steps, each with the real scope in its command.
const steps = await evaluate(`(${textOf('[data-testid="onboard-step"]')}).join('\\n---\\n')`)
const stepCount = await evaluate(`document.querySelectorAll('[data-testid="onboard-step"]').length`)
check('checklist renders 5 steps', stepCount === 5, stepCount)
check('steps carry the project/env codes',
  steps.includes(`${projectCode} / dev`) && steps.includes('mockctl frontend check'), steps.length)
check('steps include the file: install line', /npm i -D/.test(steps))

// 4) The two routes differ by exactly the plugin option (the page must not teach a third way).
const sdkVite = await evaluate(`document.querySelector('[data-testid="onboard-vite-snippet"]')?.innerText || ''`)
check('SDK route snippet proxies only /mock and the config endpoint',
  sdkVite.includes('proxyRulePaths: false') && sdkVite.includes('mockPlatformPlugin'), sdkVite.slice(0, 120))
const entrySnippet = await evaluate(`document.querySelector('[data-testid="onboard-entry-snippet"]')?.innerText || ''`)
check('SDK route shows the entry install', entrySnippet.includes('installMockClient'))
await evaluate(`(() => {
  const button = [...document.querySelectorAll('[data-testid="onboard-route"] label, [data-testid="onboard-route"] .el-radio-button')]
    .find((node) => node.innerText.includes('插件路线'))
  ;(button.querySelector('input') || button).click()
  return true
})()`)
await new Promise((resolve) => setTimeout(resolve, 400))
const pluginVite = await evaluate(`document.querySelector('[data-testid="onboard-vite-snippet"]')?.innerText || ''`)
check('plugin route snippet drops proxyRulePaths',
  pluginVite.includes('mockPlatformPlugin()') && !pluginVite.includes('proxyRulePaths'), pluginVite.slice(0, 160))
const pluginStepTitle = await evaluate(`(${textOf('[data-testid="onboard-step"]')}).join('\\n')`)
check('plugin route swaps the entry step for "no code change"',
  pluginStepTitle.includes('业务代码不用改'), pluginStepTitle.slice(0, 160))
const pluginPaths = JSON.parse(await evaluate(
  `document.querySelector('[data-testid="onboard-config-json"]').innerText`)).paths
check('switching route does not change the generated paths',
  JSON.stringify(pluginPaths) === JSON.stringify(config.paths), pluginPaths)

// 5) Copy button hands over exactly what is on screen (a paste must not need editing).
await evaluate(`(() => {
  [...document.querySelectorAll('[data-testid="onboard-snippets"] .el-tabs__item')]
    .find((node) => node.innerText.includes('mock.config.json'))?.click()
  return true
})()`)
await new Promise((resolve) => setTimeout(resolve, 300))
// Headless Chrome blocks the async clipboard while the page is unfocused, so bring it forward
// first: then the assertions can prove the *data* the page hands over — it tries the async API,
// falls back to the selection copy when that API rejects, and copies exactly what is on screen.
await send('Page.bringToFront')
const copyProbe = await evaluate(`(async () => {
  const probe = { asyncCalled: false, asyncRejected: false, fallbackText: null };
  let restoreClipboard = null;
  try {
    const original = navigator.clipboard;
    restoreClipboard = () => Object.defineProperty(navigator, 'clipboard', {
      configurable: true, value: original
    });
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: (text) => {
          probe.asyncCalled = true;
          return Promise.reject(new Error('headless clipboard blocked'))
        }
      }
    });
  } catch (error) {
    probe.clipboardStub = error.message;
  }
  const originalExec = document.execCommand.bind(document);
  document.execCommand = (command) => {
    const value = originalExec(command);
    if (command === 'copy') probe.fallbackText = String(document.getSelection() || '');
    return value;
  };
  document.querySelector('[data-testid="onboard-copy-config"] button, button[data-testid="onboard-copy-config"]')?.click();
  await new Promise((resolve) => setTimeout(resolve, 500));
  probe.toast = [...document.querySelectorAll('.el-message')].map((node) => node.innerText).join(' | ');
  restoreClipboard?.();
  document.execCommand = originalExec;
  return probe;
})()`)
check('copy uses the async clipboard first', copyProbe.asyncCalled, copyProbe)
check('fallback copy hands over the on-screen config',
  typeof copyProbe.fallbackText === 'string'
  && copyProbe.fallbackText.trim() === configText.trim(),
  (copyProbe.fallbackText || '').slice(0, 120))
results.copyToast = copyProbe.toast

// Now the same button without any stub, checked against the real OS clipboard.
await evaluate(`(() => {
  document.querySelectorAll('.el-message').forEach((node) => node.remove());
  document.querySelector('[data-testid="onboard-copy-config"] button, button[data-testid="onboard-copy-config"]')?.click();
  return true;
})()`)
await new Promise((resolve) => setTimeout(resolve, 500))
const realCopy = await (async () => {
  const outcome = { toast: '', clipboard: '' }
  try {
    outcome.clipboard = await evaluate(`navigator.clipboard.readText()`)
  } catch (error) {
    outcome.clipboard = `unreadable: ${error.message}`
  }
  outcome.toast = await evaluate(
    `[...document.querySelectorAll('.el-message')].map((node) => node.innerText).join(' | ')`)
  return outcome
})()
check('clicking 复制配置 really lands the config on the clipboard',
  realCopy.clipboard.trim() === configText.trim(), realCopy.clipboard.slice(0, 120))
check('and the page says so', realCopy.toast.includes('已复制'), realCopy.toast)
results.copyToast = copyProbe.toast
results.realCopy = realCopy
await shot('01-dev-scope')

// 6) Field table matches the SDK's own field list. The expectation is read from the SDK instead of a
// hardcoded count, so a new config key cannot be added upstream and quietly missing from the page.
const { DEFAULT_CONFIG } = await import(new URL('../mock-frontend-sdk/src/config.js', import.meta.url).href)
const sdkKeys = Object.keys(DEFAULT_CONFIG)
const fieldNames = await evaluate(`(${textOf('.field-table .el-table__body tbody tr td:first-child')})
  .map((text) => text.trim())`)
check('field table lists exactly the SDK fields',
  fieldNames.length === sdkKeys.length
  && sdkKeys.every((name) => fieldNames.includes(name))
  && fieldNames.every((name) => sdkKeys.includes(name)), { sdkKeys, fieldNames })

// 7) Changing environment regenerates the config without a restart, and an empty environment says so.
await goto(scope('dev2'))
await waitLoaded('dev2')
const dev2 = JSON.parse(await evaluate(
  `document.querySelector('[data-testid="onboard-config-json"]').innerText`))
check('dev2 scope regenerates paths from that environment',
  dev2.envCode === 'dev2' && dev2.paths.join() === '/api/onboard/dev2-only', dev2)
await shot('02-dev2-scope')

await goto(scope('empty'))
await waitLoaded('empty')
const empty = JSON.parse(await evaluate(
  `document.querySelector('[data-testid="onboard-config-json"]').innerText`))
const emptyHint = await evaluate(
  `document.querySelector('[data-testid="onboard-empty-paths"]')?.innerText || ''`)
check('empty environment still yields a valid config',
  empty.paths.length === 0 && empty.refreshIntervalMs > 0, empty)
check('empty environment explains the next action',
  emptyHint.includes('HTTP Mock'), emptyHint.slice(0, 120))
await shot('03-empty-scope')

// 8) Legacy flat URL works too (bookmarks keep working).
await goto('/frontend-onboard')
await waitFor(`document.body.innerText.includes('前端接入')`, 15000, 'legacy route renders')
check('legacy flat route renders the same page',
  Boolean(await evaluate(`document.querySelector('[data-testid="onboard-steps"]')`)))

console.error(`${failures.length ? 'FAIL' : 'PASS'} ${JSON.stringify({ ...results, failures })}`)
console.log(JSON.stringify({ ...results, failures }, null, 2))
ws.close()
if (failures.length) process.exit(1)
