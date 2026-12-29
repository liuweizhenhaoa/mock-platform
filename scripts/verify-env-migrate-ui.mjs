import fs from 'node:fs'

// 「环境一键迁移向导」CDP UI smoke. Driven by scripts/ui_frontend_env_migrate_smoke.sh:
// isolated backend + isolated `vite preview` + headless Chrome. It never touches the resident
// 8081 / 5173 services.
//
// What it proves through the real page:
//   - 迁移 entry opens the dialog with preview-first gating (no execute without preview)
//   - production / malformed target codes are blocked with the reason shown inline
//   - preview lists moves (hand HTTP/METHOD), kept-behind rows (annotation/MQ/cache counts) and
//     the shadow conflict against the existing target, plus the 已存在/将新建 flag
//   - editing the target after previewing re-locks 执行迁移 until a fresh preview
//   - executing moves the rules (verified through the API) and the dialog closes
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const base = process.env.UI_BASE
const projectCode = process.env.UI_PROJECT
const projectId = process.env.UI_PROJECT_ID
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-env-migrate-ui-shots'

if (!app || !cdp || !base || !projectCode || !projectId) {
  throw new Error('UI_APP, UI_CDP, UI_BASE, UI_PROJECT, UI_PROJECT_ID are required')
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

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

async function waitFor(expression, timeoutMs = 20000, label = expression) {
  const deadline = Date.now() + timeoutMs
  let lastError = ''
  while (Date.now() < deadline) {
    try {
      if (await evaluate(expression)) return
    } catch (error) {
      lastError = error.message
    }
    await sleep(180)
  }
  throw new Error(`timeout: ${label}${lastError ? ` (${lastError})` : ''}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await sleep(500)
}

async function shot(name) {
  // fromSurface:true can lag behind the DOM in headless=new (dialogs miss the frame);
  // the default capture path reflects the current painted document.
  const image = await send('Page.captureScreenshot', { format: 'png' })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

function check(label, condition, detail) {
  if (condition) {
    results[label] = typeof detail === 'undefined' ? true : detail
  } else {
    failures.push(`${label}${detail === undefined ? '' : `: ${JSON.stringify(detail)}`}`)
  }
}

const textOf = (selector) => `(() => {
  const node = document.querySelector(${JSON.stringify(selector)})
  return node ? node.innerText.trim() : ''
})()`

const fill = (selector, value, index = 0) => `(() => {
  const hosts = document.querySelectorAll(${JSON.stringify(selector)})
  const host = hosts[${index}]
  const input = host && (host.tagName === 'INPUT' || host.tagName === 'TEXTAREA'
    ? host : host.querySelector('input, textarea'))
  if (!input) return 'missing'
  const proto = input.tagName === 'TEXTAREA' ? HTMLTextAreaElement : HTMLInputElement
  Object.getOwnPropertyDescriptor(proto.prototype, 'value').set.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return input.value
})()`

const click = (selector, index = 0) => `(() => {
  const nodes = document.querySelectorAll(${JSON.stringify(selector)})
  const node = nodes[${index}]
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`

const disabledState = (selector) => `(() => {
  const nodes = document.querySelectorAll(${JSON.stringify(selector)})
  const node = nodes[0]
  if (!node) return 'missing'
  const button = node.tagName === 'BUTTON' ? node : node.querySelector('button')
  return Boolean(button && (button.disabled || button.getAttribute('aria-disabled') === 'true'))
})()`

// ---------------------------------------------------------------- open the wizard
await send('Page.enable')
await send('Runtime.enable')
// Same viewport as the other console UI smokes: at the default headless width the environment
// rail collapses and innerText falls back to textContent, so hidden text would still "pass".
await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false })

await goto('/projects')
await waitFor(
  `[...document.querySelectorAll('.project-item')].some((n) => n.innerText.includes(${JSON.stringify(projectCode)}))`,
  20000, 'fixture project listed'
)
await evaluate(`(() => {
  const node = [...document.querySelectorAll('.project-item')]
    .find((n) => n.innerText.includes(${JSON.stringify(projectCode)}))
  node.click()
  return 'clicked'
})()`)
await waitFor(
  `[...document.querySelectorAll('.env-item')].some((n) => n.innerText.includes('default'))`,
  20000, 'default environment listed'
)
await evaluate(`(() => {
  const node = [...document.querySelectorAll('.env-item')]
    .find((n) => n.innerText.includes('default'))
  node.click()
  return 'clicked'
})()`)
await waitFor(`(() => {
  const node = [...document.querySelectorAll('.env-actions button')]
    .find((b) => b.innerText.includes('迁移'))
  return Boolean(node)
})()`, 15000, '迁移 button visible')
await evaluate(`(() => {
  const node = [...document.querySelectorAll('.env-actions button')]
    .find((b) => b.innerText.includes('迁移'))
  node.click()
  return 'clicked'
})()`)
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="em-target-code"]')
  return Boolean(node) && node.getClientRects().length > 0
})()`, 10000, 'wizard opened and painted')
await shot('01-wizard-open')

check('preview is required before execute',
  await evaluate(disabledState('[data-testid="em-execute-btn"]')) === true)
check('preview button disabled while target code empty',
  await evaluate(disabledState('[data-testid="em-preview-btn"]')) === true)

// production target is refused in the UI before any request
await evaluate(fill('[data-testid="em-target-code"]', 'prod'))
check('production target blocked inline',
  (await evaluate(textOf('.em-hint.is-error'))) === '生产环境不接受规则迁移，请换一个编码')
await shot('02-prod-blocked')

// ------------------------------------------------------- preview against existing target
await evaluate(fill('[data-testid="em-target-code"]', 'stage'))
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="em-preview-btn"]')
  const button = node && (node.tagName === 'BUTTON' ? node : node.querySelector('button'))
  return button && !button.disabled
})()`, 8000, 'preview enabled for stage')
await evaluate(click('[data-testid="em-preview-btn"]'))
await waitFor(`document.querySelector('[data-testid="em-preview"]') !== null`, 15000, 'preview rendered')
check('preview block is actually painted',
  await evaluate(`(() => {
    const node = document.querySelector('[data-testid="em-preview"]')
    return Boolean(node) && node.getClientRects().length > 0
  })()`) === true)
const previewText = await evaluate(textOf('[data-testid="em-preview"]'))
check('preview lists the HTTP move with counts', /手工 HTTP 规则 2 条/.test(previewText), previewText.slice(0, 160))
check('preview lists the METHOD move', /手工方法规则 1 条/.test(previewText))
check('preview names what stays behind (annotation)', /注解规则 1 条留在原环境/.test(previewText))
check('preview warns about the shadow conflict', previewText.includes('遮蔽冲突') && previewText.includes('/mig/a'))
check('existing target reads as 并入, not 新建',
  previewText.includes('已存在') && !previewText.includes('将新建'))
await shot('03-preview-stage')
check('execute enabled after a matching preview',
  await evaluate(disabledState('[data-testid="em-execute-btn"]')) === false)

// editing the code after previewing must re-lock execution
await evaluate(fill('[data-testid="em-target-code"]', 'mignew'))
check('stale preview re-locks execute',
  await evaluate(disabledState('[data-testid="em-execute-btn"]')) === true
  && (await evaluate(textOf('.em-foot-hint'))) === '目标编码已改动，请重新预览后再执行')

// ------------------------------------------------------------------ preview new target
await evaluate(click('[data-testid="em-preview-btn"]'))
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="em-preview"]')
  return node && node.innerText.includes('将新建环境') && !node.innerText.includes('遮蔽冲突')
})()`, 15000, 'fresh preview for mignew')
await shot('04-preview-mignew')
check('fresh preview unlocks execute',
  await evaluate(disabledState('[data-testid="em-execute-btn"]')) === false)

