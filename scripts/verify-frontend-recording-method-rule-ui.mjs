// 录制转方法规则的常备 CDP 门禁（配套 ui_frontend_recording_method_rule_smoke.sh，R40）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目由本脚本经 API 种入 2 条录制（JSON 体 / 跳过体），随后全程
// 走浏览器完成：选中录制 → 详情「转方法规则」→ 填类名/方法名 → 预检（草稿与冲突提示）→
// 确认生成 → 结果页 → API 复核 source=RECORDING 停用草稿与响应体 → 无响应体录制按钮禁用 →
// 生产环境按钮禁用。常驻 8081/5173 全程不参与。
import fs from 'node:fs'

const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const base = process.env.UI_BASE
const shotDir = process.env.UI_SHOT_DIR || '.'
if (!app || !cdp || !base) {
  console.error('UI_APP / UI_CDP / UI_BASE are required')
  process.exit(2)
}
fs.mkdirSync(shotDir, { recursive: true })

let pass = 0
let fail = 0
const ok = (label, detail = '') => {
  pass += 1; console.log(`  [PASS] ${label}${detail ? ` (${detail})` : ''}`)
}
const bad = (label, detail = '') => {
  fail += 1; console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}
const check = (cond, label, detail = '') => (cond ? ok(label, detail) : bad(label, detail))

