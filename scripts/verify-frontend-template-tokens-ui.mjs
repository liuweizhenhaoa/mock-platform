// 动态占位符一键插入（R39）的常备 CDP 门禁（配套 ui_frontend_template_tokens_smoke.sh）。
// 环境契约：UI_APP、UI_CDP、UI_BASE、UI_SHOT_DIR。
// 全程走浏览器：规则页 → 新建规则 → 编辑器占位符速查与插入 chips → 点 {{random.uuid}} 插入到
// 响应体 → 再点 {{seq}} → 值包含两个占位符。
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
  pass += 1; if (detail) console.log(`  [PASS] ${label} (${detail})`); else console.log(`  [PASS] ${label}`)
}
const bad = (label, detail = '') => {
  fail += 1; console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}
const check = (cond, label, detail = '') => (cond ? ok(label, detail) : bad(label, detail))

const code = `TOKUI${Date.now()}`
const jfetch = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jfetch('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'template tokens ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const envs = await jfetch(`/api/projects/${created.body.id}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]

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
  await new Promise((r) => setTimeout(r, 500))
}
const shot = async (name) => {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${env.code}/http-rules`)
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '新建规则')`,
  25000, 'rules page with 新建规则 rendered')

  // 打开新建规则编辑器
  await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button')]
      .find((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '新建规则')
    btn.click(); return 'clicked'
  })()`)
  await waitFor(`(() => {
    const el = document.querySelector('[data-testid="rule-name-input"]')
    return Boolean(el) && el.getClientRects().length > 0
  })()`, 15000, 'editor rendered')


  // 创建向导第 1 步：填路径，然后点「配返回」进入第 2 步（响应体所在屏）
  await evaluate(`(() => {
    const area = document.querySelector('.path-input input')
    if (!area) return 'missing'
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
    setter.call(area, '/api/demo')
    area.dispatchEvent(new Event('input', { bubbles: true }))
    return 'filled'
  })()`)
  const stepClicked = await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button.create-step')]
      .find((n) => (n.innerText || '').includes('配返回'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`)
  if (stepClicked !== 'clicked') throw new Error('click 配返回 step: ' + stepClicked)
  await waitFor("document.querySelectorAll('.token-hint').length > 0", 10000, 'response body step rendered')

  // 占位符速查文本与插入 chips
  const hint = await evaluate(`(() => {
    const p = document.querySelector('.token-hint')
    return p ? p.innerText.replace(/\\s+/g, ' ').trim() : ''
  })()`)
  check(hint.includes('{{random.uuid}}') && hint.includes('{{request.header.X-Demo}}') && hint.includes('{{request.body}}'),
    '占位符速查覆盖随机 / 时间 / 序号 / 请求上下文', hint.slice(0, 80))
  const chipCount = await evaluate(`document.querySelectorAll('[data-testid="token-chip"]').length`)
  check(chipCount === 8, '插入 chips 共 8 个', String(chipCount))

  // 点 {{random.uuid}}：插入到响应体
  await evaluate(`(() => {
    const chip = [...document.querySelectorAll('[data-testid="token-chip"]')]
      .find((n) => n.textContent.trim() === '{{random.uuid}}')
    chip.click(); return 'clicked'
  })()`)
  await waitFor(`(() => {
    const host = document.querySelector('[data-field="response-body"]')
    const area = host?.matches('textarea') ? host : host?.querySelector('textarea')
    return area && area.value.includes('{{random.uuid}}')
  })()`, 8000, 'responseBody contains {{random.uuid}} after click')
  check(true, '点击 {{random.uuid}} 插入到响应体')

  // 再点 {{seq}}：追加
  await evaluate(`(() => {
    const chip = [...document.querySelectorAll('[data-testid="token-chip"]')]
      .find((n) => n.textContent.trim() === '{{seq}}')
    chip.click(); return 'clicked'
  })()`)
  await waitFor(`(() => {
    const host = document.querySelector('[data-field="response-body"]')
    const area = host?.matches('textarea') ? host : host?.querySelector('textarea')
    return area && area.value.includes('{{random.uuid}}{{seq}}')
  })()`, 8000, 'responseBody contains {{random.uuid}}{{seq}} appended')
  check(true, '再次点击 {{seq}} 追加到同一位置')
  await shot('01-token-inserted')
} catch (error) {
  bad('脚本执行', error.message)
}

console.log(`RESULT: PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch (error) { /* ignore */ }
process.exit(fail > 0 ? 1 : 0)
