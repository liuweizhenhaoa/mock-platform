// OpenAPI 覆盖率弹窗「一键同步契约差异」的常备 CDP 门禁（配套 ui_frontend_contract_sync_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目种 2 条规则：一条与文档完全一致（covered）、一条不在文档里
// （extra）。文档经页面 DataTransfer 注入 file input，验证：分析计数、三个动作勾选的默认态、
// 纯补缺失不弹确认、勾选停用类动作必须先确认、同步后 alert 数字与重算的覆盖率一致、新规则真实
// 可命中、文档外规则只停用不删除、全部取消勾选时前端直接拦截。结束删除临时项目；
// 常驻 8081/5173 全程不参与。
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

const checks = []
let pass = 0
let fail = 0
const ok = (label, detail = '') => {
  pass += 1; checks.push({ label, ok: true, detail }); console.log(`  [PASS] ${label}${detail ? ` (${detail})` : ''}`)
}
const bad = (label, detail = '') => {
  fail += 1; checks.push({ label, ok: false, detail }); console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}

// ---- 文档与 API 种子 ----
const docJson = JSON.stringify({
  openapi: '3.0.0',
  paths: {
    '/api/known': { get: { responses: { 200: { content: { 'application/json': { example: { pong: true } } } } } } },
    '/api/missing': { get: { responses: { 200: { content: { 'application/json': { example: { fresh: 1 } } } } } } }
  }
})
const code = `CT${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'contract sync gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code
const mkRule = async (name, path, body) => (await jget(`/api/projects/${projectId}/http-rules`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    name, path, method: 'GET', statusCode: 200, contentType: 'application/json',
    responseBody: body, priority: 10, enabled: true, environmentId: env.id, permanent: true
  })
})).body
const ruleKnown = await mkRule('ct-known', '/api/known', '{"pong":true}')
const ruleExtra = await mkRule('ct-extra', '/api/extra-only', '{"temp":true}')
if (!ruleKnown?.id || !ruleExtra?.id) throw new Error('rule seeding failed')

// ---- 端点基线：同步前覆盖率必须是 缺失 1 / 文档外 1 ----
const coverageForm = () => {
  const form = new FormData()
  form.append('file', new Blob([docJson], { type: 'application/json' }), 'sync-spec.json')
  form.append('environmentId', String(env.id))
  return form
}
const coverageBefore = await jget(`/api/projects/${projectId}/http-rules/coverage/openapi`,
  { method: 'POST', body: coverageForm() })
const summaryBefore = coverageBefore.body?.summary || {}
if (summaryBefore.missing !== 1 || summaryBefore.extraRules !== 1) {
  throw new Error(`coverage seeding mismatch: ${JSON.stringify(summaryBefore)}`)
}
ok('端点基线：同步前缺失 1、文档外 1', JSON.stringify({ m: summaryBefore.missing, e: summaryBefore.extraRules }))
console.log(`seeded project=${projectId} env=${envCode} known=${ruleKnown.id} extra=${ruleExtra.id}`)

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
    try { if (await evaluate(expression)) return } catch { /* 页面跳转中 */ }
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

// 弹窗按标题定位，且必须已绘制（避免隐藏节点假绿）
const DLG = `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === 'OpenAPI 覆盖率'))()`
const dlgText = `(() => { const d = ${DLG}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const clickInDlg = (fragment, scope = '') => `(() => {
  const d = ${DLG}; if (!d) return 'missing-dialog'
  const host = ${scope ? `d.querySelector(${JSON.stringify(scope)})` : 'd'}
  if (!host) return 'missing-host'
  const node = [...host.querySelectorAll('button, .el-checkbox, .el-dropdown-menu__item, [role="button"]')]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  const input = node.matches('.el-checkbox') ? node.querySelector('input[type="checkbox"]') : node
  ;(input || node).click()
  return 'clicked'
})()`
const checkboxStates = `(() => {
  const d = ${DLG}; if (!d) return null
  const out = {}
  for (const box of d.querySelectorAll('.sync-options .el-checkbox')) {
    const text = (box.innerText || '').trim()
    const input = box.querySelector('input[type="checkbox"]')
    if (!input) continue
    if (text.includes('补缺失规则')) out.createMissing = input.checked
    if (text.includes('覆盖响应漂移')) out.updateChanged = input.checked
    if (text.includes('停用文档外规则')) out.disableExtra = input.checked
  }
  return JSON.stringify(out)
})()`
const injectFile = `(() => {
  const d = ${DLG}; if (!d) return 'missing-dialog'
  const input = d.querySelector('input[type=file]')
  if (!input) return 'missing-input'
  const dt = new DataTransfer()
  dt.items.add(new File([${JSON.stringify(docJson)}], 'sync-spec.json', { type: 'application/json' }))
  input.files = dt.files
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return String(input.files.length)
})()`
const visibleMessageBox = `(() => {
  const box = [...document.querySelectorAll('.el-message-box')].find((n) => n.getClientRects().length > 0)
  return box ? box.innerText.replace(/\\s+/g, ' ') : ''
})()`

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/http-rules`)
  await waitFor(`(() => {
    const b = [...document.querySelectorAll('button')].find((n) => (n.innerText || '').trim() === '规则分析')
    return Boolean(b) && b.getClientRects().length > 0 && !b.disabled
  })()`, 25000, '规则分析 trigger rendered and enabled')
  ok('深链进入规则页，「规则分析」入口已绘制且可用')

  // 规则分析是 el-dropdown 默认 hover 触发：程序化 click 不会打开，必须派发指针进入事件
  await evaluate(`(() => {
    const b = [...document.querySelectorAll('button')].find((n) => (n.innerText || '').trim() === '规则分析')
    b.dispatchEvent(new PointerEvent('pointerover', { bubbles: true }))
    b.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true }))
    b.focus()
    return 'hovered'
  })()`)
  await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')].some((n) =>
    n.getClientRects().length > 0 && (n.innerText || '').includes('OpenAPI 覆盖率'))`,
  10000, 'analysis dropdown opens with coverage item')
  await evaluate(`(() => {
    const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
      .filter((n) => n.getClientRects().length > 0)
      .find((n) => (n.innerText || '').includes('OpenAPI 覆盖率'))
    if (!item) return 'missing'
    item.click(); return 'clicked'
  })()`)
  await waitFor(`Boolean(${DLG}) && ${dlgText}.includes('开始分析')`,
    15000, 'coverage dialog opens')
  ok('覆盖率弹窗打开（深链项目 + hover 触发下拉 + 点击菜单项全链路可用）')

  const injected = await evaluate(injectFile)
  if (injected !== '1') throw new Error(`file injection failed: ${injected}`)
  await evaluate(clickInDlg('开始分析'))
  await waitFor(`(() => { const d = ${DLG}; const h = d && d.querySelector('.sync-head')
    return Boolean(h) && h.getClientRects().length > 0 && (h.innerText || '').includes('缺失 1 条') })()`,
  30000, 'analysis report shows missing=1 extra=1')
  const headText = await evaluate(`(() => { const h = ${DLG}.querySelector('.sync-head')
    return h ? h.innerText.replace(/\\s+/g, ' ') : '' })()`)
  headText.includes('文档外规则 1 条')
    ? ok('分析完成后动作区显示「缺失 1 条 · 文档外规则 1 条」，与端点报告一致', headText.trim())
    : bad('动作区计数', headText.trim())

  const statesRaw = await evaluate(checkboxStates)
  const states = JSON.parse(statesRaw || 'null') || {}
  states.createMissing === true && states.updateChanged === false && states.disableExtra === false
    ? ok('默认勾选只开「补缺失规则」，覆盖/停用默认关', statesRaw)
    : bad('默认勾选状态', statesRaw)

  // 纯补缺失：不应弹确认框，直接执行
  await evaluate(clickInDlg('执行同步', '.sync-actions'))
  const boxDirectly = await evaluate(visibleMessageBox)
  boxDirectly === ''
    ? ok('只勾「补缺失」时不弹二次确认，直接执行') : bad('纯补缺失不应弹确认', boxDirectly.slice(0, 120))
  await waitFor(`(() => { const a = ${DLG}.querySelector('.sync-result .el-alert__title')
    return a && a.getClientRects().length > 0 && (a.innerText || '').includes('上次同步') })()`,
  20000, 'sync result alert appears')
  const alert1 = await evaluate(`(() => { const a = ${DLG}.querySelector('.sync-result .el-alert__title')
    return a ? a.innerText.replace(/\\s+/g, ' ') : '' })()`)
  alert1.includes('新建 1') && alert1.includes('停用 0') && alert1.includes('待人工复核 0')
    ? ok('首次同步结果：新建 1 · 停用 0 · 待人工复核 0', alert1.trim()) : bad('首次同步结果', alert1.trim())
  await waitFor(`(() => { const h = ${DLG}.querySelector('.sync-head')
    return (h.innerText || '').includes('缺失 0 条') })()`, 25000, 'report re-analyzed after sync')
  ok('同步后自动重跑分析，缺失归零（覆盖率与落库现状一致）')
  await shot('contract-sync-after-create')

  const rulesAfterCreate = await jget(`/api/projects/${projectId}/http-rules`)
  const missingRule = (rulesAfterCreate.body || []).find((r) => r.path === '/api/missing')
  missingRule && missingRule.enabled === true
    ? ok('后端核账：新规则 /api/missing 已创建且启用', `id=${missingRule.id}`)
    : bad('后端核账 /api/missing', JSON.stringify(missingRule || null).slice(0, 160))
  const mockRes = await fetch(`${base}/mock/${code}/api/missing`, { headers: { 'X-Mock-Env': envCode } })
  const mockBody = await mockRes.text()
  mockRes.status === 200 && mockBody.includes('fresh')
    ? ok('同步出的规则真实可命中（返回文档示例）', mockBody.slice(0, 40)) : bad('同步规则命中', `${mockRes.status} ${mockBody.slice(0, 60)}`)

  // 勾「停用文档外规则」→ 必须二次确认
  await evaluate(clickInDlg('停用文档外规则', '.sync-options'))
  await evaluate(clickInDlg('执行同步', '.sync-actions'))
  await waitFor(`(() => { const box = [...document.querySelectorAll('.el-message-box')].find((n) => n.getClientRects().length > 0)
    return Boolean(box) && box.innerText.includes('停用文档外规则') })()`, 10000, 'confirm box mentions disable action')
  ok('勾选停用类动作时弹出二次确认，且文案点名「停用文档外规则」')
  await evaluate(`(() => {
    const box = [...document.querySelectorAll('.el-message-box')].find((n) => n.getClientRects().length > 0)
    const b = [...box.querySelectorAll('button')].find((n) => (n.innerText || '').includes('确认同步'))
    if (!b) return 'missing'
    b.click(); return 'clicked'
  })()`)
  await waitFor(`(() => { const a = ${DLG}.querySelector('.sync-result .el-alert__title')
    return (a.innerText || '').includes('停用 1') })()`, 20000, 'second sync disabled one extra')
  const alert2 = await evaluate(`(() => { const a = ${DLG}.querySelector('.sync-result .el-alert__title')
    return a ? a.innerText.replace(/\\s+/g, ' ') : '' })()`)
  alert2.includes('新建 0') && alert2.includes('停用 1')
    ? ok('二次同步：新建 0（已幂等） · 停用 1', alert2.trim()) : bad('二次同步结果', alert2.trim())
  await shot('contract-sync-after-disable')

  const rulesAfterDisable = await jget(`/api/projects/${projectId}/http-rules`)
  const extraRow = (rulesAfterDisable.body || []).find((r) => r.id === ruleExtra.id)
  extraRow && extraRow.enabled === false
    ? ok('后端核账：文档外规则被停用但仍存在（未删除）')
    : bad('后端核账停用', JSON.stringify(extraRow || null).slice(0, 160))
  const knownRow = (rulesAfterDisable.body || []).find((r) => r.id === ruleKnown.id)
  knownRow && knownRow.enabled === true
    ? ok('文档内既有规则不受影响，仍然启用') : bad('文档内规则状态', JSON.stringify(knownRow || null).slice(0, 160))

  // 三个勾全取消 → 前端拦截，不发请求
  await evaluate(clickInDlg('补缺失规则', '.sync-options'))
  await evaluate(clickInDlg('停用文档外规则', '.sync-options'))
  await evaluate(clickInDlg('执行同步', '.sync-actions'))
  await waitFor(`[...document.querySelectorAll('.el-message')].some((n) =>
    n.getClientRects().length > 0 && (n.innerText || '').includes('至少勾选一个同步动作'))`,
  8000, 'no-action guard message')
  ok('一个动作都没勾时前端直接提示「至少勾选一个同步动作」，不发请求')
  await shot('contract-sync-no-action')
} catch (error) {
  bad('异常中断', error.message)
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  ws.close()
  console.log(JSON.stringify({ passed: pass, failures: fail, checks }))
  console.log(`\nCONTRACT-SYNC-UI RESULT PASS=${pass} FAIL=${fail}`)
}
process.exit(fail === 0 ? 0 : 1)
