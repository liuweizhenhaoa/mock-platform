// 契约漂移检查（R35）的常备 CDP 门禁（配套 ui_frontend_contract_drift_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、UI_SHOT_DIR。
// 经 API 契约同步建立快照（自动补 2 条规则），全程走浏览器：规则分析 → 契约漂移检查 → 一致；
// 再经 API 制造漂移（改响应 / 删规则 / 加文档外规则）→ 对话框里「重新检查」看到三类问题 → 打开规则。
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

const code = `CDUI${Date.now()}`
const jfetch = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jfetch('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'contract drift ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jfetch(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code

const SPEC = JSON.stringify({
  openapi: '3.0.3',
  info: { title: 'pets', version: '1.0' },
  paths: {
    '/api/pets': { get: { responses: { 200: { content: { 'application/json': { example: { code: 0, data: [{ id: 'p-1', name: '猫' }] } } } } } } },
    '/api/orders': { post: { responses: { 200: { content: { 'application/json': { example: { code: 0, data: { orderId: 'ORD-1' } } } } } } } }
  }
})

// 契约同步（multipart）：自动补 2 条规则，同时保存快照
{
  const form = new FormData()
  form.append('file', new Blob([SPEC], { type: 'application/json' }), 'openapi.json')
  form.append('environmentId', String(env.id))
  form.append('createMissing', 'true')
  form.append('updateChanged', 'false')
  form.append('disableExtra', 'false')
  const res = await fetch(`${base}/api/projects/${projectId}/http-rules/contract/sync`, { method: 'POST', body: form })
  if (res.status !== 200) throw new Error(`contract sync HTTP ${res.status}: ${await res.text()}`)
  const body = await res.json()
  if (body?.summary?.created !== 2) throw new Error(`contract sync created ${body?.summary?.created}`)
}

// targets / CDP helpers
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
    pending.set(id, {
      resolve: (v) => { clearTimeout(timer); resolve(v) },
      reject: (e) => { clearTimeout(timer); reject(e) }
    })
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

const DIALOG = '契约漂移检查'
const dlgByTitle = `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(DIALOG)}))()`
const dlgExists = `Boolean(${dlgByTitle})`
const testText = (id) => `(() => { const el = (${dlgByTitle})?.querySelector('[data-testid="${id}"]'); return el ? el.innerText.replace(/\\s+/g, ' ').trim() : '' })()`
const count = (id) => `(() => { const d = ${dlgByTitle}; return d ? d.querySelectorAll('[data-testid="${id}"]').length : 0 })()`

const openDriftFromAnalyze = async () => {
  await evaluate(`(() => {
    const b = [...document.querySelectorAll('button')]
      .find((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')
    if (!b) return 'missing'
    b.dispatchEvent(new PointerEvent('pointerover', { bubbles: true }))
    b.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true }))
    b.focus()
    return 'hovered'
  })()`)
  await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')].some((n) =>
    n.getClientRects().length > 0 && (n.innerText || '').includes('契约漂移检查'))`, 10000, 'analyze dropdown shows 契约漂移检查')
  const clicked = await evaluate(`(() => {
    const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
      .filter((n) => n.getClientRects().length > 0)
      .find((n) => (n.innerText || '').includes('契约漂移检查'))
    if (!item) return 'missing'
    item.click(); return 'clicked'
  })()`)
  if (clicked !== 'clicked') throw new Error(`click 契约漂移检查: ${clicked}`)
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/http-rules`)
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')`,
  25000, 'rules page header rendered')

  // 1) 同步后立刻检查：契约一致
  await openDriftFromAnalyze()
  await waitFor(`${dlgExists} && (${testText('drift-state')}) === '契约一致'`, 15000, 'drift dialog loaded with clean state')
  const state1 = await evaluate(testText('drift-state'))
  check(state1 === '契约一致', '契约同步后检查显示「契约一致」', state1)
  const summary1 = await evaluate(testText('drift-summary'))
  check(summary1.includes('契约操作 2 个') && summary1.includes('一致 2'), '汇总列出契约操作数与一致数', summary1)
  check(await evaluate(`${count('drift-missing-row')} === 0`) && await evaluate(`${count('drift-drift-row')} === 0`)
    && await evaluate(`${count('drift-extra-row')} === 0`), '一致时没有任何问题行')
  const snap = await evaluate(testText('drift-snapshot'))
  check(snap.includes('openapi.json') && snap.includes('2 个操作'), '快照信息显示来源文档与操作数', snap)
  await shot('01-drift-clean')

  // 2) 制造漂移：改 pets 响应、删 orders 规则、加文档外规则
  const rules = await jfetch(`/api/projects/${projectId}/http-rules?environment=${envCode}`)
  const pets = (rules.body || []).find((r) => r.path === '/api/pets')
  const orders = (rules.body || []).find((r) => r.path === '/api/orders')
  if (!pets || !orders) throw new Error('synced rules missing')
  const upd = await jfetch(`/api/http-rules/${pets.id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ ...pets, name: '宠物列表', responseBody: '{"code":0,"data":[{"id":"p-9","name":"狗"}]}' })
  })
  check(upd.status === 200, '经 API 修改 /api/pets 响应制造内容漂移', String(upd.status))
  const del = await jfetch(`/api/http-rules/${orders.id}`, { method: 'DELETE' })
  check(del.status === 200, '经 API 删除 /api/orders 规则制造缺失', String(del.status))
  const extra = await jfetch(`/api/projects/${projectId}/http-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      environmentId: env.id, name: '文档外规则', path: '/api/extra', method: 'GET',
      statusCode: 200, contentType: 'application/json', responseBody: '{"ok":true}',
      priority: 5, permanent: true
    })
  })
  check(extra.status === 200 || extra.status === 201, '经 API 新增契约外规则制造文档外项', String(extra.status))

  // 3) 对话框里「重新检查」：三类问题都出现
  await evaluate(`(() => {
    const d = ${dlgByTitle}
    const host = d?.querySelector('[data-testid="drift-refresh"]')
    const btn = host?.matches('button') ? host : host?.querySelector('button')
    if (btn) btn.click()
    return Boolean(btn)
  })()`)
  await waitFor(`(${testText('drift-state')}).includes('发现漂移')`, 15000, 'refresh shows drift badge')
  const state2 = await evaluate(testText('drift-state'))
  check(state2.includes('缺失 1') && state2.includes('不一致 1') && state2.includes('文档外 1'),
    '徽标分列三类漂移计数', state2)
  check(await evaluate(`${count('drift-missing-row')} === 1`), '缺失清单 1 行')
  check(await evaluate(`${count('drift-drift-row')} === 1`), '不一致清单 1 行')
  check(await evaluate(`${count('drift-extra-row')} === 1`), '文档外清单 1 行')
  const driftRow = await evaluate(`(() => {
    const d = ${dlgByTitle}
    const row = d.querySelector('[data-testid="drift-drift-row"]')
    return row ? row.innerText.replace(/\\s+/g, ' ').trim() : ''
  })()`)
  check(driftRow.includes('GET /api/pets'), '不一致行显示方法与路径', driftRow)
  check(driftRow.includes('打开规则'), '不一致行提供打开规则入口')
  await shot('02-drift-found')

  // 4) 点「打开规则」：关闭检查并带出编辑器
  await evaluate(`(() => {
    const d = ${dlgByTitle}
    const host = d.querySelector('[data-testid="drift-drift-row"] [data-testid="drift-open-rule"]')
    const btn = host?.matches('button') ? host : host?.querySelector('button')
    if (btn) btn.click()
    return Boolean(btn)
  })()`)
  await waitFor(`!(${dlgExists})`, 10000, 'drift dialog closed after open-rule')
  await waitFor(`(() => {
    const el = document.querySelector('[data-testid="rule-owner-input"]')
    return Boolean(el) && el.getClientRects().length > 0
  })()`, 15000, 'editor rendered after open-rule')
  check(await evaluate(`(() => {
    const owner = document.querySelector('[data-testid="rule-owner-input"]')
    return Boolean(owner) && owner.getClientRects().length > 0
  })()`), '点「打开规则」带出漂移规则的编辑器')
  await shot('03-editor-opened')
} catch (error) {
  bad('脚本执行', error.message)
}

console.log(`RESULT: PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch (error) { /* ignore */ }
process.exit(fail > 0 ? 1 : 0)
