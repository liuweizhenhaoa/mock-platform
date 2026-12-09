import fs from 'node:fs'

// Instance-filter UI smoke. Driven by scripts/ui_instance_filter_smoke.sh, which
// starts an isolated backend, serves the built frontend and launches headless
// Chrome. This module only talks to the page through CDP.
//
// Required environment:
//   UI_APP        preview origin, e.g. http://127.0.0.1:4173
//   UI_CDP        Chrome DevTools endpoint, e.g. http://127.0.0.1:9224
//   UI_PROJECT    project code used for the fixture
// Optional:
//   UI_BACKEND    backend origin for API assertions
//   UI_SHOT_DIR   screenshot directory (default: temporary directory)
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const projectCode = process.env.UI_PROJECT
const backend = process.env.UI_BACKEND
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-instance-filter-shots'

if (!app || !cdp || !projectCode) {
  throw new Error('UI_APP, UI_CDP and UI_PROJECT are required')
}
fs.mkdirSync(shotDir, { recursive: true })

const results = {}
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
  await new Promise((resolve) => setTimeout(resolve, 400))
}

async function shot(name) {
  const result = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(result.data, 'base64'))
}

const rowsExpression = `[...document.querySelectorAll('.el-table__body-wrapper tbody tr')]`
const rowTexts = () => evaluate(`${rowsExpression}.map((row) => row.innerText)`)
const rowCount = () => evaluate(`${rowsExpression}.length`)

async function waitForRows(expected, label) {
  await waitFor(`${rowsExpression}.length === ${expected}`, 15000, label)
  await new Promise((resolve) => setTimeout(resolve, 200))
  const texts = await rowTexts()
  if (texts.length !== expected) {
    throw new Error(`${label}: expected ${expected} rows, got ${texts.length}`)
  }
  return texts
}

async function setInstanceFilter(value) {
  const ok = await evaluate(`(() => {
    const input = document.querySelector('input[placeholder="按实例筛选"]')
    if (!input) return false
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
    setter.call(input, ${JSON.stringify(value)})
    input.dispatchEvent(new Event('input', { bubbles: true }))
    input.dispatchEvent(new Event('change', { bubbles: true }))
    input.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', bubbles: true }))
    return true
  })()`)
  if (!ok) throw new Error('instance filter input not found')
}

async function openDetail(rowText) {
  const ok = await evaluate(`(() => {
    const row = ${rowsExpression}.find((tr) => tr.innerText.includes(${JSON.stringify(rowText)}))
    if (!row) return false
    const button = [...row.querySelectorAll('button')]
      .find((node) => node.innerText.trim() === '详情')
    if (!button) return false
    button.click()
    return true
  })()`)
  if (!ok) throw new Error(`detail button missing for ${rowText}`)
  await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((node) => node.offsetParent))`,
    10000, 'detail drawer')
}

await send('Page.enable')
await send('Runtime.enable')
await send('Network.enable')
await send('Network.clearBrowserCookies')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
})

const scoped = `/p/${projectCode}/e/default/logs`
console.error(`step: load ${scoped}`)
await goto(scoped)
results.initialRows = await waitForRows(3, 'initial rows')
const nodeACount = results.initialRows.filter((text) => text.includes('/ui-filter-a')).length
const nodeBCount = results.initialRows.filter((text) => text.includes('/ui-filter-b')).length
if (nodeACount !== 2 || nodeBCount !== 1) {
  throw new Error(`initial rows missing fixture paths: ${JSON.stringify(results.initialRows)}`)
}
await shot('01-initial')

console.error('step: filter ui-node-a')
await setInstanceFilter('ui-node-a')
const nodeARows = await waitForRows(2, 'node-a rows')
if (nodeARows.some((text) => text.includes('/ui-filter-b'))) {
  throw new Error(`node-a filter leaked the node-b row: ${JSON.stringify(nodeARows)}`)
}
await shot('02-filter-node-a')

console.error('step: filter ui-node-b')
await setInstanceFilter('ui-node-b')
const nodeBRows = await waitForRows(1, 'node-b rows')
if (!nodeBRows[0].includes('/ui-filter-b')) {
  throw new Error(`node-b filter returned the wrong row: ${JSON.stringify(nodeBRows)}`)
}
await shot('03-filter-node-b')

console.error('step: filter unknown instance')
await setInstanceFilter('ui-node-missing')
await waitForRows(0, 'unknown rows')
await waitFor(`document.body.innerText.includes('当前筛选条件下没有调用日志')`,
  10000, 'empty state')
results.unknownRows = 0
await shot('04-filter-none')

console.error('step: clear filter')
await setInstanceFilter('')
results.clearedRows = await waitForRows(3, 'cleared rows')
await shot('05-cleared')

console.error('step: open detail and verify instance')
await openDetail('/ui-filter-b')
const detail = await evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((node) => node.offsetParent)
  return drawer ? drawer.innerText : ''
})()`)
if (!detail.includes('实例') || !detail.includes('ui-node-b')) {
  throw new Error(`detail drawer missing instance id: ${JSON.stringify(detail.slice(0, 500))}`)
}
results.detailInstance = 'ui-node-b'
await shot('06-detail-instance')

if (backend) {
  const response = await fetch(`${backend}/api/projects`)
  const projects = await response.json()
  const project = projects.find((item) => item.code === projectCode)
  if (!project) throw new Error(`project ${projectCode} missing from API`)
  const logs = await (await fetch(`${backend}/api/projects/${project.id}/logs?size=20`)).json()
  const instances = [...new Set((logs.content || []).map((log) => log.instanceId))].sort()
  results.apiInstances = instances
  if (instances.join(',') !== 'ui-node-a,ui-node-b') {
    throw new Error(`API instance ids unexpected: ${JSON.stringify(instances)}`)
  }
}

console.error('PASS ' + JSON.stringify(results))
console.log(JSON.stringify(results, null, 2))
ws.close()