// ---- API 种子（与被测 UI 同一隔离后端） ----
const code = `RMR${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'recording-to-method-rule ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code

const prodEnv = await jget(`/api/projects/${projectId}/environments`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code: 'prodrun', name: 'prodrun', production: true })
})
check(Boolean(prodEnv.body?.id), 'API 建生产环境 prodrun', String(prodEnv.status))

const now = new Date().toISOString()
const upload = await jget('/api/agent/recordings', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    projectCode: code, environment: envCode, agentId: 'r2m-ui-agent',
    records: [
      {
        method: 'GET', path: '/orders/A1', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: JSON.stringify({ orderNo: 'A1', amount: 99 }), recordedAt: now
      },
      {
        method: 'GET', path: '/skipped', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: true,
        responseBody: null, recordedAt: now
      }
    ]
  })
})
check(upload.status === 202 && upload.body.stored === 2, 'API 种入 2 条录制', `status=${upload.status} stored=${upload.body.stored}`)
if (upload.status !== 202) throw new Error('recording seeding failed')

const listMethodRules = async () => (await jget(`/api/projects/${projectId}/method-rules`)).body

// 生产环境也种一条可转录制，用于按钮禁用断言
const prodUpload = await jget('/api/agent/recordings', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    projectCode: code, environment: 'prodrun', agentId: 'r2m-ui-agent',
    records: [
      {
        method: 'GET', path: '/pay/query', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: '{"ok":true}', recordedAt: now
      }
    ]
  })
})
check(prodUpload.status === 202, 'API 种入生产环境录制', String(prodUpload.status))

// ---- CDP ----
const targets = await (await fetch(`${cdp}/json/list`)).json()
const page = targets.find((t) => t.type === 'page')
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
const send = (method, params = {}) => {
  const id = nextId++
  ws.send(JSON.stringify({ id, method, params }))
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`CDP timeout: ${method}`)) }, 30000)
    pending.set(id, { resolve: (v) => { clearTimeout(timer); resolve(v) }, reject: (e) => { clearTimeout(timer); reject(e) } })
  })
}
const evaluate = async (expression) => {
  const { result, exceptionDetails } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
  if (exceptionDetails) throw new Error(exceptionDetails.exception?.description || exceptionDetails.text)
  return result.value
}
const waitFor = async (expression, timeoutMs = 20000, label = expression) => {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try { if (await evaluate(expression)) return } catch { /* 页面渲染中 */ }
    await new Promise((r) => setTimeout(r, 200))
  }
  throw new Error(`timeout: ${label}`)
}
const goto = async (path) => {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await new Promise((r) => setTimeout(r, 400))
}
const shot = async (name) => {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

const DIALOG = '录制转方法规则（探针）'
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const dlgExists = `!!${dlgByTitle(DIALOG)}`
const dlgText = `(() => { const d = ${dlgByTitle(DIALOG)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const dlgTestId = (id) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return null
  return d.querySelector('[data-testid="${id}"]')
})()`
const clickDlgTest = (id) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const el = d.querySelector('[data-testid="${id}"]')
  if (!el || el.getClientRects().length === 0) return 'missing'
  const button = el.matches('button') ? el : el.querySelector('button') || el
  button.click()
  return 'clicked'
})()`
const dlgTestState = (id) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const el = d.querySelector('[data-testid="${id}"]')
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`
const setInputByTest = (id, value) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const el = d.querySelector('[data-testid="${id}"]')
  if (!el) return 'missing'
  const input = el.tagName === 'INPUT' ? el : el.querySelector('input')
  if (!input) return 'missing-input'
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set
  setter.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`
const checkRowByPath = (path) => `(() => {
  const row = [...document.querySelectorAll('.recording-item')]
    .find((n) => (n.querySelector('.recording-path')?.textContent || '').trim() === ${JSON.stringify(path)})
  if (!row) return 'missing'
  row.click()
  return 'clicked'
})()`
const detailButtonState = (id) => `(() => {
  const el = document.querySelector('[data-testid="${id}"]')
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`
const clickDetailButton = (fragment) => `(() => {
  const node = [...document.querySelectorAll('button')]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`
const clickDlgButton = (fragment) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const node = [...d.querySelectorAll('button')]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`

try {
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/recordings`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('流量录制')`,
    15000, 'recordings page title')
  await waitFor(`document.querySelectorAll('.recording-item').length >= 2`, 15000, 'recording rows')

  // 1) 选中 JSON 体录制，打开「转方法规则」
  check(await evaluate(checkRowByPath('/orders/A1')) === 'clicked', '选中 /orders/A1 录制')
  await waitFor(`!!document.querySelector('.recording-detail')`, 10000, 'detail panel')
  check(await evaluate(detailButtonState('open-method-rule')) === 'enabled',
    '有响应体的录制「转方法规则」按钮可用')
  check(await evaluate(clickDetailButton('转方法规则')) === 'clicked', '点击「转方法规则」')
  await waitFor(dlgExists, 10000, 'method-rule dialog open')
  let text = await evaluate(dlgText)
  check(text.includes('source=RECORDING'), '向导说明生成 RECORDING 草稿', text.slice(0, 140))
  await shot('01-dialog-form')

  // 2) 填表 → 预检
  check(await evaluate(setInputByTest('mr-className', 'com.demo.OrderService')) === 'set', '填类名')
  check(await evaluate(setInputByTest('mr-methodName', 'queryOrder')) === 'set', '填方法名')
  check(await evaluate(dlgTestState('mr-preview')) === 'enabled', '预检按钮可用')
  check(await evaluate(clickDlgTest('mr-preview')) === 'clicked', '点击预检（不落库）')
  await waitFor(`${dlgTestId('mr-preview')} === null || !!${dlgTestId('mr-ok')}`, 10000, 'preview result')
  text = await evaluate(dlgText)
  check(text.includes('com.demo.OrderService#queryOrder'), '预检展示目标方法', text.slice(0, 200))
  check(text.includes('28'), '预检展示响应体长度 28', text.slice(0, 200))
  check(text.includes('停用'), '预检展示停用草稿', text.slice(0, 240))
  await shot('02-preview')

  // 3) 确认生成
  check(await evaluate(clickDlgTest('mr-commit')) === 'clicked', '点击确认生成')
  // 提交成功后父组件收到 done 事件：关闭弹窗并跳转方法规则页（结果页一闪而过）
  try {
    await waitFor(`!${dlgExists}`, 15000, 'dialog closed after commit')
  } catch (e) {
    const dlg = await evaluate(dlgText)
    throw new Error(`dialog not closed after commit; dialog text: ${dlg}`)
  }
  await waitFor(`location.pathname.endsWith('/method-rules')`, 10000, 'navigated to method rules')
  check(true, '提交后跳转方法规则页', String(await evaluate('location.pathname')))
  await shot('03-navigated-to-method-rules')

  // 4) API 复核落库
  const rules = await listMethodRules()
  const rule = rules.find((r) => r.className === 'com.demo.OrderService' && r.methodName === 'queryOrder')
  check(Boolean(rule), 'API 复核方法规则已落库', `count=${rules.length}`)
  check(rule && rule.source === 'RECORDING', 'source=RECORDING', String(rule?.source))
  check(rule && rule.enabled === false, '默认停用', String(rule?.enabled))
  check(rule && rule.validationStatus === 'UNVERIFIED', '等待探针校验', String(rule?.validationStatus))
  check(rule && rule.returnJson === '{"orderNo":"A1","amount":99}', '响应体取自录制', String(rule?.returnJson))
  check(rule && rule.environmentId === env.id, '规则落在当前环境', String(rule?.environmentId))

  // 5) 回到录制页，切到无响应体录制：按钮禁用
  await goto(`/p/${code}/e/${envCode}/recordings`)
  await waitFor(`document.querySelectorAll('.recording-item').length >= 2`, 15000, 'recording rows again')
  check(await evaluate(checkRowByPath('/skipped')) === 'clicked', '选中 /skipped（无响应体）录制')
  await waitFor(`!!document.querySelector('.recording-detail')`, 10000, 'detail panel again')
  check(await evaluate(detailButtonState('open-method-rule')) === 'disabled',
    '无响应体录制「转方法规则」按钮禁用')
  await shot('04-skipped-disabled')

  // 6) 生产环境：按钮禁用
  await goto(`/p/${code}/e/prodrun/recordings`)
  await waitFor(`document.querySelectorAll('.recording-item').length >= 1`, 15000, 'prod recording rows')
  check(await evaluate(checkRowByPath('/pay/query')) === 'clicked', '选中生产环境录制')
  await waitFor(`!!document.querySelector('.recording-detail')`, 10000, 'prod detail panel')
  check(await evaluate(detailButtonState('open-method-rule')) === 'disabled',
    '生产环境「转方法规则」按钮禁用')
  await shot('05-production-disabled')
} finally {
  await new Promise((r) => setTimeout(r, 100))
}

console.log(`RESULT PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch { /* already closed */ }
if (fail > 0) process.exit(1)
process.exit(0)