// ---------------------------------------------------------------------------- execute
await evaluate(click('[data-testid="em-execute-btn"]'))
await waitFor(`(() => {
  const node = [...document.querySelectorAll('.el-message-box button, .el-overlay button')]
    .find((b) => b.innerText.includes('确认迁移'))
  return Boolean(node)
})()`, 10000, 'confirm dialog')
const confirmText = await evaluate(`(() => {
  const box = document.querySelector('.el-message-box')
  return box ? box.innerText : ''
})()`)
check('confirmation repeats the kept-behind rows',
  confirmText.includes('注解规则 1 条留在原环境') && confirmText.includes('不删除'))
await evaluate(`(() => {
  const node = [...document.querySelectorAll('.el-message-box button, .el-overlay button')]
    .find((b) => b.innerText.includes('确认迁移'))
  node.click()
  return 'clicked'
})()`)
await waitFor(`(() => {
  const dialog = document.querySelector('[data-testid="em-target-code"]')
  return !dialog || !dialog.getClientRects().length
})()`, 15000, 'dialog closed after migration')
await shot('05-after-execute')

// API truth check: the rules really moved and the new environment exists.
const apiState = await evaluate(`(async () => {
  const envs = await (await fetch(${JSON.stringify(`${base}/api/projects/${projectId}/environments`)})).json()
  const moved = await (await fetch(${JSON.stringify(`${base}/api/projects/${projectId}/http-rules?environment=mignew`)})).json()
  const left = await (await fetch(${JSON.stringify(`${base}/api/projects/${projectId}/http-rules?environment=default`)})).json()
  const annotation = await (await fetch(${JSON.stringify(`${base}/api/projects/${projectId}/method-rules?environment=default`)})).json()
  return {
    envCodes: envs.map((e) => e.code),
    movedNames: moved.map((r) => r.name).sort(),
    devHttp: left.length,
    devMethodKept: annotation.filter((r) => r.className === 'com.example.Probe').map((r) => r.className)
  }
})()`)
check('target environment created', apiState.envCodes.includes('mignew'), apiState.envCodes)
check('hand HTTP rules now belong to the target',
  JSON.stringify(apiState.movedNames) === JSON.stringify(['mig a', 'mig b']), apiState.movedNames)
check('source keeps no hand HTTP rules', apiState.devHttp === 0, apiState.devHttp)
check('annotation rule stayed in the source environment',
  apiState.devMethodKept.length === 1, apiState.devMethodKept)

fs.writeFileSync(`${shotDir}/results.json`, JSON.stringify({ results, failures }, null, 2))
console.log(JSON.stringify({ checks: Object.keys(results).length, failures }, null, 2))
if (failures.length) process.exitCode = 1
ws.close()
