import fs from 'node:fs'

const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const app = process.env.UI_APP || 'http://127.0.0.1:4177'
const projectId = process.env.UI_PROJECT_ID || ''
const shotPath = process.env.UI_SHOT || ''

if (!projectId) {
  console.error('UI_PROJECT_ID is required')
  process.exit(1)
}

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

function send(method, params = {}) {
  const id = nextId++
  ws.send(JSON.stringify({ id, method, params }))
  return new Promise((resolve, reject) => pending.set(id, { resolve, reject }))
}

async function evaluate(expression) {
  const result = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
  if (result.exceptionDetails) {
    throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text)
  }
  return result.result.value
}

async function waitFor(expression, timeoutMs = 20000) {
  const started = Date.now()
  while (Date.now() - started < timeoutMs) {
    if (await evaluate(expression)) return true
    await new Promise((r) => setTimeout(r, 250))
  }
  return false
}

const result = {
  loginStatus: null,
  rows: 0,
  dialog: {},
  guardMessage: '',
  saved: {},
  screenshot: false
}

await send('Page.enable')
await send('Runtime.enable')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 800, deviceScaleFactor: 1, mobile: false
})

await send('Page.navigate', { url: `${app}/` })
await waitFor(`document.readyState === 'complete'`, 15000)
result.loginStatus = await evaluate(`(async () => {
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin123' })
  })
  localStorage.setItem('mock.projectId', '${projectId}')
  return response.status
})()`)
if (result.loginStatus !== 200) throw new Error(`login failed: ${result.loginStatus}`)

await send('Page.navigate', { url: `${app}/method-rules` })
await waitFor(`document.body.innerText.includes('@Mock 注解')`, 20000)
await new Promise((r) => setTimeout(r, 1500))

const rowInfo = await evaluate(`(() => {
  const rows = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
  const row = rows.find((tr) => tr.innerText.includes('AnnotatedClassLevelService')
    && tr.innerText.includes('classLevelNumber'))
  if (!row) return { found: false, count: rows.length }
  const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '确认/编辑')
  if (!button) return { found: false, count: rows.length, noButton: true }
  button.click()
  return { found: true, count: rows.length }
})()`)
if (!rowInfo.found) throw new Error(`classLevelNumber draft row not found: ${JSON.stringify(rowInfo)}`)
result.rows = rowInfo.count

await new Promise((r) => setTimeout(r, 800))
result.dialog = await evaluate(`(() => {
  const el = document.querySelector('.el-dialog')
  if (!el) return { open: false }
  const inputs = [...el.querySelectorAll('input,textarea')]
  return {
    open: true,
    title: el.querySelector('.el-dialog__title')?.innerText || '',
    disabledFields: inputs.filter((i) => i.disabled).length,
    confirmButton: [...el.querySelectorAll('button')].some((b) => b.innerText.trim() === '确认并启用'),
    saveDraftButton: [...el.querySelectorAll('button')].some((b) => b.innerText.trim() === '保存草稿'),
    draftAlert: el.innerText.includes('未确认草稿'),
    footerVisible: el.querySelector('.el-dialog__footer')?.getBoundingClientRect().bottom <= 800
  }
})()`)
if (!result.dialog.open) throw new Error('draft dialog did not open')
if (!result.dialog.confirmButton) throw new Error('confirm button missing')
if (!result.dialog.draftAlert) throw new Error('draft warning missing')
if (result.dialog.disabledFields < 5) throw new Error(`expected immutable annotation fields, got ${result.dialog.disabledFields}`)

if (shotPath) {
  const shot = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(shotPath, Buffer.from(shot.data, 'base64'))
  result.screenshot = true
}

// Clicking confirm with the generated placeholder must be rejected by the backend.
await evaluate(`(() => {
  const el = document.querySelector('.el-dialog')
  const button = [...el.querySelectorAll('button')].find((b) => b.innerText.trim() === '确认并启用')
  button.click()
  return true
})()`)
await waitFor(`[...document.querySelectorAll('.el-message')].some((m) => m.innerText.includes('请先填写确认后的返回值'))`, 8000)
result.guardMessage = await evaluate(`(() => {
  const message = [...document.querySelectorAll('.el-message')].map((m) => m.innerText).join(' | ')
  return message
})()`)
if (!result.guardMessage.includes('请先填写确认后的返回值')) {
  throw new Error(`placeholder guard message missing: ${result.guardMessage}`)
}

const changed = await evaluate(`(() => {
  const el = document.querySelector('.el-dialog')
  const textarea = el?.querySelector('textarea')
  if (!textarea) return false
  const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set
  setter.call(textarea, '42')
  textarea.dispatchEvent(new Event('input', { bubbles: true }))
  return true
})()`)
if (!changed) throw new Error('returnJson textarea not found')
await new Promise((r) => setTimeout(r, 300))

await evaluate(`(() => {
  const el = document.querySelector('.el-dialog')
  const button = [...el.querySelectorAll('button')].find((b) => b.innerText.trim() === '确认并启用')
  button.click()
  return true
})()`)
await waitFor(`!document.querySelector('.el-dialog')`, 10000)

result.saved = await evaluate(`(async () => {
  const rules = await (await fetch('/api/projects/${projectId}/method-rules?environment=default')).json()
  const rule = rules.find((r) => r.className.endsWith('AnnotatedClassLevelService')
    && r.methodName === 'classLevelNumber')
  return {
    enabled: rule?.enabled,
    confirmed: rule?.annotationConfirmed,
    returnJson: rule?.returnJson,
    source: rule?.source
  }
})()`)
if (result.saved.enabled !== true) throw new Error('UI-confirmed rule is not enabled')
if (result.saved.confirmed !== true) throw new Error('UI-confirmed rule is not confirmed')
if (result.saved.returnJson !== '42') throw new Error(`unexpected returnJson: ${result.saved.returnJson}`)

console.log(JSON.stringify(result, null, 2))
ws.close()
